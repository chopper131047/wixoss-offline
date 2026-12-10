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
    private static final Pattern CHOICES_ARR_PATTERN = Pattern.compile("\"choices\"\\s*:\\s*\\[([^\\]]*)\\]");
    private static final Pattern ANY_INT_PATTERN = Pattern.compile("-?\\d+");
    private static final Pattern THINK_BLOCK_PATTERN = Pattern.compile("<think>[\\s\\S]*?</think>", Pattern.CASE_INSENSITIVE);

    private static final String SYSTEM_PROMPT =
            "You are a competitive WIXOSS TCG AI. Pick the winning action from the numbered options. "
                    + "Respect WIXOSS rules: protect Ener for next LRIG Grow (up to Lv3), play draw/search before SIGNI, "
                    + "open lanes & banish threats, and conserve defensive ARTS for lethal/heavy damage. "
                    + "Reply with ONLY compact JSON: {\"choice\": <index>} with no extra text.";

    private final HeuristicDecisionProvider fallback;
    private final String endpoint;
    private final String model;
    private final String apiKey;
    private final int timeoutMs;
    private final HttpClient httpClient;
    private final ExecutorService executor;

    // Single-slot async request state (accessed on JavaFX thread)
    private String pendingKey = null;
    private CompletableFuture<Integer> pendingFuture = null;
    private long lastErrorLogMs = 0L;
    private int consecutiveFailures = 0;

    public LlmDecisionProvider(AiDifficulty difficulty) {
        this(difficulty,
                OfflineConfig.getLlmEndpoint(),
                OfflineConfig.getLlmModel(),
                OfflineConfig.getLlmApiKey(),
                OfflineConfig.getLlmTimeoutMs());
    }

    public LlmDecisionProvider(AiDifficulty difficulty, String endpoint, String model, String apiKey, int timeoutMs) {
        this.fallback = new HeuristicDecisionProvider(difficulty);
        this.endpoint = (endpoint != null && !endpoint.trim().isEmpty()) ? endpoint.trim() : OfflineConfig.DEFAULT_LLM_ENDPOINT;
        this.model = (model != null && !model.trim().isEmpty()) ? model.trim() : OfflineConfig.DEFAULT_LLM_MODEL;
        this.apiKey = apiKey != null ? apiKey.trim() : "";
        this.timeoutMs = Math.max(1000, Math.min(15000, timeoutMs));
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(Math.min(2500, this.timeoutMs)))
                .build();
        this.executor = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "OpenBatoru-LLM-Worker");
            t.setDaemon(true);
            return t;
        });
    }

    public void shutdown() {
        executor.shutdownNow();
    }

    @Override
    public AiFreeAction chooseFreeAction(AiBoardSnapshot state, List<AiFreeAction> legalActions) {
        if (legalActions == null || legalActions.isEmpty()) {
            return AiFreeAction.pass("no legal actions");
        }
        // Fast path: 1 option, SIGNI/LRIG attack step, or cooldown after repeated failures -> use Heuristic directly
        if (legalActions.size() <= 1 || isSimpleAttackStep(legalActions) || consecutiveFailures >= 5) {
            return fallback.chooseFreeAction(state, legalActions);
        }

        // Only consult LLM when there are >= 2 distinct non-PASS options or a strategic PASS-vs-ACT choice
        String key = buildRequestKey(state, legalActions);
        if (key.equals(pendingKey) && pendingFuture != null) {
            if (!pendingFuture.isDone()) {
                return AiFreeAction.waitAsync();
            }
            int idx = -1;
            try {
                idx = pendingFuture.getNow(-1);
            } catch (Exception ignored) {}
            pendingKey = null;
            pendingFuture = null;
            if (idx >= 0 && idx < legalActions.size()) {
                AiFreeAction chosen = legalActions.get(idx);
                System.out.println("[AI-LLM] Chose #" + idx + ": " + chosen.label);
                return chosen;
            }
            return fallback.chooseFreeAction(state, legalActions);
        }

        // Start a fresh async LLM query on worker thread without blocking JavaFX
        String userPrompt = buildFreeActionPrompt(state, legalActions);
        int optionCount = legalActions.size();
        pendingKey = key;
        pendingFuture = CompletableFuture.supplyAsync(() -> querySingleChoice(userPrompt, optionCount), executor);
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

    private int querySingleChoice(String userPrompt, int optionCount) {
        try {
            String body = buildChatCompletionRequestJson(model, SYSTEM_PROMPT, userPrompt);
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
                return -1;
            }
            String content = extractAssistantContent(resp.body());
            int idx = parseSingleChoiceIndex(content, optionCount);
            if (idx >= 0) {
                consecutiveFailures = 0;
                return idx;
            }
            recordFailure("Unparseable LLM response: " + truncate(content, 80));
            return -1;
        } catch (Exception e) {
            recordFailure(e.getClass().getSimpleName() + ": " + e.getMessage());
            return -1;
        }
    }

    private void recordFailure(String reason) {
        consecutiveFailures++;
        long now = System.currentTimeMillis();
        if (now - lastErrorLogMs >= 5000L) {
            lastErrorLogMs = now;
            System.out.println("[AI-LLM] Fallback to Heuristic (" + reason + ", failures=" + consecutiveFailures + ")");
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
        StringBuilder sb = new StringBuilder(512);
        sb.append("STATE: ").append(state != null ? state.toCompactJson() : "{}").append("\nOPTIONS:\n");
        for (int i = 0; i < legal.size(); i++) {
            AiFreeAction a = legal.get(i);
            sb.append(i).append(": ").append(a.kind.name()).append(" - ").append(a.label)
              .append(" (heuristic=").append(String.format("%.1f", a.heuristicScore)).append(")\n");
        }
        sb.append("Respond ONLY with JSON: {\"choice\": <number>}");
        return sb.toString();
    }

    public static String buildChatCompletionRequestJson(String model, String systemPrompt, String userPrompt) {
        return "{\"model\":\"" + escapeJson(model) + "\","
                + "\"temperature\":0.1,"
                + "\"max_tokens\":64,"
                + "\"messages\":["
                + "{\"role\":\"system\",\"content\":\"" + escapeJson(systemPrompt) + "\"},"
                + "{\"role\":\"user\",\"content\":\"" + escapeJson(userPrompt) + "\"}"
                + "]}";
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
