package offline.ai;

/**
 * Selectable difficulty levels for the Tactical Heuristic AI.
 */
public enum AiDifficulty {
    EASY(0.28, 0, false, false),
    NORMAL(0.06, 1, true, true),
    HARD(0.0, 2, true, true);

    /** Random noise amplitude applied to option scores (0.0 = deterministic optimal). */
    public final double noiseAmplitude;
    /** Ener reserve target for defensive ARTS / Assist LRIG during opponent's turn. */
    public final int defensiveEnerReserve;
    /** Whether AI actively uses defensive Cut-In / Attack-timing Assist LRIGs. */
    public final boolean useDefensiveCutIn;
    /** Whether AI tracks lethal windows and prioritizes open lanes aggressively. */
    public final boolean useLethalAwareness;

    AiDifficulty(double noiseAmplitude, int defensiveEnerReserve, boolean useDefensiveCutIn, boolean useLethalAwareness) {
        this.noiseAmplitude = noiseAmplitude;
        this.defensiveEnerReserve = defensiveEnerReserve;
        this.useDefensiveCutIn = useDefensiveCutIn;
        this.useLethalAwareness = useLethalAwareness;
    }

    public static AiDifficulty parse(String s) {
        if (s == null) return NORMAL;
        try {
            return AiDifficulty.valueOf(s.trim().toUpperCase());
        } catch (Exception e) {
            return NORMAL;
        }
    }
}
