package offline.ai;

import javafx.animation.KeyFrame;
import javafx.animation.Timeline;
import javafx.util.Duration;
import offline.ai.AiStateSerializer.AiBoardSnapshot;
import offline.common.OfflineConfig;
import open.batoru.core.Game;
import open.batoru.core.gameplay.ActionQueue;
import open.batoru.core.gameplay.control.PlayerControl;

import java.lang.reflect.Field;

/**
 * Drives the AI opponent inside Client 2 on the JavaFX Application Thread.
 * Respects configurable action pacing (delayMs), avoids double-triggers, and stops cleanly on game end.
 */
public final class AiController {

    private static Timeline loop;
    private static volatile boolean running = false;

    private final AiDifficulty difficulty;
    private final AiDecisionProvider provider;
    private final AiOverlayResolver overlayResolver;
    private final AiPhaseStrategy phaseStrategy;
    private final int delayMs;

    private long lastActionTimeMs = 0L;
    private long lastDiagTimeMs = 0L;
    private int consecutiveStalls = 0;

    private AiController(AiDifficulty difficulty, int delayMs) {
        this.difficulty = difficulty;
        this.delayMs = delayMs;
        // Phase 2 uses HeuristicDecisionProvider; Phase 3 can swap in LlmDecisionProvider here
        this.provider = new HeuristicDecisionProvider(difficulty);
        this.overlayResolver = new AiOverlayResolver(provider);
        this.phaseStrategy = new AiPhaseStrategy(provider, difficulty, overlayResolver);
    }

    public static synchronized void start() {
        if (running) return;
        AiDifficulty diff = AiDifficulty.parse(OfflineConfig.getAiDifficulty());
        int delay = OfflineConfig.getAiDelayMs();
        AiController ctrl = new AiController(diff, delay);
        running = true;

        System.out.println("[AiController] Started! engine=" + OfflineConfig.getAiEngine()
                + ", difficulty=" + diff + ", delayMs=" + delay
                + ", hideWindow=" + OfflineConfig.isAiWindowHidden());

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
                return;
            }

            // 2. When PlayerControl is unlocked, no effect chain is mid-resolution, and ActionQueue is idle,
            //    evaluate free actions (Main / Attack / Defense Cut-In)
            ActionQueue aq = game.getActionQueue();
            boolean effectComplete = (game.getGameRules() == null
                    || game.getGameRules().getEffectProcessor() == null
                    || game.getGameRules().getEffectProcessor().isComplete());
            if (!pcLocked && effectComplete && aq != null && !aq.isBusy()) {
                if (phaseStrategy.stepIdlePhase(state)) {
                    lastActionTimeMs = now;
                    lastDiagTimeMs = now;
                    consecutiveStalls = 0;
                    return;
                }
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
}
