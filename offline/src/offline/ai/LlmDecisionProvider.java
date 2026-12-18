package offline.ai;

import offline.ai.AiStateSerializer.AiBoardSnapshot;
import offline.common.OfflineConfig;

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

    private static final long FAILURE_COOLDOWN_MS = 20_000L;

    private static final String SYSTEM_PROMPT =
            "You are a competitive WIXOSS TCG AI using 2-Turn Lookahead (Turn T offense + Turn T+1 survival). "
                    + "Follow PLAYBOOK combos and read the real card effect text after '::' on each OPTION so you pilot any deck accurately. "
                    + "Respect WIXOSS rules: Playing SIGNI from hand is FREE (0 Ener) up to LRIG Level & Limit — NEVER pass Main Phase with playable SIGNI and open lanes; "
                    + "Each normal SIGNI deals 1 damage (regardless of power) unless it has Double Crush; "
                    + "SIGNI on board CANNOT block LRIG attacks — keep your last GUARD/Servant in HAND (never play it to field unless closing lethal); "
                    + "In DEFENSE step (ATTACK_DEF), NOW is your ONLY chance to use Defense ARTS — NEVER press PASS when facing lethal or holding playable Defense ARTS; "
                    + "ALWAYS play permanent game-long Emblem ARTS (tagged Emblem) FIRST on Turn 1; "
                    + "protect Ener/colors for next LRIG Grow (up to Lv3), use draw/search/setup before committing SIGNI, "
                    + "save Defense ARTS for opponent's Attack Phase unless closing lethal, and conserve Ener/ARTS for Turn T+1 when low on Life. "
                    + "You may override heuristic scores when PLAYBOOK synergy or real card text makes another option stronger. "
                    + "Reply ONLY with compact JSON: {\"choice\": <index>, \"stance\": \"ALL_IN_LETHAL|TEMPO_PRESSURE|GROW_RAMP|CONSERVE_DEFENSE\", \"plan\": \"<max 8 words>\", \"reason\": \"<short tactical reason>\"}";

    private static final String OVERLAY_MULTI_SYSTEM_PROMPT =
            "You are a competitive WIXOSS TCG AI resolving a card/mode selection prompt. "
                    + "Follow PLAYBOOK strategy, Ener color/Grow needs, and the exact prompt instruction and card texts. "
                    + "Charging a card to Ener removes it from hand (never charge your only GUARD/Servant). Prefer higher (heuristic=...) options unless a combo requires otherwise. "
                    + "Pick strictly between minPicks and maxPicks distinct valid indices from OPTIONS. "
                    + "Reply ONLY with JSON: {\"choices\": [<indices>], \"reason\": \"<short reason>\"}";

    private static final String OVERLAY_YESNO_SYSTEM_PROMPT =
            "You are a competitive WIXOSS TCG AI deciding whether to activate an optional card effect. "
                    + "Follow PLAYBOOK strategy and the current board state. Say false if the cost hurts your Grow/Defense or yields no value. "
                    + "Reply ONLY with JSON: {\"yes\": true|false, \"reason\": \"<short reason>\"}";

    public static final class LlmChoiceResult {
        public final int choiceIndex;
        public final AiTurnLookahead.StrategicStance stance;
        public final String plan;
        public final String reason;
        public long latencyMs;
        public String tokenUsage = "";

        public LlmChoiceResult(int choiceIndex, AiTurnLookahead.StrategicStance stance, String plan) {
            this(choiceIndex, stance, plan, "");
        }

        public LlmChoiceResult(int choiceIndex, AiTurnLookahead.StrategicStance stance, String plan, String reason) {
            this.choiceIndex = choiceIndex;
            this.stance = stance;
            this.plan = plan != null ? plan : "";
            this.reason = reason != null ? reason : "";
        }
    }

    private static final class OverlayMultiResult {
        final List<Integer> choices;
        final long latencyMs;
        final String reason;
        final String tokenUsage;

        OverlayMultiResult(List<Integer> choices, long latencyMs, String reason, String tokenUsage) {
            this.choices = choices;
            this.latencyMs = latencyMs;
            this.reason = reason != null ? reason : "";
            this.tokenUsage = tokenUsage != null ? tokenUsage : "";
        }
    }

    private static final class OverlayYesNoResult {
        final Boolean yes;
        final long latencyMs;
        final String reason;
        final String tokenUsage;

        OverlayYesNoResult(Boolean yes, long latencyMs, String reason, String tokenUsage) {
            this.yes = yes;
            this.latencyMs = latencyMs;
            this.reason = reason != null ? reason : "";
            this.tokenUsage = tokenUsage != null ? tokenUsage : "";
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
                    if (shouldGuardrailLlmChoice(state, legalActions, chosen)) {
                        System.out.println("[AI-LLM] Guardrail overrode '" + chosen.label + "' -> Heuristic");
                        return fallback.chooseFreeAction(state, legalActions);
                    }
                    String stanceTag = (res.stance != null) ? (" [" + res.stance.name() + "]") : "";
                    System.out.println("[AI-LLM] Chose #" + origIdx + stanceTag + " (" + formatMetrics(res.latencyMs, res.tokenUsage) + "): "
                            + chosen.label + formatReasonSuffix(res.reason));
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
        boolean riseBasePick = (ctx != null && ctx.targetHint == open.batoru.core.gameplay.pickers.TargetFilter.TargetHint.RISE);
        boolean optionalMovePick = (ctx != null && effMin == 0
                && ctx.targetHint == open.batoru.core.gameplay.pickers.TargetFilter.TargetHint.MOVE);
        if (isGuard || forcedAll || singleMandatory || localMulligan || trivialSameEner || trivialBottomOrder || riseBasePick || optionalMovePick || isInFailureCooldown()) {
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
                            + " (" + formatMetrics(res.latencyMs, res.tokenUsage) + ") -> " + describePickedCards(candidates, validated)
                            + formatReasonSuffix(res.reason));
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
                + ctx.title + "|" + LlmPromptAndProtocol.truncate(ctx.description, 100);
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
                System.out.println("[AI-LLM] Yes/No (" + formatMetrics(res.latencyMs, res.tokenUsage) + ") -> " + (res.yes ? "YES" : "NO")
                        + formatReasonSuffix(res.reason));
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
                    System.out.println("[AI-LLM] ModeChoice (" + formatMetrics(res.latencyMs, res.tokenUsage) + ") -> " + validated
                            + formatReasonSuffix(res.reason));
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
                    System.out.println("[AI-LLM] Catalog (" + formatMetrics(res.latencyMs, res.tokenUsage) + ") -> " + validated
                            + formatReasonSuffix(res.reason));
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
                parsed.tokenUsage = LlmPromptAndProtocol.parseTokenUsage(respBody);
                resetFailures();
                return parsed;
            }
            recordFailure("Unparseable LLM choice: " + LlmPromptAndProtocol.truncate(content, 80));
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
                return new OverlayMultiResult(parsed, ms, LlmPromptAndProtocol.parseReason(content),
                        LlmPromptAndProtocol.parseTokenUsage(respBody));
            }
            recordFailure("Unparseable LLM multi-choice: " + LlmPromptAndProtocol.truncate(content, 80));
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
                return new OverlayYesNoResult(ans, ms, LlmPromptAndProtocol.parseReason(content),
                        LlmPromptAndProtocol.parseTokenUsage(respBody));
            }
            recordFailure("Unparseable LLM yes/no: " + LlmPromptAndProtocol.truncate(content, 80));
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
                    "Reply ONLY JSON: {\"choice\":0,\"stance\":\"TEMPO_PRESSURE\",\"plan\":\"ready\",\"reason\":\"ok\"}", "OPTIONS:\n0: READY");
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

    private static String formatReasonSuffix(String reason) {
        return (reason != null && !reason.isEmpty()) ? (" | reason: " + reason) : "";
    }

    private static String formatMetrics(long latencyMs, String tokenUsage) {
        return (tokenUsage != null && !tokenUsage.isEmpty())
                ? (latencyMs + "ms, " + tokenUsage)
                : (latencyMs + "ms");
    }

    /** Prevents 4B/reasoning LLMs from passing Defense step over high-value Defense ARTS or dumping the last Guard onto T1 field. */
    private static boolean shouldGuardrailLlmChoice(AiBoardSnapshot state, List<AiFreeAction> legalActions, AiFreeAction chosen) {
        if (state == null || chosen == null) return false;
        if (chosen.kind == FreeActionKind.PASS_PHASE && state.phase == open.batoru.core.gameplay.GameConst.GamePhase.ATTACK_DEF) {
            for (AiFreeAction a : legalActions) {
                if (a.kind == FreeActionKind.USE_LRIG_DECK_ABILITY && a.heuristicScore >= 40.0) {
                    return true;
                }
            }
        }
        if (chosen.kind == FreeActionKind.PLAY_SIGNI && chosen.label != null && chosen.label.contains("Servant")
                && state.ownServantsInHand <= 1 && chosen.heuristicScore < 0.0) {
            return true;
        }
        return false;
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

    // ==================== Delegated Prompt, Request & Parser Helpers ====================

    public static String buildFreeActionPrompt(AiBoardSnapshot state, List<AiFreeAction> legal) {
        return LlmPromptAndProtocol.buildFreeActionPrompt(state, legal, AiDifficulty.HARD, true);
    }

    public static String buildFreeActionPrompt(AiBoardSnapshot state, List<AiFreeAction> legal, AiDifficulty diff) {
        return LlmPromptAndProtocol.buildFreeActionPrompt(state, legal, diff, true);
    }

    public static String buildFreeActionPrompt(AiBoardSnapshot state, List<AiFreeAction> legal, AiDifficulty diff, boolean isLocal) {
        return LlmPromptAndProtocol.buildFreeActionPrompt(state, legal, diff, isLocal);
    }

    public static String buildCardChoicePrompt(AiBoardSnapshot state, AiPromptContext ctx,
                                               List<AiCardOption> candidates, int minPicks, int maxPicks, boolean isLocal) {
        return LlmPromptAndProtocol.buildCardChoicePrompt(state, ctx, candidates, minPicks, maxPicks, isLocal);
    }

    public static String buildModeChoicePrompt(AiBoardSnapshot state, AiPromptContext ctx,
                                               List<String> enabledModes, int minPicks, int maxPicks) {
        return LlmPromptAndProtocol.buildModeChoicePrompt(state, ctx, enabledModes, minPicks, maxPicks);
    }

    public static String buildCatalogChoicePrompt(AiBoardSnapshot state, AiPromptContext ctx,
                                                  List<AiCatalogOption> options, int minPicks) {
        return LlmPromptAndProtocol.buildCatalogChoicePrompt(state, ctx, options, minPicks);
    }

    public static String buildYesNoPrompt(AiBoardSnapshot state, AiPromptContext ctx) {
        return LlmPromptAndProtocol.buildYesNoPrompt(state, ctx);
    }

    public static boolean isOllamaEndpoint(String endpointUrl) {
        return LlmPromptAndProtocol.isOllamaEndpoint(endpointUrl);
    }

    public static String deriveOllamaTagsUrl(String endpointUrl) {
        return LlmPromptAndProtocol.deriveOllamaTagsUrl(endpointUrl);
    }

    public static List<String> parseOllamaTagsModels(String jsonBody) {
        return LlmPromptAndProtocol.parseOllamaTagsModels(jsonBody);
    }

    public static String buildChatCompletionRequestJson(String model, String systemPrompt, String userPrompt) {
        return LlmPromptAndProtocol.buildChatCompletionRequestJson(model, systemPrompt, userPrompt);
    }

    public static String buildChatCompletionRequestJson(String endpointUrl, String model, String systemPrompt, String userPrompt) {
        return LlmPromptAndProtocol.buildChatCompletionRequestJson(endpointUrl, model, systemPrompt, userPrompt);
    }

    public static String buildMultiChoiceRequestJson(String endpointUrl, String model, String systemPrompt, String userPrompt) {
        return LlmPromptAndProtocol.buildMultiChoiceRequestJson(endpointUrl, model, systemPrompt, userPrompt);
    }

    public static String buildYesNoRequestJson(String endpointUrl, String model, String systemPrompt, String userPrompt) {
        return LlmPromptAndProtocol.buildYesNoRequestJson(endpointUrl, model, systemPrompt, userPrompt);
    }

    public static String extractAssistantContent(String jsonBody) {
        return LlmPromptAndProtocol.extractAssistantContent(jsonBody);
    }

    public static LlmChoiceResult parseChoiceWithPlan(String content, int maxExclusive) {
        return LlmPromptAndProtocol.parseChoiceWithPlan(content, maxExclusive);
    }

    public static int parseSingleChoiceIndex(String content, int maxExclusive) {
        return LlmPromptAndProtocol.parseSingleChoiceIndex(content, maxExclusive);
    }

    public static List<Integer> parseMultiChoiceIndices(String content, int maxExclusive, int minPicks, int maxPicks) {
        return LlmPromptAndProtocol.parseMultiChoiceIndices(content, maxExclusive, minPicks, maxPicks);
    }

    public static List<Integer> parseMultiChoiceIndicesAllowEmpty(String content, int maxExclusive, int minPicks, int maxPicks) {
        return LlmPromptAndProtocol.parseMultiChoiceIndicesAllowEmpty(content, maxExclusive, minPicks, maxPicks);
    }

    public static Boolean parseYesNoChoice(String content) {
        return LlmPromptAndProtocol.parseYesNoChoice(content);
    }
}
