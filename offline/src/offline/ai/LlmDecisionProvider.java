package offline.ai;

import offline.ai.AiStateSerializer.AiBoardSnapshot;
import offline.common.OfflineConfig;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Phase 3 Hybrid LLM AiDecisionProvider (OpenAI-compatible API: Ollama Local / Gemini / OpenAI).
 * Uses zero external dependencies (JDK 21 java.net.http.HttpClient).
 *
 * Hybrid Design:
 * - Strategic free actions (Main / Attack-Pre / Defense with >= 2 meaningful options) are sent
 *   asynchronously to the LLM on a background thread (returning WAIT_ASYNC so JavaFX stays 60fps).
 * - Micro-choices (Mulligan, Ener Charge, Guard, Target, Cost, Catalog) use the fast offline
 *   HeuristicDecisionProvider directly.
 * - Any network error, timeout, or invalid JSON automatically falls back to HeuristicDecisionProvider
 *   so the match can NEVER hang or crash.
 */
public final class LlmDecisionProvider implements AiDecisionProvider {

    private static final Pattern CHOICE_INT_PATTERN = Pattern.compile("\"choice\"\\s*:\\s*(-?\\d+)");
    private static final Pattern STANCE_STR_PATTERN = Pattern.compile("\"stance\"\\s*:\\s*\"([^\"]+)\"");
    private static final Pattern PLAN_STR_PATTERN = Pattern.compile("\"plan\"\\s*:\\s*\"([^\"]+)\"");
    private static final Pattern CHOICES_ARR_PATTERN = Pattern.compile("\"choices\"\\s*:\\s*\\[([^\\]]*)\\]");
    private static final Pattern ANY_INT_PATTERN = Pattern.compile("-?\\d+");
    private static final Pattern THINK_BLOCK_PATTERN = Pattern.compile("<think>[\\s\\S]*?</think>", Pattern.CASE_INSENSITIVE);
    private static final Pattern OLLAMA_TAG_NAME_PATTERN = Pattern.compile("\"name\"\\s*:\\s*\"([^\"]+)\"");
    private static final long FAILURE_COOLDOWN_MS = 20_000L;

    private static final String SYSTEM_PROMPT =
            "You are a competitive WIXOSS TCG AI using 2-Turn Lookahead (Turn T offense + Turn T+1 survival). "
                    + "Respect WIXOSS rules: protect Ener for next LRIG Grow (up to Lv3), play draw/search before SIGNI, "
                    + "open lanes & banish threats, and conserve Ener/ARTS for Turn T+1 when low on Life. "
                    + "Follow ACTIVE_PLAN and DONE_SO_FAR for combo continuity, or pick a better stance from 2-TURN LOOKAHEAD. "
                    + "Reply ONLY with compact JSON: {\"choice\": <index>, \"stance\": \"ALL_IN_LETHAL|TEMPO_PRESSURE|GROW_RAMP|CONSERVE_DEFENSE\", \"plan\": \"<max 8 words>\"}";

    public static final class LlmChoiceResult {
        public final int choiceIndex;
        public final AiTurnLookahead.StrategicStance stance;
        public final String plan;
        public long latencyMs;

        public LlmChoiceResult(int choiceIndex, AiTurnLookahead.StrategicStance stance, String plan) {
            this.choiceIndex = choiceIndex;
            this.stance = stance;
            this.plan = plan != null ? plan : "";
        }
    }

    private final AiDifficulty difficulty;
    private final HeuristicDecisionProvider fallback;
    private final String endpoint;
    private final String model;
    private final String apiKey;
    private final int timeoutMs;
    private final HttpClient httpClient;
    private final ExecutorService executor;

    // Single-slot async request state (accessed on JavaFX thread)
    private String pendingKey = null;
    private CompletableFuture<LlmChoiceResult> pendingFuture = null;
    private long lastErrorLogMs = 0L;
    private int consecutiveFailures = 0;
    private long cooldownUntilMs = 0L;

    public LlmDecisionProvider(AiDifficulty difficulty) {
        this(difficulty,
                OfflineConfig.getLlmEndpoint(),
                OfflineConfig.getLlmModel(),
                OfflineConfig.getLlmApiKey(),
                OfflineConfig.getLlmTimeoutMs());
    }

    public LlmDecisionProvider(AiDifficulty difficulty, String endpoint, String model, String apiKey, int timeoutMs) {
        this.difficulty = difficulty != null ? difficulty : AiDifficulty.NORMAL;
        this.fallback = new HeuristicDecisionProvider(this.difficulty);
        this.endpoint = (endpoint != null && !endpoint.trim().isEmpty()) ? endpoint.trim() : OfflineConfig.DEFAULT_LLM_ENDPOINT;
        this.model = (model != null && !model.trim().isEmpty()) ? model.trim() : OfflineConfig.DEFAULT_LLM_MODEL;
        this.apiKey = apiKey != null ? apiKey.trim() : "";
        this.timeoutMs = Math.max(1000, Math.min(20000, timeoutMs));
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(Math.min(3000, this.timeoutMs)))
                .build();
        this.executor = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "OpenBatoru-LLM-Worker");
            t.setDaemon(true);
            return t;
        });
        // Non-blocking warm-up for local Ollama so the model is already loaded into VRAM before Turn 1 Main Phase
        if (isOllamaEndpoint(this.endpoint)) {
            this.executor.submit(this::preWarmLocalOllama);
        }
    }

    public void shutdown() {
        executor.shutdownNow();
    }

    @Override
    public AiFreeAction chooseFreeAction(AiBoardSnapshot state, List<AiFreeAction> legalActions) {
        if (legalActions == null || legalActions.isEmpty()) {
            return AiFreeAction.pass("no legal actions");
        }
        // Fast path: 1 option, SIGNI/LRIG attack step, or temporary cooldown after repeated failures -> use Heuristic directly
        if (legalActions.size() <= 1 || isSimpleAttackStep(legalActions) || isInFailureCooldown()) {
            return fallback.chooseFreeAction(state, legalActions);
        }

        // Only consult LLM when there are >= 2 distinct non-PASS options or a strategic PASS-vs-ACT choice
        String key = buildRequestKey(state, legalActions);
        if (key.equals(pendingKey) && pendingFuture != null) {
            if (!pendingFuture.isDone()) {
                return AiFreeAction.waitAsync();
            }
            LlmChoiceResult res = null;
            try {
                res = pendingFuture.getNow(null);
            } catch (Exception ignored) {}
            pendingKey = null;
            pendingFuture = null;
            if (res != null && res.choiceIndex >= 0 && res.choiceIndex < legalActions.size()) {
                if (res.stance != null) {
                    AiTurnLookahead.overrideActiveStance(state, res.stance, res.plan, difficulty, true);
                }
                AiFreeAction chosen = legalActions.get(res.choiceIndex);
                String stanceTag = (res.stance != null) ? (" [" + res.stance.name() + "]") : "";
                System.out.println("[AI-LLM] Chose #" + res.choiceIndex + stanceTag + " (" + res.latencyMs + "ms): " + chosen.label);
                return chosen;
            }
            return fallback.chooseFreeAction(state, legalActions);
        }

        // Start a fresh async LLM query on worker thread without blocking JavaFX
        String userPrompt = buildFreeActionPrompt(state, legalActions, difficulty);
        int optionCount = legalActions.size();
        pendingKey = key;
        pendingFuture = CompletableFuture.supplyAsync(() -> queryStructuredChoice(userPrompt, optionCount), executor);
        return AiFreeAction.waitAsync();
    }

    @Override
    public List<Integer> chooseCardIndices(AiBoardSnapshot state, AiPromptContext ctx,
                                           List<AiCardOption> candidates, int minPicks, int maxPicks) {
        return fallback.chooseCardIndices(state, ctx, candidates, minPicks, maxPicks);
    }

    @Override
    public List<Integer> chooseZoneIndices(AiBoardSnapshot state, AiPromptContext ctx,
                                           List<AiZoneOption> candidates, int minPicks, int maxPicks) {
        return fallback.chooseZoneIndices(state, ctx, candidates, minPicks, maxPicks);
    }

    @Override
    public boolean chooseYesNo(AiBoardSnapshot state, AiPromptContext ctx) {
        return fallback.chooseYesNo(state, ctx);
    }

    @Override
    public List<Integer> chooseModeIndices(AiBoardSnapshot state, AiPromptContext ctx,
                                           List<String> enabledModes, int minPicks, int maxPicks) {
        return fallback.chooseModeIndices(state, ctx, enabledModes, minPicks, maxPicks);
    }

    @Override
    public int chooseCostIndex(AiBoardSnapshot state, AiPromptContext ctx,
                               List<Integer> payableCostIds, boolean canSkip) {
        return fallback.chooseCostIndex(state, ctx, payableCostIds, canSkip);
    }

    @Override
    public List<Integer> chooseCatalogIndices(AiBoardSnapshot state, AiPromptContext ctx,
                                              List<String> imageSets, int minPicks) {
        return fallback.chooseCatalogIndices(state, ctx, imageSets, minPicks);
    }

    @Override
    public List<Integer> chooseCatalogOptions(AiBoardSnapshot state, AiPromptContext ctx,
                                              List<AiCatalogOption> options, int minPicks) {
        return fallback.chooseCatalogOptions(state, ctx, options, minPicks);
    }

    // ==================== HTTP & Prompt Logic ====================

    private LlmChoiceResult queryStructuredChoice(String userPrompt, int optionCount) {
        long startNs = System.nanoTime();
        try {
            String body = buildChatCompletionRequestJson(endpoint, model, SYSTEM_PROMPT, userPrompt);
            HttpRequest.Builder rb = HttpRequest.newBuilder()
                    .uri(URI.create(endpoint))
                    .timeout(Duration.ofMillis(timeoutMs))
                    .header("Content-Type", "application/json");
            if (!apiKey.isEmpty()) {
                rb.header("Authorization", "Bearer " + apiKey);
            }
            HttpRequest req = rb.POST(HttpRequest.BodyPublishers.ofString(body)).build();
            HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                recordFailure("HTTP " + resp.statusCode());
                return null;
            }
            String content = extractAssistantContent(resp.body());
            LlmChoiceResult parsed = parseChoiceWithPlan(content, optionCount);
            if (parsed != null && parsed.choiceIndex >= 0) {
                parsed.latencyMs = (System.nanoTime() - startNs) / 1_000_000L;
                consecutiveFailures = 0;
                cooldownUntilMs = 0L;
                return parsed;
            }
            recordFailure("Unparseable LLM response: " + truncate(content, 80));
            return null;
        } catch (Exception e) {
            recordFailure(e.getClass().getSimpleName() + ": " + e.getMessage());
            return null;
        }
    }

    private void preWarmLocalOllama() {
        try {
            String body = buildChatCompletionRequestJson(endpoint, model,
                    "Reply ONLY JSON: {\"choice\":0}", "OPTIONS:\n0: READY");
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(endpoint))
                    .timeout(Duration.ofMillis(Math.max(25000, timeoutMs)))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .build();
            HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() >= 200 && resp.statusCode() < 300) {
                System.out.println("[AI-LLM] Pre-warmed local Ollama model: " + model);
            }
        } catch (Exception ignored) {
            // Silent: if Ollama is not running yet, normal fallback & cooldown handle it cleanly
        }
    }

    private boolean isInFailureCooldown() {
        if (cooldownUntilMs <= 0L) return false;
        long now = System.currentTimeMillis();
        if (now < cooldownUntilMs) return true;
        // Cooldown expired -> allow retry (auto-recovery if Ollama was started/reloaded mid-match)
        cooldownUntilMs = 0L;
        consecutiveFailures = 0;
        return false;
    }

    private void recordFailure(String reason) {
        consecutiveFailures++;
        long now = System.currentTimeMillis();
        if (consecutiveFailures >= 4) {
            cooldownUntilMs = now + FAILURE_COOLDOWN_MS;
        }
        if (now - lastErrorLogMs >= 5000L) {
            lastErrorLogMs = now;
            String cdNote = cooldownUntilMs > now ? ", pausing 20s" : "";
            System.out.println("[AI-LLM] Fallback to Heuristic (" + reason + ", failures=" + consecutiveFailures + cdNote + ")");
        }
    }

    private static boolean isSimpleAttackStep(List<AiFreeAction> legalActions) {
        for (AiFreeAction a : legalActions) {
            if (a.kind != FreeActionKind.ATTACK_SIGNI && a.kind != FreeActionKind.ATTACK_LRIG
                    && a.kind != FreeActionKind.PASS_PHASE) {
                return false;
            }
        }
        return true;
    }

    private static String buildRequestKey(AiBoardSnapshot state, List<AiFreeAction> legal) {
        StringBuilder sb = new StringBuilder(128);
        sb.append(state != null ? state.turnCount : 0).append('|')
          .append(state != null && state.phase != null ? state.phase.name() : "?").append('|')
          .append(state != null ? state.ownEnerTotal : 0).append('|')
          .append(state != null ? state.ownHandCount : 0).append('|');
        for (AiFreeAction a : legal) {
            sb.append(a.kind.ordinal()).append(':').append(a.label).append(';');
        }
        return sb.toString();
    }

    public static String buildFreeActionPrompt(AiBoardSnapshot state, List<AiFreeAction> legal) {
        return buildFreeActionPrompt(state, legal, AiDifficulty.HARD);
    }

    public static String buildFreeActionPrompt(AiBoardSnapshot state, List<AiFreeAction> legal, AiDifficulty diff) {
        StringBuilder sb = new StringBuilder(1024);
        if (state != null) {
            if (!state.deckBlueprintSummary.isEmpty()) {
                sb.append("DECK_BLUEPRINT: ").append(state.deckBlueprintSummary).append("\n");
            }
            sb.append("SUMMARY: T").append(state.turnCount)
              .append(" ").append(state.phase != null ? state.phase.name() : "?")
              .append(" | Life ").append(state.ownLifeCloth).append(" vs ").append(state.oppLifeCloth)
              .append(" | Ener ").append(state.ownEnerTotal)
              .append(" (nextGrow=").append(state.nextGrowEnerCost)
              .append(", defArts=").append(state.ownDefenseArtsRemaining)
              .append(", minDefE=").append(state.cheapestDefenseArtsCost).append(")")
              .append(" | LRIG Lv").append(state.ownLrigLevel).append(" vs Lv").append(state.oppLrigLevel)
              .append(" | SIGNI ").append(state.countOwnSigni()).append("/3 vs ").append(state.countOppSigni()).append("/3")
              .append(" | Hand ").append(state.ownHandCount).append(" (Guards=").append(state.ownServantsInHand).append(")\n");

            // 2-Turn Strategic Lookahead + Cross-Click Turn Memory
            AiTurnLookahead.TurnPlan activePlan = AiTurnLookahead.getActivePlan(state);
            List<AiTurnLookahead.StanceRollout> rollouts = (activePlan != null && !activePlan.candidates.isEmpty())
                    ? activePlan.candidates
                    : AiTurnLookahead.evaluateStances(state, diff != null ? diff : AiDifficulty.HARD);
            if (!rollouts.isEmpty()) {
                sb.append("2-TURN LOOKAHEAD:\n").append(AiTurnLookahead.formatCandidatesForPrompt(rollouts));
            }
            if (activePlan != null) {
                sb.append("ACTIVE_PLAN: [").append(activePlan.stance.name())
                  .append(", reserve=").append(activePlan.targetEnerReserve).append("E] ")
                  .append(activePlan.rationale).append("\n");
                if (!activePlan.actionsTaken.isEmpty()) {
                    sb.append("DONE_SO_FAR: ").append(String.join(" -> ", activePlan.actionsTaken)).append("\n");
                }
            }
        }
        if (state != null) {
            appendCompactBoardLines(sb, state);
        }
        sb.append("OPTIONS:\n");
        for (int i = 0; i < legal.size(); i++) {
            AiFreeAction a = legal.get(i);
            sb.append(i).append(": ").append(a.kind.name()).append(" - ").append(a.label)
              .append(" (heuristic=").append(String.format("%.1f", a.heuristicScore)).append(")\n");
        }
        sb.append("Reply ONLY JSON: {\"choice\": <index>, \"stance\": \"ALL_IN_LETHAL|TEMPO_PRESSURE|GROW_RAMP|CONSERVE_DEFENSE\", \"plan\": \"<max 8 words>\"}");
        return sb.toString();
    }

    private static void appendCompactBoardLines(StringBuilder sb, AiBoardSnapshot s) {
        sb.append("OWN_BOARD: ");
        appendLanesCompact(sb, s.ownLanes);
        sb.append("\nOPP_BOARD: ");
        appendLanesCompact(sb, s.oppLanes);
        if (s.ownHandCards != null && !s.ownHandCards.isEmpty()) {
            sb.append("\nHAND: ");
            int limit = Math.min(8, s.ownHandCards.size());
            for (int i = 0; i < limit; i++) {
                AiCardOption hc = s.ownHandCards.get(i);
                if (i > 0) sb.append(", ");
                sb.append(hc.name);
                if (hc.level > 0) sb.append("(Lv").append(hc.level).append(",").append((int) hc.power).append(hc.isServant ? ",GUARD" : "").append(")");
                else if (hc.isServant) sb.append("(GUARD)");
            }
        }
        if (s.ownLrigDeckArts != null && !s.ownLrigDeckArts.isEmpty()) {
            sb.append("\nLRIG_ARTS: ");
            int limit = Math.min(6, s.ownLrigDeckArts.size());
            for (int i = 0; i < limit; i++) {
                AiStateSerializer.LrigDeckArtsInfo art = s.ownLrigDeckArts.get(i);
                if (i > 0) sb.append(", ");
                sb.append(art.compactLabel);
            }
        }
        sb.append("\n");
    }

    private static void appendLanesCompact(StringBuilder sb, List<AiStateSerializer.LaneSnapshot> lanes) {
        if (lanes == null || lanes.isEmpty()) {
            sb.append("empty");
            return;
        }
        int shown = 0;
        for (AiStateSerializer.LaneSnapshot ls : lanes) {
            if (ls == null || !ls.occupied) continue;
            if (shown > 0) sb.append("; ");
            sb.append(ls.pos != null ? ls.pos.name() : "?").append("=").append(ls.name)
              .append("(Lv").append(ls.level).append(",").append((int) ls.power)
              .append(ls.downed ? ",DOWN" : ",UP");
            if (ls.hasAssassin) sb.append(",ASSASSIN");
            if (ls.hasLancer || ls.hasSLancer) sb.append(",LANCER");
            if (ls.crushDamage >= 2) sb.append(",DC");
            sb.append(")");
            shown++;
        }
        if (shown == 0) sb.append("empty");
    }

    public static boolean isOllamaEndpoint(String endpointUrl) {
        if (endpointUrl == null) return false;
        String low = endpointUrl.trim().toLowerCase();
        return low.contains(":11434") || low.contains(":11435") || low.contains("ollama");
    }

    /**
     * Derives Ollama's /api/tags URL from a chat completions endpoint (e.g. http://localhost:11434/v1/chat/completions).
     */
    public static String deriveOllamaTagsUrl(String endpointUrl) {
        if (endpointUrl == null || endpointUrl.trim().isEmpty()) {
            return "http://localhost:11434/api/tags";
        }
        try {
            URI u = URI.create(endpointUrl.trim());
            String scheme = u.getScheme() != null ? u.getScheme() : "http";
            String host = u.getHost() != null ? u.getHost() : "localhost";
            int port = u.getPort();
            return scheme + "://" + host + (port > 0 ? ":" + port : "") + "/api/tags";
        } catch (Exception e) {
            return "http://localhost:11434/api/tags";
        }
    }

    /**
     * Parses installed model names from Ollama's GET /api/tags JSON response.
     */
    public static List<String> parseOllamaTagsModels(String jsonBody) {
        List<String> models = new ArrayList<>();
        if (jsonBody == null || jsonBody.isEmpty()) return models;
        Matcher m = OLLAMA_TAG_NAME_PATTERN.matcher(jsonBody);
        while (m.find()) {
            String name = m.group(1);
            if (name != null && !name.trim().isEmpty() && !models.contains(name)) {
                models.add(name);
            }
        }
        return models;
    }

    public static String buildChatCompletionRequestJson(String model, String systemPrompt, String userPrompt) {
        return buildChatCompletionRequestJson(OfflineConfig.DEFAULT_LLM_ENDPOINT, model, systemPrompt, userPrompt);
    }

    public static String buildChatCompletionRequestJson(String endpointUrl, String model, String systemPrompt, String userPrompt) {
        StringBuilder sb = new StringBuilder(512);
        sb.append("{\"model\":\"").append(escapeJson(model)).append("\",")
          .append("\"temperature\":0.1,")
          .append("\"max_tokens\":72,");
        if (isOllamaEndpoint(endpointUrl)) {
            // Strict GBNF json_schema guarantees small local models (qwen3:4b) output ONLY choice/stance/plan
            // and never echo state fields; reasoning_effort="none" + think=false disables thinking chains
            // across Ollama 0.40+ and older versions; keep_alive keeps the model hot in VRAM.
            sb.append("\"response_format\":{\"type\":\"json_schema\",\"json_schema\":{\"name\":\"wixoss_move\",\"strict\":true,\"schema\":{\"type\":\"object\",\"properties\":{\"choice\":{\"type\":\"integer\"},\"stance\":{\"type\":\"string\",\"enum\":[\"ALL_IN_LETHAL\",\"TEMPO_PRESSURE\",\"GROW_RAMP\",\"CONSERVE_DEFENSE\"]},\"plan\":{\"type\":\"string\"}},\"required\":[\"choice\",\"stance\",\"plan\"],\"additionalProperties\":false}}},")
              .append("\"think\":false,\"reasoning_effort\":\"none\",\"keep_alive\":\"15m\",");
        } else {
            sb.append("\"response_format\":{\"type\":\"json_object\"},");
        }
        sb.append("\"messages\":[")
          .append("{\"role\":\"system\",\"content\":\"").append(escapeJson(systemPrompt)).append("\"},")
          .append("{\"role\":\"user\",\"content\":\"").append(escapeJson(userPrompt)).append("\"}")
          .append("]}");
        return sb.toString();
    }

    /**
     * Extracts the assistant's "content" string from an OpenAI-compatible chat completion JSON response.
     */
    public static String extractAssistantContent(String jsonBody) {
        if (jsonBody == null || jsonBody.isEmpty()) return "";
        int keyIdx = jsonBody.indexOf("\"content\"");
        if (keyIdx < 0) return jsonBody;
        int colon = jsonBody.indexOf(':', keyIdx + 9);
        if (colon < 0) return jsonBody;
        int startQuote = jsonBody.indexOf('"', colon + 1);
        if (startQuote < 0) return jsonBody;

        StringBuilder out = new StringBuilder();
        boolean escaped = false;
        for (int i = startQuote + 1; i < jsonBody.length(); i++) {
            char ch = jsonBody.charAt(i);
            if (escaped) {
                switch (ch) {
                    case 'n': out.append('\n'); break;
                    case 'r': out.append('\r'); break;
                    case 't': out.append('\t'); break;
                    case '"': out.append('"'); break;
                    case '\\': out.append('\\'); break;
                    default: out.append(ch); break;
                }
                escaped = false;
            } else if (ch == '\\') {
                escaped = true;
            } else if (ch == '"') {
                break;
            } else {
                out.append(ch);
            }
        }
        return out.toString();
    }

    /**
     * Parses {"choice": N, "stance": "...", "plan": "..."} while staying 100% backward-compatible
     * with plain {"choice": N} responses.
     */
    public static LlmChoiceResult parseChoiceWithPlan(String content, int maxExclusive) {
        int idx = parseSingleChoiceIndex(content, maxExclusive);
        if (idx < 0) return null;
        String cleaned = THINK_BLOCK_PATTERN.matcher(content).replaceAll("").trim();
        AiTurnLookahead.StrategicStance stance = null;
        Matcher sm = STANCE_STR_PATTERN.matcher(cleaned);
        if (sm.find()) {
            stance = AiTurnLookahead.parseStance(sm.group(1));
        }
        String plan = "";
        Matcher pm = PLAN_STR_PATTERN.matcher(cleaned);
        if (pm.find()) {
            plan = truncate(pm.group(1).trim(), 90);
        }
        return new LlmChoiceResult(idx, stance, plan);
    }

    /**
     * Parses a single valid choice index in [0, maxExclusive) from LLM output,
     * stripping optional &lt;think&gt;...&lt;/think&gt; reasoning blocks and markdown fences.
     * Returns -1 on any invalid or out-of-range value.
     */
    public static int parseSingleChoiceIndex(String content, int maxExclusive) {
        if (content == null || content.isEmpty() || maxExclusive <= 0) return -1;
        String cleaned = THINK_BLOCK_PATTERN.matcher(content).replaceAll("").trim();
        Matcher m = CHOICE_INT_PATTERN.matcher(cleaned);
        if (m.find()) {
            try {
                int v = Integer.parseInt(m.group(1));
                return (v >= 0 && v < maxExclusive) ? v : -1;
            } catch (NumberFormatException ignored) {}
        }
        // Fallback: if LLM replied with just a bare integer like "2"
        if (cleaned.matches("^-?\\d+$")) {
            try {
                int v = Integer.parseInt(cleaned);
                return (v >= 0 && v < maxExclusive) ? v : -1;
            } catch (NumberFormatException ignored) {}
        }
        return -1;
    }

    /**
     * Parses a multi-choice JSON array {"choices": [0, 2]} into bounded unique indices.
     */
    public static List<Integer> parseMultiChoiceIndices(String content, int maxExclusive, int minPicks, int maxPicks) {
        List<Integer> out = new ArrayList<>();
        if (content == null || content.isEmpty() || maxExclusive <= 0 || maxPicks <= 0) return out;
        String cleaned = THINK_BLOCK_PATTERN.matcher(content).replaceAll("").trim();
        Matcher m = CHOICES_ARR_PATTERN.matcher(cleaned);
        if (m.find()) {
            Matcher nums = ANY_INT_PATTERN.matcher(m.group(1));
            while (nums.find() && out.size() < maxPicks) {
                try {
                    int v = Integer.parseInt(nums.group());
                    if (v >= 0 && v < maxExclusive && !out.contains(v)) {
                        out.add(v);
                    }
                } catch (NumberFormatException ignored) {}
            }
        }
        if (out.size() < minPicks) {
            out.clear(); // Signal caller to use fallback
        }
        return out;
    }

    private static String escapeJson(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length() + 16);
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            switch (ch) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default:
                    if (ch >= 0x20) sb.append(ch);
                    break;
            }
        }
        return sb.toString();
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max) + "...";
    }
}
