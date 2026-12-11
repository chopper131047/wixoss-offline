package offline.ai;

import offline.ai.AiStateSerializer.AiBoardSnapshot;
import offline.common.OfflineConfig;
import open.batoru.data.CardConst.CardColor;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Zero-Shot Deck-Adaptive Hybrid LLM AiDecisionProvider (OpenAI-compatible: Ollama Local / Gemini / OpenAI).
 * Uses zero external dependencies (JDK 21 java.net.http.HttpClient).
 *
 * Hybrid Design:
 * - Reads a cached per-deck AiDeckPlaybook (generated once per unique decklist SHA-256) so switching to
 *   any WIXOSS deck immediately gives the LLM the deck's strategy, combos, and card priorities.
 * - Evaluates Strategic Free Actions (Main / Attack-Pre / Defense) AND Overlay Prompts
 *   (Mulligan, Ener Charge, Search/Recover, Discard, Target, Mode Choice, Catalog Craft, Optional Yes/No)
 *   asynchronously on a background worker thread so JavaFX always stays 60fps.
 * - Fast-paths trivial/forced/Guard choices to the Playbook-driven HeuristicDecisionProvider (0ms).
 * - Any network error, timeout, or invalid JSON automatically falls back to HeuristicDecisionProvider
 *   so a match can NEVER hang or crash.
 */
public final class LlmDecisionProvider implements AiDecisionProvider {

    private static final Pattern CHOICE_INT_PATTERN = Pattern.compile("\"choice\"\\s*:\\s*(-?\\d+)");
    private static final Pattern STANCE_STR_PATTERN = Pattern.compile("\"stance\"\\s*:\\s*\"([^\"]+)\"");
    private static final Pattern PLAN_STR_PATTERN = Pattern.compile("\"plan\"\\s*:\\s*\"([^\"]+)\"");
    private static final Pattern CHOICES_ARR_PATTERN = Pattern.compile("\"choices\"\\s*:\\s*\\[([^\\]]*)\\]");
    private static final Pattern YES_BOOL_PATTERN = Pattern.compile("\"yes\"\\s*:\\s*(true|false)", Pattern.CASE_INSENSITIVE);
    private static final Pattern ANY_INT_PATTERN = Pattern.compile("-?\\d+");
    private static final Pattern THINK_BLOCK_PATTERN = Pattern.compile("<think>[\\s\\S]*?</think>", Pattern.CASE_INSENSITIVE);
    private static final Pattern OLLAMA_TAG_NAME_PATTERN = Pattern.compile("\"name\"\\s*:\\s*\"([^\"]+)\"");
    private static final long FAILURE_COOLDOWN_MS = 20_000L;

    private static final String SYSTEM_PROMPT =
            "You are a competitive WIXOSS TCG AI using 2-Turn Lookahead (Turn T offense + Turn T+1 survival). "
                    + "Follow PLAYBOOK combos and read the real card effect text after '::' on each OPTION so you pilot any deck accurately. "
                    + "Respect WIXOSS rules: ALWAYS play permanent game-long Emblem ARTS (tagged Emblem) FIRST on Turn 1; "
                    + "protect Ener/colors for next LRIG Grow (up to Lv3), use draw/search/setup before committing SIGNI, "
                    + "save Defense ARTS for opponent's Attack Phase unless closing lethal, and conserve Ener/ARTS for Turn T+1 when low on Life. "
                    + "You may override heuristic scores when PLAYBOOK synergy or real card text makes another option stronger. "
                    + "Reply ONLY with compact JSON: {\"choice\": <index>, \"stance\": \"ALL_IN_LETHAL|TEMPO_PRESSURE|GROW_RAMP|CONSERVE_DEFENSE\", \"plan\": \"<max 8 words>\"}";

    private static final String OVERLAY_MULTI_SYSTEM_PROMPT =
            "You are a competitive WIXOSS TCG AI resolving a card/mode selection prompt. "
                    + "Follow PLAYBOOK strategy, Ener color/Grow needs, and the exact prompt instruction and card texts. "
                    + "Pick strictly between minPicks and maxPicks distinct valid indices from OPTIONS. "
                    + "Reply ONLY with JSON: {\"choices\": [<indices>]}";

    private static final String OVERLAY_YESNO_SYSTEM_PROMPT =
            "You are a competitive WIXOSS TCG AI deciding whether to activate an optional card effect. "
                    + "Follow PLAYBOOK strategy and the current board state. Say false if the cost hurts your Grow/Defense or yields no value. "
                    + "Reply ONLY with JSON: {\"yes\": true|false}";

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

    private static final class OverlayMultiResult {
        final List<Integer> choices;
        final long latencyMs;

        OverlayMultiResult(List<Integer> choices, long latencyMs) {
            this.choices = choices;
            this.latencyMs = latencyMs;
        }
    }

    private static final class OverlayYesNoResult {
        final Boolean yes;
        final long latencyMs;

        OverlayYesNoResult(Boolean yes, long latencyMs) {
            this.yes = yes;
            this.latencyMs = latencyMs;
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

    // Single-slot async request state for free actions (accessed on JavaFX thread)
    private String pendingKey = null;
    private List<Integer> pendingShownToOrig = null;
    private CompletableFuture<LlmChoiceResult> pendingFuture = null;

    // Single-slot async request state for overlay prompts (accessed on JavaFX thread)
    private String pendingOverlayKey = null;
    private CompletableFuture<OverlayMultiResult> pendingMultiFuture = null;
    private CompletableFuture<OverlayYesNoResult> pendingYesNoFuture = null;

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
        // Non-blocking startup: load/synthesize Deck Playbook (0ms if already cached by Launcher!) + pre-warm Ollama
        this.executor.submit(this::initializePlaybookAndWarmup);
    }

    public void shutdown() {
        executor.shutdownNow();
    }

    @Override
    public boolean isLlmHybridMode() {
        return true;
    }

    @Override
    public boolean isWaitingAsync() {
        return (pendingFuture != null && !pendingFuture.isDone())
                || (pendingMultiFuture != null && !pendingMultiFuture.isDone())
                || (pendingYesNoFuture != null && !pendingYesNoFuture.isDone());
    }

    // ==================== Free Actions ====================

    @Override
    public AiFreeAction chooseFreeAction(AiBoardSnapshot state, List<AiFreeAction> legalActions) {
        if (legalActions == null || legalActions.isEmpty()) {
            return AiFreeAction.pass("no legal actions");
        }
        // Fast path: 1 option, SIGNI/LRIG attack step, or temporary cooldown after repeated failures -> use Heuristic directly
        if (legalActions.size() <= 1 || isSimpleAttackStep(legalActions) || isInFailureCooldown()) {
            return fallback.chooseFreeAction(state, legalActions);
        }

        String key = buildRequestKey(state, legalActions);
        if (key.equals(pendingKey) && pendingFuture != null) {
            if (!pendingFuture.isDone()) {
                return AiFreeAction.waitAsync();
            }
            LlmChoiceResult res = null;
            try {
                res = pendingFuture.getNow(null);
            } catch (Exception ignored) {}
            List<Integer> mapping = pendingShownToOrig;
            pendingKey = null;
            pendingShownToOrig = null;
            pendingFuture = null;
            if (res != null && mapping != null && res.choiceIndex >= 0 && res.choiceIndex < mapping.size()) {
                int origIdx = mapping.get(res.choiceIndex);
                if (origIdx >= 0 && origIdx < legalActions.size()) {
                    if (res.stance != null) {
                        AiTurnLookahead.overrideActiveStance(state, res.stance, res.plan, difficulty, true);
                    }
                    AiFreeAction chosen = legalActions.get(origIdx);
                    String stanceTag = (res.stance != null) ? (" [" + res.stance.name() + "]") : "";
                    System.out.println("[AI-LLM] Chose #" + origIdx + stanceTag + " (" + res.latencyMs + "ms): " + chosen.label);
                    return chosen;
                }
            }
            return fallback.chooseFreeAction(state, legalActions);
        }

        // Compact bounded option list so 4B local models stay crisp & fast while keeping all strategic abilities
        boolean isLocal = isOllamaEndpoint(endpoint);
        List<Integer> shownToOrig = selectCompactOptionIndices(legalActions, isLocal ? 10 : 14);
        List<AiFreeAction> shownActions = new ArrayList<>(shownToOrig.size());
        for (int idx : shownToOrig) {
            shownActions.add(legalActions.get(idx));
        }

        String userPrompt = buildFreeActionPrompt(state, shownActions, difficulty, isLocal);
        int optionCount = shownActions.size();
        pendingKey = key;
        pendingShownToOrig = shownToOrig;
        pendingFuture = CompletableFuture.supplyAsync(() -> queryStructuredChoice(userPrompt, optionCount), executor);
        return AiFreeAction.waitAsync();
    }

    // ==================== Overlay Decisions (Full Async LLM + Playbook Heuristic Fallback) ====================

    @Override
    public List<Integer> chooseCardIndices(AiBoardSnapshot state, AiPromptContext ctx,
                                           List<AiCardOption> candidates, int minPicks, int maxPicks) {
        if (candidates == null || candidates.isEmpty() || maxPicks <= 0) {
            return fallback.chooseCardIndices(state, ctx, candidates, minPicks, maxPicks);
        }
        int effMin = Math.max(0, Math.min(minPicks, candidates.size()));
        int effMax = Math.max(effMin, Math.min(maxPicks, candidates.size()));
        if (ctx != null && ctx.kind == PromptKind.ENER_CHARGE) {
            effMax = Math.min(effMax, 1);
        }

        // Fast-path deterministic / trivial cases (0ms):
        // - Guard step (handled cleanly by live LRIG damage protection check)
        // - Single option when mandatory, or forced pick-all (effMin == effMax == candidates.size())
        // - Ordering leftover LOOKED/REVEALED cards onto the bottom of the deck (zero tactical value for an LLM call)
        // - Local 4B Mulligan (small local models oscillate between [] and returning all 5; Playbook-driven Heuristic
        //   already uses the LLM Playbook's mulliganKeep/enerPriority + exact curve math in 0ms!)
        // - Failure cooldown
        // - Ener charge when all candidate cards have the exact same name
        boolean isGuard = (state != null && state.guardStep)
                || (ctx != null && (ctx.kind == PromptKind.GUARD_YES_NO || ctx.kind == PromptKind.GUARD_COST));
        boolean forcedAll = (effMin == effMax && effMin >= candidates.size());
        boolean singleMandatory = (candidates.size() <= 1 && effMin >= 1);
        boolean localMulligan = (ctx != null && ctx.kind == PromptKind.MULLIGAN && isOllamaEndpoint(endpoint));
        boolean trivialSameEner = (ctx != null && ctx.kind == PromptKind.ENER_CHARGE && countDistinctCardNames(candidates) <= 1 && effMin >= 1);
        boolean trivialBottomOrder = (ctx != null
                && (ctx.targetHint == open.batoru.core.gameplay.pickers.TargetFilter.TargetHint.BOTTOM
                || ctx.targetHint == open.batoru.core.gameplay.pickers.TargetFilter.TargetHint.TOP)
                && candidates.get(0).isOwnCard
                && (candidates.get(0).location == open.batoru.core.gameplay.GameConst.CardLocation.LOOKED
                || candidates.get(0).location == open.batoru.core.gameplay.GameConst.CardLocation.REVEALED));
        if (isGuard || forcedAll || singleMandatory || localMulligan || trivialSameEner || trivialBottomOrder || isInFailureCooldown()) {
            return fallback.chooseCardIndices(state, ctx, candidates, minPicks, maxPicks);
        }

        String key = buildCardOverlayKey(state, ctx, candidates, effMin, effMax);
        if (key.equals(pendingOverlayKey) && pendingMultiFuture != null) {
            if (!pendingMultiFuture.isDone()) {
                return null; // Wait async without blocking JavaFX
            }
            OverlayMultiResult res = null;
            try {
                res = pendingMultiFuture.getNow(null);
            } catch (Exception ignored) {}
            pendingOverlayKey = null;
            pendingMultiFuture = null;
            if (res != null && res.choices != null) {
                List<Integer> validated = validateMultiIndices(res.choices, candidates.size(), effMin, effMax);
                if (validated != null) {
                    System.out.println("[AI-LLM] Overlay " + (ctx != null ? ctx.kind : "CARD")
                            + " (" + res.latencyMs + "ms) -> " + describePickedCards(candidates, validated));
                    return validated;
                }
            }
            return fallback.chooseCardIndices(state, ctx, candidates, minPicks, maxPicks);
        }

        boolean isLocal = isOllamaEndpoint(endpoint);
        String prompt = buildCardChoicePrompt(state, ctx, candidates, effMin, effMax, isLocal);
        int candCount = candidates.size();
        int fMin = effMin;
        int fMax = effMax;
        pendingOverlayKey = key;
        pendingYesNoFuture = null;
        pendingMultiFuture = CompletableFuture.supplyAsync(() -> queryMultiChoice(prompt, candCount, fMin, fMax), executor);
        return null;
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
    public Boolean chooseYesNoAsync(AiBoardSnapshot state, AiPromptContext ctx) {
        // Fast-path deterministic prompts (Guard, Warn, Cost Reduction, empty description, cooldown)
        if (ctx == null || isInFailureCooldown()) {
            return fallback.chooseYesNo(state, ctx);
        }
        boolean isGuard = (state != null && state.guardStep) || ctx.kind == PromptKind.GUARD_YES_NO;
        String titleLow = ctx.title.toLowerCase(Locale.ROOT);
        String descLow = ctx.description.toLowerCase(Locale.ROOT);
        boolean deterministic = isGuard || ctx.isCostReductionPrompt
                || titleLow.contains("warn") || descLow.contains("skip")
                || descLow.contains("will be wasted")
                || ctx.description.trim().isEmpty();
        if (deterministic) {
            return fallback.chooseYesNo(state, ctx);
        }

        String key = "YN|" + (state != null ? state.turnCount : 0) + "|"
                + (state != null && state.phase != null ? state.phase.name() : "?") + "|"
                + ctx.title + "|" + truncate(ctx.description, 100);
        if (key.equals(pendingOverlayKey) && pendingYesNoFuture != null) {
            if (!pendingYesNoFuture.isDone()) {
                return null;
            }
            OverlayYesNoResult res = null;
            try {
                res = pendingYesNoFuture.getNow(null);
            } catch (Exception ignored) {}
            pendingOverlayKey = null;
            pendingYesNoFuture = null;
            if (res != null && res.yes != null) {
                System.out.println("[AI-LLM] Yes/No (" + res.latencyMs + "ms) -> " + (res.yes ? "YES" : "NO"));
                return res.yes;
            }
            return fallback.chooseYesNo(state, ctx);
        }

        String prompt = buildYesNoPrompt(state, ctx);
        pendingOverlayKey = key;
        pendingMultiFuture = null;
        pendingYesNoFuture = CompletableFuture.supplyAsync(() -> queryYesNo(prompt), executor);
        return null;
    }

    @Override
    public List<Integer> chooseModeIndices(AiBoardSnapshot state, AiPromptContext ctx,
                                           List<String> enabledModes, int minPicks, int maxPicks) {
        if (enabledModes == null || enabledModes.size() <= 1 || maxPicks <= 0 || isInFailureCooldown()) {
            return fallback.chooseModeIndices(state, ctx, enabledModes, minPicks, maxPicks);
        }
        int effMin = Math.max(0, Math.min(minPicks, enabledModes.size()));
        int effMax = Math.max(effMin, Math.min(maxPicks, enabledModes.size()));
        if (effMin == effMax && effMin >= enabledModes.size()) {
            return fallback.chooseModeIndices(state, ctx, enabledModes, minPicks, maxPicks);
        }

        String key = "MODE|" + (state != null ? state.turnCount : 0) + "|"
                + (state != null && state.phase != null ? state.phase.name() : "?") + "|"
                + effMin + "-" + effMax + "|" + String.join(";", enabledModes);
        if (key.equals(pendingOverlayKey) && pendingMultiFuture != null) {
            if (!pendingMultiFuture.isDone()) {
                return null;
            }
            OverlayMultiResult res = null;
            try {
                res = pendingMultiFuture.getNow(null);
            } catch (Exception ignored) {}
            pendingOverlayKey = null;
            pendingMultiFuture = null;
            if (res != null && res.choices != null) {
                List<Integer> validated = validateMultiIndices(res.choices, enabledModes.size(), effMin, effMax);
                if (validated != null) {
                    System.out.println("[AI-LLM] ModeChoice (" + res.latencyMs + "ms) -> " + validated);
                    return validated;
                }
            }
            return fallback.chooseModeIndices(state, ctx, enabledModes, minPicks, maxPicks);
        }

        String prompt = buildModeChoicePrompt(state, ctx, enabledModes, effMin, effMax);
        int count = enabledModes.size();
        pendingOverlayKey = key;
        pendingYesNoFuture = null;
        pendingMultiFuture = CompletableFuture.supplyAsync(() -> queryMultiChoice(prompt, count, effMin, effMax), executor);
        return null;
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
        if (options == null || options.size() <= 1 || isInFailureCooldown()) {
            return fallback.chooseCatalogOptions(state, ctx, options, minPicks);
        }
        int effMin = Math.max(1, Math.min(minPicks, options.size()));
        if (effMin >= options.size()) {
            return fallback.chooseCatalogOptions(state, ctx, options, minPicks);
        }

        StringBuilder keySb = new StringBuilder("CAT|");
        keySb.append(state != null ? state.turnCount : 0).append('|').append(effMin).append('|');
        for (AiCatalogOption o : options) keySb.append(o.imageSet).append(',');
        String key = keySb.toString();

        if (key.equals(pendingOverlayKey) && pendingMultiFuture != null) {
            if (!pendingMultiFuture.isDone()) {
                return null;
            }
            OverlayMultiResult res = null;
            try {
                res = pendingMultiFuture.getNow(null);
            } catch (Exception ignored) {}
            pendingOverlayKey = null;
            pendingMultiFuture = null;
            if (res != null && res.choices != null) {
                List<Integer> validated = validateMultiIndices(res.choices, options.size(), effMin, effMin);
                if (validated != null && !validated.isEmpty()) {
                    System.out.println("[AI-LLM] Catalog (" + res.latencyMs + "ms) -> " + validated);
                    return validated;
                }
            }
            return fallback.chooseCatalogOptions(state, ctx, options, minPicks);
        }

        String prompt = buildCatalogChoicePrompt(state, ctx, options, effMin);
        int count = options.size();
        pendingOverlayKey = key;
        pendingYesNoFuture = null;
        pendingMultiFuture = CompletableFuture.supplyAsync(() -> queryMultiChoice(prompt, count, effMin, effMin), executor);
        return null;
    }

    // ==================== HTTP & Worker Logic ====================

    private void initializePlaybookAndWarmup() {
        // 1. Load cached LLM playbook (0ms if Launcher already analyzed it!) or synthesize once for headless runs
        try {
            String deckPathStr = OfflineConfig.getAiDeckPath();
            if (deckPathStr != null && !deckPathStr.isEmpty()) {
                Path p = Path.of(deckPathStr);
                if (Files.exists(p)) {
                    AiDeckPlaybook pb = AiDeckAnalyzer.loadOrSynthesizeBlocking(
                            p, endpoint, model, apiKey, OfflineConfig.DEFAULT_LLM_ANALYSIS_TIMEOUT_MS, false);
                    if (pb != null) {
                        AiStateSerializer.setActiveDeckPlaybook(pb);
                    }
                }
            }
        } catch (Exception ignored) {}

        // 2. Pre-warm local Ollama so the model is hot in VRAM before Turn 1
        if (isOllamaEndpoint(this.endpoint)) {
            preWarmLocalOllama();
        }
    }

    private LlmChoiceResult queryStructuredChoice(String userPrompt, int optionCount) {
        long startNs = System.nanoTime();
        try {
            String body = buildChatCompletionRequestJson(endpoint, model, SYSTEM_PROMPT, userPrompt);
            String respBody = sendLlmPost(body);
            if (respBody == null) return null;
            String content = extractAssistantContent(respBody);
            LlmChoiceResult parsed = parseChoiceWithPlan(content, optionCount);
            if (parsed != null && parsed.choiceIndex >= 0) {
                parsed.latencyMs = (System.nanoTime() - startNs) / 1_000_000L;
                resetFailures();
                return parsed;
            }
            recordFailure("Unparseable LLM choice: " + truncate(content, 80));
            return null;
        } catch (Exception e) {
            recordFailure(e.getClass().getSimpleName() + ": " + e.getMessage());
            return null;
        }
    }

    private OverlayMultiResult queryMultiChoice(String userPrompt, int optionCount, int minPicks, int maxPicks) {
        long startNs = System.nanoTime();
        try {
            String body = buildMultiChoiceRequestJson(endpoint, model, OVERLAY_MULTI_SYSTEM_PROMPT, userPrompt);
            String respBody = sendLlmPost(body);
            if (respBody == null) return null;
            String content = extractAssistantContent(respBody);
            List<Integer> parsed = parseMultiChoiceIndicesAllowEmpty(content, optionCount, minPicks, maxPicks);
            if (parsed != null) {
                long ms = (System.nanoTime() - startNs) / 1_000_000L;
                resetFailures();
                return new OverlayMultiResult(parsed, ms);
            }
            recordFailure("Unparseable LLM multi-choice: " + truncate(content, 80));
            return null;
        } catch (Exception e) {
            recordFailure(e.getClass().getSimpleName() + ": " + e.getMessage());
            return null;
        }
    }

    private OverlayYesNoResult queryYesNo(String userPrompt) {
        long startNs = System.nanoTime();
        try {
            String body = buildYesNoRequestJson(endpoint, model, OVERLAY_YESNO_SYSTEM_PROMPT, userPrompt);
            String respBody = sendLlmPost(body);
            if (respBody == null) return null;
            String content = extractAssistantContent(respBody);
            Boolean ans = parseYesNoChoice(content);
            if (ans != null) {
                long ms = (System.nanoTime() - startNs) / 1_000_000L;
                resetFailures();
                return new OverlayYesNoResult(ans, ms);
            }
            recordFailure("Unparseable LLM yes/no: " + truncate(content, 80));
            return null;
        } catch (Exception e) {
            recordFailure(e.getClass().getSimpleName() + ": " + e.getMessage());
            return null;
        }
    }

    private String sendLlmPost(String body) throws Exception {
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
        return resp.body();
    }

    private void preWarmLocalOllama() {
        try {
            String body = buildChatCompletionRequestJson(endpoint, model,
                    "Reply ONLY JSON: {\"choice\":0,\"stance\":\"TEMPO_PRESSURE\",\"plan\":\"ready\"}", "OPTIONS:\n0: READY");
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

    private void resetFailures() {
        consecutiveFailures = 0;
        cooldownUntilMs = 0L;
    }

    private boolean isInFailureCooldown() {
        if (cooldownUntilMs <= 0L) return false;
        long now = System.currentTimeMillis();
        if (now < cooldownUntilMs) return true;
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

    /**
     * Selects up to maxOptions non-redundant options while preserving PASS at index 0,
     * keeping all distinct abilities/spells first, and top PLAY_SIGNI lane placements.
     */
    public static List<Integer> selectCompactOptionIndices(List<AiFreeAction> legal, int maxOptions) {
        List<Integer> out = new ArrayList<>();
        if (legal == null || legal.isEmpty()) return out;
        if (legal.size() <= maxOptions) {
            for (int i = 0; i < legal.size(); i++) out.add(i);
            return out;
        }
        // 1. Always include PASS_PHASE first
        for (int i = 0; i < legal.size(); i++) {
            if (legal.get(i).kind == FreeActionKind.PASS_PHASE) {
                out.add(i);
                break;
            }
        }
        // 2. Include all non-SIGNI strategic actions (Spells, LRIG Deck Abilities, Field Action Abilities) sorted by score
        List<Integer> abilityIdx = new ArrayList<>();
        List<Integer> signiIdx = new ArrayList<>();
        for (int i = 0; i < legal.size(); i++) {
            if (out.contains(i)) continue;
            FreeActionKind k = legal.get(i).kind;
            if (k == FreeActionKind.PLAY_SIGNI) signiIdx.add(i);
            else abilityIdx.add(i);
        }
        abilityIdx.sort(Comparator.comparingDouble((Integer i) -> legal.get(i).heuristicScore).reversed());
        signiIdx.sort(Comparator.comparingDouble((Integer i) -> legal.get(i).heuristicScore).reversed());

        int maxAbilities = Math.max(4, maxOptions - 5);
        for (int i = 0; i < abilityIdx.size() && out.size() < maxOptions && i < maxAbilities; i++) {
            out.add(abilityIdx.get(i));
        }
        // 3. Add top PLAY_SIGNI moves (at most 2 lanes per card name so diverse cards appear)
        Map<String, Integer> signiPerCard = new HashMap<>();
        for (int idx : signiIdx) {
            if (out.size() >= maxOptions) break;
            String lbl = legal.get(idx).label;
            int arrow = lbl.indexOf("->");
            String cardKey = arrow > 0 ? lbl.substring(0, arrow).trim() : lbl;
            int count = signiPerCard.getOrDefault(cardKey, 0);
            if (count >= 2) continue;
            signiPerCard.put(cardKey, count + 1);
            out.add(idx);
        }
        // Fill any remaining slots
        for (int idx : signiIdx) {
            if (out.size() >= maxOptions) break;
            if (!out.contains(idx)) out.add(idx);
        }
        return out;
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

    private static String buildCardOverlayKey(AiBoardSnapshot state, AiPromptContext ctx,
                                              List<AiCardOption> cands, int minP, int maxP) {
        StringBuilder sb = new StringBuilder(128);
        sb.append("CARD|").append(state != null ? state.turnCount : 0).append('|')
          .append(state != null && state.phase != null ? state.phase.name() : "?").append('|')
          .append(ctx != null ? ctx.kind.name() : "?").append('|')
          .append(minP).append('-').append(maxP).append('|');
        for (AiCardOption c : cands) {
            sb.append(c.index).append(':').append(c.name).append(',');
        }
        return sb.toString();
    }

    private static int countDistinctCardNames(List<AiCardOption> cands) {
        Set<String> names = new HashSet<>();
        for (AiCardOption c : cands) {
            names.add(c.name + "|" + c.location);
        }
        return names.size();
    }

    private static String describePickedCards(List<AiCardOption> cands, List<Integer> indices) {
        if (indices.isEmpty()) return "[]";
        List<String> names = new ArrayList<>();
        for (int idx : indices) {
            if (idx >= 0 && idx < cands.size()) {
                names.add(idx + ":" + cands.get(idx).name);
            }
        }
        return names.toString();
    }

    private static List<Integer> validateMultiIndices(List<Integer> raw, int maxExclusive, int minPicks, int maxPicks) {
        if (raw == null) return null;
        List<Integer> out = new ArrayList<>();
        for (Integer v : raw) {
            if (v != null && v >= 0 && v < maxExclusive && !out.contains(v) && out.size() < maxPicks) {
                out.add(v);
            }
        }
        if (out.size() < minPicks) return null;
        return out;
    }

    // ==================== Prompt Builders ====================

    public static String buildFreeActionPrompt(AiBoardSnapshot state, List<AiFreeAction> legal) {
        return buildFreeActionPrompt(state, legal, AiDifficulty.HARD, true);
    }

    public static String buildFreeActionPrompt(AiBoardSnapshot state, List<AiFreeAction> legal, AiDifficulty diff) {
        return buildFreeActionPrompt(state, legal, diff, true);
    }

    public static String buildFreeActionPrompt(AiBoardSnapshot state, List<AiFreeAction> legal, AiDifficulty diff, boolean isLocal) {
        StringBuilder sb = new StringBuilder(1280);
        if (state != null) {
            appendPlaybookHeader(sb, state);
            appendSummaryLine(sb, state);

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
            appendCompactBoardLines(sb, state);
        }
        int snippetCap = isLocal ? 90 : 140;
        sb.append("OPTIONS:\n");
        for (int i = 0; i < legal.size(); i++) {
            AiFreeAction a = legal.get(i);
            sb.append(i).append(": ").append(a.kind.name()).append(" - ").append(a.label)
              .append(" (heuristic=").append(String.format("%.1f", a.heuristicScore)).append(")");
            if (a.effectSnippet != null && !a.effectSnippet.isEmpty()) {
                sb.append(" :: ").append(truncate(a.effectSnippet, snippetCap));
            }
            sb.append("\n");
        }
        sb.append("Reply ONLY JSON: {\"choice\": <index>, \"stance\": \"ALL_IN_LETHAL|TEMPO_PRESSURE|GROW_RAMP|CONSERVE_DEFENSE\", \"plan\": \"<max 8 words>\"}");
        return sb.toString();
    }

    public static String buildCardChoicePrompt(AiBoardSnapshot state, AiPromptContext ctx,
                                               List<AiCardOption> candidates, int minPicks, int maxPicks, boolean isLocal) {
        StringBuilder sb = new StringBuilder(1024);
        if (state != null) {
            appendPlaybookHeader(sb, state);
            appendSummaryLine(sb, state);
            if (ctx == null || ctx.kind != PromptKind.MULLIGAN) {
                appendCompactBoardLines(sb, state);
            }
        }
        String kindName = ctx != null ? ctx.kind.name() : "CARD";
        sb.append("PROMPT: ").append(kindName)
          .append(" | Pick ").append(minPicks).append("..").append(maxPicks).append(" card(s)");
        if (ctx != null && ctx.targetHint != null) sb.append(" [Hint=").append(ctx.targetHint.name()).append("]");
        if (ctx != null && !ctx.title.isEmpty()) sb.append(" | Title: ").append(truncate(ctx.title, 60));
        if (ctx != null && !ctx.description.isEmpty()) {
            sb.append("\nEFFECT: ").append(AiAbilityClassifier.cleanCardTextForPrompt(ctx.description, 150));
        }
        if (ctx != null && ctx.kind == PromptKind.MULLIGAN) {
            sb.append("\nNOTE: MULLIGAN - put ONLY BAD/UNPLAYABLE cards to RETURN/REDRAW in choices (e.g. Lv3 SIGNI or dead Spells). "
                    + "DO NOT include Lv1 SIGNI, GUARD/Servants, or mulliganKeep cards in choices - leave them OUT to KEEP them! "
                    + "Return {\"choices\": []} if your hand is already playable.");
        } else if (ctx != null && ctx.kind == PromptKind.ENER_CHARGE) {
            sb.append("\nNOTE: Select 0 or 1 card to put into your Ener Zone. Check nextGrow colors & PLAYBOOK ENER_TARGETS.");
        }
        sb.append("\nOPTIONS:\n");
        int textCap = isLocal ? 75 : 120;
        int limit = Math.min(candidates.size(), isLocal ? 12 : 18);
        for (int i = 0; i < limit; i++) {
            AiCardOption c = candidates.get(i);
            sb.append(i).append(": ").append(c.name)
              .append(" [").append(c.isOwnCard ? "OWN" : "OPP").append(" ").append(c.cardType);
            if (c.level > 0) sb.append(" Lv").append(c.level);
            if (c.power > 0) sb.append(" ").append((int) c.power);
            if (c.primaryColor != null && !"COLORLESS".equals(c.primaryColor)) sb.append(" ").append(c.primaryColor);
            if (c.isServant) sb.append(" GUARD");
            if (c.location != null) sb.append(" @").append(c.location.name());
            sb.append("]");
            String cleanText = AiAbilityClassifier.cleanCardTextForPrompt(c.abilitySummary, textCap);
            if (!cleanText.isEmpty()) sb.append(" :: ").append(cleanText);
            sb.append("\n");
        }
        sb.append("Reply ONLY JSON: {\"choices\": [<").append(minPicks).append("..").append(maxPicks).append(" indices>]}");
        return sb.toString();
    }

    public static String buildModeChoicePrompt(AiBoardSnapshot state, AiPromptContext ctx,
                                               List<String> enabledModes, int minPicks, int maxPicks) {
        StringBuilder sb = new StringBuilder(768);
        if (state != null) {
            appendPlaybookHeader(sb, state);
            appendSummaryLine(sb, state);
            appendCompactBoardLines(sb, state);
        }
        sb.append("PROMPT: MODE_CHOICE | Pick ").append(minPicks).append("..").append(maxPicks).append(" mode(s)");
        if (ctx != null && !ctx.title.isEmpty()) sb.append(" | ").append(truncate(ctx.title, 60));
        sb.append("\nMODES:\n");
        for (int i = 0; i < enabledModes.size(); i++) {
            sb.append(i).append(": ").append(AiAbilityClassifier.cleanCardTextForPrompt(enabledModes.get(i), 150)).append("\n");
        }
        sb.append("Reply ONLY JSON: {\"choices\": [<").append(minPicks).append("..").append(maxPicks).append(" indices>]}");
        return sb.toString();
    }

    public static String buildCatalogChoicePrompt(AiBoardSnapshot state, AiPromptContext ctx,
                                                  List<AiCatalogOption> options, int minPicks) {
        StringBuilder sb = new StringBuilder(768);
        if (state != null) {
            appendPlaybookHeader(sb, state);
            appendSummaryLine(sb, state);
            appendCompactBoardLines(sb, state);
        }
        sb.append("PROMPT: CATALOG_CRAFT | Pick ").append(minPicks).append(" card(s)");
        if (ctx != null && !ctx.description.isEmpty()) {
            sb.append(" | ").append(AiAbilityClassifier.cleanCardTextForPrompt(ctx.description, 120));
        }
        sb.append("\nOPTIONS:\n");
        int limit = Math.min(options.size(), 12);
        for (int i = 0; i < limit; i++) {
            AiCatalogOption o = options.get(i);
            sb.append(i).append(": ").append(o.name);
            if (o.level > 0) sb.append(" (Lv").append(o.level).append(",").append((int) o.power).append(")");
            String cleanText = AiAbilityClassifier.cleanCardTextForPrompt(o.description, 110);
            if (!cleanText.isEmpty()) sb.append(" :: ").append(cleanText);
            sb.append("\n");
        }
        sb.append("Reply ONLY JSON: {\"choices\": [<").append(minPicks).append(" index(es)>]}");
        return sb.toString();
    }

    public static String buildYesNoPrompt(AiBoardSnapshot state, AiPromptContext ctx) {
        StringBuilder sb = new StringBuilder(640);
        if (state != null) {
            appendPlaybookHeader(sb, state);
            appendSummaryLine(sb, state);
            appendCompactBoardLines(sb, state);
        }
        sb.append("PROMPT: OPTIONAL_ABILITY_YES_NO");
        if (ctx != null && !ctx.title.isEmpty()) sb.append(" | ").append(truncate(ctx.title, 60));
        if (ctx != null && !ctx.description.isEmpty()) {
            sb.append("\nEFFECT: ").append(AiAbilityClassifier.cleanCardTextForPrompt(ctx.description, 200));
        }
        sb.append("\nReply ONLY JSON: {\"yes\": true|false}");
        return sb.toString();
    }

    private static void appendPlaybookHeader(StringBuilder sb, AiBoardSnapshot state) {
        if (state.deckPlaybook != null) {
            String block = state.deckPlaybook.toCompactPromptBlock();
            if (!block.isEmpty()) {
                sb.append(block).append("\n");
                return;
            }
        }
        if (state.deckBlueprintSummary != null && !state.deckBlueprintSummary.isEmpty()) {
            sb.append("DECK_BLUEPRINT: ").append(state.deckBlueprintSummary).append("\n");
        }
    }

    private static void appendSummaryLine(StringBuilder sb, AiBoardSnapshot state) {
        sb.append("SUMMARY: T").append(state.turnCount)
          .append(" ").append(state.phase != null ? state.phase.name() : "?")
          .append(" | Life ").append(state.ownLifeCloth).append(" vs ").append(state.oppLifeCloth)
          .append(" | Ener ").append(state.ownEnerTotal)
          .append(" (nextGrow=").append(state.nextGrowEnerCost)
          .append(", defArts=").append(state.ownDefenseArtsRemaining)
          .append(", minDefE=").append(state.cheapestDefenseArtsCost).append(")")
          .append(" | LRIG Lv").append(state.ownLrigLevel).append(" vs Lv").append(state.oppLrigLevel)
          .append(" | SIGNI ").append(state.countOwnSigni()).append("/3 vs ").append(state.countOppSigni()).append("/3")
          .append(" | Hand ").append(state.ownHandCount).append(" (Guards=").append(state.ownServantsInHand).append(")")
          .append(" | Trash ").append(state.ownTrashCount).append("/").append(state.oppTrashCount);
        if (state.ownEnerByColor != null && !state.ownEnerByColor.isEmpty()) {
            sb.append(" | EnerColors=");
            int cIdx = 0;
            for (Map.Entry<CardColor, Integer> e : state.ownEnerByColor.entrySet()) {
                if (e.getValue() == null || e.getValue() <= 0) continue;
                if (cIdx > 0) sb.append(",");
                sb.append(shortColor(e.getKey())).append(e.getValue());
                cIdx++;
            }
        }
        sb.append("\n");
    }

    private static String shortColor(CardColor c) {
        if (c == null) return "X";
        switch (c) {
            case WHITE: return "W";
            case RED: return "R";
            case BLUE: return "B";
            case GREEN: return "G";
            case BLACK: return "K";
            default: return "X";
        }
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

    // ==================== Endpoint & Request JSON Builders ====================

    public static boolean isOllamaEndpoint(String endpointUrl) {
        if (endpointUrl == null) return false;
        String low = endpointUrl.trim().toLowerCase();
        return low.contains(":11434") || low.contains(":11435") || low.contains("ollama");
    }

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

    public static String buildMultiChoiceRequestJson(String endpointUrl, String model, String systemPrompt, String userPrompt) {
        StringBuilder sb = new StringBuilder(512);
        sb.append("{\"model\":\"").append(escapeJson(model)).append("\",")
          .append("\"temperature\":0.1,")
          .append("\"max_tokens\":48,");
        if (isOllamaEndpoint(endpointUrl)) {
            sb.append("\"response_format\":{\"type\":\"json_schema\",\"json_schema\":{\"name\":\"wixoss_choices\",\"strict\":true,\"schema\":{\"type\":\"object\",\"properties\":{\"choices\":{\"type\":\"array\",\"items\":{\"type\":\"integer\"}}},\"required\":[\"choices\"],\"additionalProperties\":false}}},")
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

    public static String buildYesNoRequestJson(String endpointUrl, String model, String systemPrompt, String userPrompt) {
        StringBuilder sb = new StringBuilder(512);
        sb.append("{\"model\":\"").append(escapeJson(model)).append("\",")
          .append("\"temperature\":0.1,")
          .append("\"max_tokens\":24,");
        if (isOllamaEndpoint(endpointUrl)) {
            sb.append("\"response_format\":{\"type\":\"json_schema\",\"json_schema\":{\"name\":\"wixoss_yesno\",\"strict\":true,\"schema\":{\"type\":\"object\",\"properties\":{\"yes\":{\"type\":\"boolean\"}},\"required\":[\"yes\"],\"additionalProperties\":false}}},")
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

    // ==================== Response Parsers ====================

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
        if (cleaned.matches("^-?\\d+$")) {
            try {
                int v = Integer.parseInt(cleaned);
                return (v >= 0 && v < maxExclusive) ? v : -1;
            } catch (NumberFormatException ignored) {}
        }
        return -1;
    }

    public static List<Integer> parseMultiChoiceIndices(String content, int maxExclusive, int minPicks, int maxPicks) {
        List<Integer> parsed = parseMultiChoiceIndicesAllowEmpty(content, maxExclusive, minPicks, maxPicks);
        return parsed != null ? parsed : new ArrayList<>();
    }

    /**
     * Parses {"choices": [...]} distinguishing a valid empty selection [] (when minPicks==0,
     * e.g. keep entire opening hand on Mulligan) from a parse failure (returns null).
     */
    public static List<Integer> parseMultiChoiceIndicesAllowEmpty(String content, int maxExclusive, int minPicks, int maxPicks) {
        if (content == null || content.isEmpty() || maxExclusive <= 0 || maxPicks < 0) return null;
        String cleaned = THINK_BLOCK_PATTERN.matcher(content).replaceAll("").trim();
        Matcher m = CHOICES_ARR_PATTERN.matcher(cleaned);
        if (!m.find()) return null;
        List<Integer> out = new ArrayList<>();
        Matcher nums = ANY_INT_PATTERN.matcher(m.group(1));
        while (nums.find() && out.size() < maxPicks) {
            try {
                int v = Integer.parseInt(nums.group());
                if (v >= 0 && v < maxExclusive && !out.contains(v)) {
                    out.add(v);
                }
            } catch (NumberFormatException ignored) {}
        }
        if (out.size() < minPicks) {
            return null;
        }
        return out;
    }

    public static Boolean parseYesNoChoice(String content) {
        if (content == null || content.trim().isEmpty()) return null;
        String cleaned = THINK_BLOCK_PATTERN.matcher(content).replaceAll("").trim();
        Matcher m = YES_BOOL_PATTERN.matcher(cleaned);
        if (m.find()) {
            return Boolean.parseBoolean(m.group(1).toLowerCase(Locale.ROOT));
        }
        String low = cleaned.toLowerCase(Locale.ROOT);
        if ("true".equals(low) || "yes".equals(low)) return Boolean.TRUE;
        if ("false".equals(low) || "no".equals(low)) return Boolean.FALSE;
        return null;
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
