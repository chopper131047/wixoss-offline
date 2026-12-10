package offline.ai;

/**
 * Selectable difficulty levels for the Tactical Heuristic AI.
 * - EASY: Relaxed, beginner-friendly / deck-testing mode (higher noise, greedy plays, no cut-ins).
 * - NORMAL: Smart, balanced WIXOSS play (3-lane planner, Grow Ener protection, threat targeting, mild noise).
 * - HARD: Optimal deterministic play-to-win mode (0 noise, full combo sequencing, exact lethal & defense math).
 */
public enum AiDifficulty {
    EASY(0.35, 0, false, false, false, false, false),
    NORMAL(0.05, 1, true, true, true, true, true),
    HARD(0.0, 2, true, true, true, true, true);

    /** Random noise amplitude applied to option scores (0.0 = deterministic optimal). */
    public final double noiseAmplitude;
    /** Baseline Ener reserve target for defensive ARTS / Assist LRIG during opponent's turn. */
    public final int defensiveEnerReserve;
    /** Whether AI actively uses defensive Cut-In / Attack-timing Assist LRIGs. */
    public final boolean useDefensiveCutIn;
    /** Whether AI tracks lethal windows and prioritizes open lanes aggressively. */
    public final boolean useLethalAwareness;
    /** Whether AI runs the exact 3-lane Limit optimizer and resource-first Main Phase sequencing. */
    public final boolean useThreeLanePlanner;
    /** Whether AI protects exact Ener & colors needed for the next Center LRIG Grow. */
    public final boolean useGrowEnerReserve;
    /** Whether AI uses full threat-aware targeting, buff matchups, and smart attack ordering. */
    public final boolean useSmartTactics;

    AiDifficulty(double noiseAmplitude, int defensiveEnerReserve, boolean useDefensiveCutIn,
                 boolean useLethalAwareness, boolean useThreeLanePlanner,
                 boolean useGrowEnerReserve, boolean useSmartTactics) {
        this.noiseAmplitude = noiseAmplitude;
        this.defensiveEnerReserve = defensiveEnerReserve;
        this.useDefensiveCutIn = useDefensiveCutIn;
        this.useLethalAwareness = useLethalAwareness;
        this.useThreeLanePlanner = useThreeLanePlanner;
        this.useGrowEnerReserve = useGrowEnerReserve;
        this.useSmartTactics = useSmartTactics;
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
