package offline.ai;

import javafx.animation.KeyFrame;
import javafx.animation.Timeline;
import javafx.util.Duration;
import offline.ai.AiStateSerializer.AiBoardSnapshot;
import offline.common.OfflineConfig;
import open.batoru.core.Game;
import open.batoru.core.gameplay.ActionQueue;
import open.batoru.core.gameplay.IdleStateCoordinator;
import open.batoru.core.gameplay.RuleProcessing;
import open.batoru.core.gameplay.control.PlayerControl;

import java.lang.reflect.Field;
import java.util.Collection;

/**
 * Drives the AI opponent inside Client 2 on the JavaFX Application Thread.
 * Respects configurable action pacing (delayMs), avoids double-triggers, and stops cleanly on game end.
 */
public final class AiController {

    private static Timeline loop;
    private static volatile boolean running = false;
    private static AiController activeInstance;

    private final AiDifficulty difficulty;
    private final AiDecisionProvider provider;
    private final AiOverlayResolver overlayResolver;
    private final AiPhaseStrategy phaseStrategy;
    private final int delayMs;

    private long lastActionTimeMs = 0L;
    private long lastDiagTimeMs = 0L;
    private int consecutiveStalls = 0;
    private int lastStableProcessedOrder = -1;
    private int stableIdleTicks = 0;

    private AiController(AiDifficulty difficulty, int delayMs) {
        this.difficulty = difficulty;
        this.delayMs = delayMs;
        String engine = OfflineConfig.getAiEngine();
        if ("LLM".equalsIgnoreCase(engine) || "LLM_HYBRID".equalsIgnoreCase(engine)) {
            this.provider = new LlmDecisionProvider(difficulty);
        } else {
            this.provider = new HeuristicDecisionProvider(difficulty);
        }
        this.overlayResolver = new AiOverlayResolver(provider);
        this.phaseStrategy = new AiPhaseStrategy(provider, difficulty, overlayResolver);
    }

    public static synchronized void start() {
        if (running) return;
        AiDifficulty diff = AiDifficulty.parse(OfflineConfig.getAiDifficulty());
        int delay = OfflineConfig.getAiDelayMs();
        AiController ctrl = new AiController(diff, delay);
        activeInstance = ctrl;
        running = true;

        System.out.println("[AiController] Started! engine=" + OfflineConfig.getAiEngine()
                + ", difficulty=" + diff + ", delayMs=" + delay
                + ", hideWindow=" + OfflineConfig.isAiWindowHidden()
                + (("LLM".equalsIgnoreCase(OfflineConfig.getAiEngine()) || "LLM_HYBRID".equalsIgnoreCase(OfflineConfig.getAiEngine()))
                ? (", llmModel=" + OfflineConfig.getLlmModel() + ", llmEndpoint=" + OfflineConfig.getLlmEndpoint()) : ""));

        loop = new Timeline(new KeyFrame(Duration.millis(250), e -> ctrl.tick()));
        loop.setCycleCount(Timeline.INDEFINITE);
        loop.play();
    }

    public static synchronized void stop() {
        running = false;
        if (loop != null) {
            loop.stop();
            loop = null;
        }
        if (activeInstance != null && activeInstance.provider instanceof LlmDecisionProvider) {
            ((LlmDecisionProvider) activeInstance.provider).shutdown();
        }
        activeInstance = null;
    }

    private void tick() {
        if (!running) return;
        try {
            Game game = Game.getCurrentGame();
            if (game == null) return;
            Game.GameState gs = game.getGameState();
            if (gs != Game.GameState.PRE_GAME && gs != Game.GameState.IN_PROGRESS) return;

            PlayerControl pc = game.getPlayerControl();
            if (pc == null) return;
            boolean pcLocked = isPlayerControlLocked(pc);

            long now = System.currentTimeMillis();
            if (now - lastActionTimeMs < delayMs) return;

            AiBoardSnapshot state = AiStateSerializer.captureLive();

            // 1. Always resolve open OverlayWindows / active Pickers first — even when PlayerControl.isLocked == true!
            //    Open!batoru's EffectProcessing.setIdle(false) locks PlayerControl during ALL ability resolution
            //    (Enter/Auto/LifeBurst/Spell/Guard prompts), while each OverlayWindow/Picker tracks its own isLocked().
            if (overlayResolver.resolveIfPresent(state)) {
                lastActionTimeMs = now;
                lastDiagTimeMs = now;
                consecutiveStalls = 0;
                stableIdleTicks = 0;
                return;
            }
            // If an async LLM overlay or free-action request is currently in-flight, wait cleanly
            // without running Step 2 idle-phase actions or emitting false [AI-DIAG] stall warnings.
            if (provider.isWaitingAsync()) {
                stableIdleTicks = 0;
                return;
            }

            // 2. When PlayerControl is unlocked, NOT in a Guard step, IdleStateCoordinator has no active
            //    busyObjects OR pending onNextIdle handlers, RuleProcessing has no pending actions/handlers/costs,
            //    effect chain is complete, ActionQueue is fully idle, AND the queue order has remained stable for
            //    2 consecutive ticks -> evaluate free actions (Main / Attack / Defense Cut-In).
            //    This prevents racing PASS/ATK against ActionDamage (after ActionAttackBattlePre), LifeBurst
            //    RuleProcessing, or ActionEmpty (@CALL: GUARD)!
            ActionQueue aq = game.getActionQueue();
            boolean effectComplete = (game.getGameRules() == null
                    || game.getGameRules().getEffectProcessor() == null
                    || game.getGameRules().getEffectProcessor().isComplete());
            boolean idleCoordClear = isIdleCoordinatorClear(game);
            boolean ruleProcClear = isRuleProcessingClear(game);
            boolean aqFullyIdle = aq != null && !aq.isBusy() && aq.getLastOrder() == aq.getLastProcessedOrder();
            if (!pcLocked && !state.guardStep && effectComplete && idleCoordClear && ruleProcClear && aqFullyIdle) {
                int curProcessed = aq.getLastProcessedOrder();
                if (curProcessed == lastStableProcessedOrder) {
                    stableIdleTicks++;
                } else {
                    lastStableProcessedOrder = curProcessed;
                    stableIdleTicks = 1;
                }
                if (stableIdleTicks >= 2 && phaseStrategy.stepIdlePhase(state)) {
                    lastActionTimeMs = now;
                    lastDiagTimeMs = now;
                    consecutiveStalls = 0;
                    stableIdleTicks = 0;
                    return;
                }
            } else {
                stableIdleTicks = 0;
                if (aq != null) lastStableProcessedOrder = aq.getLastProcessedOrder();
            }
            maybeLogStall(now, game, pc, pcLocked);
        } catch (Throwable t) {
            consecutiveStalls++;
            if (consecutiveStalls <= 5 || consecutiveStalls % 20 == 0) {
                System.err.println("[AiController] Tick error (#" + consecutiveStalls + "): " + t);
            }
        }
    }

    private void maybeLogStall(long now, Game game, PlayerControl pc, boolean pcLocked) {
        if (lastActionTimeMs == 0L) {
            lastActionTimeMs = now;
            return;
        }
        if (now - lastActionTimeMs < 5000L || now - lastDiagTimeMs < 5000L) return;
        String diag = AiOverlayResolver.describeActiveUiState(pc, pcLocked,
                game.getActionQueue() != null && game.getActionQueue().isBusy());
        if (diag != null) {
            lastDiagTimeMs = now;
            System.out.println("[AI-DIAG] " + diag);
        }
    }

    private static boolean isPlayerControlLocked(PlayerControl pc) {
        try {
            Field f = PlayerControl.class.getDeclaredField("isLocked");
            f.setAccessible(true);
            return f.getBoolean(pc);
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean isIdleCoordinatorClear(Game game) {
        try {
            IdleStateCoordinator coord = game.getIdleStateCoordinator();
            if (coord == null) return true;
            Field fBusy = IdleStateCoordinator.class.getDeclaredField("busyObjects");
            fBusy.setAccessible(true);
            Object vBusy = fBusy.get(coord);
            if (vBusy instanceof Collection && !((Collection<?>) vBusy).isEmpty()) {
                return false;
            }
            Field fHandlers = IdleStateCoordinator.class.getDeclaredField("handlers");
            fHandlers.setAccessible(true);
            Object vHandlers = fHandlers.get(coord);
            if (vHandlers instanceof Collection && !((Collection<?>) vHandlers).isEmpty()) {
                return false;
            }
        } catch (Exception ignored) {}
        return true;
    }

    private static boolean isRuleProcessingClear(Game game) {
        try {
            if (game.getGameRules() == null || game.getGameRules().getRuleProcessor() == null) return true;
            RuleProcessing rp = game.getGameRules().getRuleProcessor();
            Field fActions = RuleProcessing.class.getDeclaredField("ruleProcActions");
            fActions.setAccessible(true);
            Object vActions = fActions.get(rp);
            if (vActions instanceof Collection && !((Collection<?>) vActions).isEmpty()) {
                return false;
            }
            Field fHandlers = RuleProcessing.class.getDeclaredField("handlers");
            fHandlers.setAccessible(true);
            Object vHandlers = fHandlers.get(rp);
            if (vHandlers instanceof Collection && !((Collection<?>) vHandlers).isEmpty()) {
                return false;
            }
            Field fWait = RuleProcessing.class.getDeclaredField("waitingCosts");
            fWait.setAccessible(true);
            if (fWait.getInt(rp) > 0) {
                return false;
            }
        } catch (Exception ignored) {}
        return true;
    }
}
