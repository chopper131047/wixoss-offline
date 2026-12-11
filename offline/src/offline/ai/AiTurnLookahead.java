package offline.ai;

import offline.ai.AiStateSerializer.AiBoardSnapshot;
import offline.ai.AiStateSerializer.LaneSnapshot;
import open.batoru.core.gameplay.GameConst.GamePhase;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 2-Turn Strategic Lookahead & Turn Plan Memory engine.
 *
 * Simulates Turn T (our offense) and Turn T+1 (opponent's counter-attack) across 4 concrete
 * strategic stances in < 0.5ms (zero JavaFX dependencies, 100% unit-testable), and maintains
 * a coherent per-turn plan shared by both Offline Heuristic scoring and Hybrid Local LLM prompts.
 */
public final class AiTurnLookahead {

    public enum StrategicStance {
        ALL_IN_LETHAL,    // Commit Ener & Attack ARTS/removal to close the game on Turn T
        TEMPO_PRESSURE,   // Build strong 3-lane board + clear blockers while keeping balanced Ener
        GROW_RAMP,        // Strictly protect Grow Ener/colors and prioritize Draw/Ener Ramp
        CONSERVE_DEFENSE  // Hold Ener & Defense ARTS to survive opponent's T+1 counter-attack
    }

    public static final class StanceRollout {
        public final StrategicStance stance;
        public final int estDamageThisTurn;
        public final int projectedEnerEndOfTurn;
        public final int estOppCounterDamage;
        public final int estSurvivalBlocks;
        public final int targetEnerReserve;
        public final double utilityScore;
        public final String summary;

        public StanceRollout(StrategicStance stance, int estDamageThisTurn, int projectedEnerEndOfTurn,
                             int estOppCounterDamage, int estSurvivalBlocks, int targetEnerReserve,
                             double utilityScore, String summary) {
            this.stance = stance;
            this.estDamageThisTurn = estDamageThisTurn;
            this.projectedEnerEndOfTurn = projectedEnerEndOfTurn;
            this.estOppCounterDamage = estOppCounterDamage;
            this.estSurvivalBlocks = estSurvivalBlocks;
            this.targetEnerReserve = Math.max(0, targetEnerReserve);
            this.utilityScore = utilityScore;
            this.summary = summary != null ? summary : stance.name();
        }
    }

    public static final class TurnPlan {
        public final int turnCount;
        public final boolean ownTurn;
        public final StrategicStance stance;
        public final int targetEnerReserve;
        public final String rationale;
        public final boolean chosenByLlm;
        public final List<StanceRollout> candidates;
        public final List<String> actionsTaken;

        public TurnPlan(int turnCount, boolean ownTurn, StrategicStance stance, int targetEnerReserve,
                        String rationale, boolean chosenByLlm,
                        List<StanceRollout> candidates, List<String> actionsTaken) {
            this.turnCount = turnCount;
            this.ownTurn = ownTurn;
            this.stance = stance != null ? stance : StrategicStance.TEMPO_PRESSURE;
            this.targetEnerReserve = Math.max(0, targetEnerReserve);
            this.rationale = rationale != null ? rationale : "";
            this.chosenByLlm = chosenByLlm;
            this.candidates = candidates != null ? Collections.unmodifiableList(new ArrayList<>(candidates)) : Collections.emptyList();
            this.actionsTaken = actionsTaken != null ? Collections.unmodifiableList(new ArrayList<>(actionsTaken)) : Collections.emptyList();
        }
    }

    // Per-turn active plan memory (shared across Heuristic & LLM within a match)
    private static TurnPlan activePlan = null;
    private static int loggedPlanTurn = -1;
    private static boolean loggedPlanOwnTurn = false;

    public static synchronized void reset() {
        activePlan = null;
        loggedPlanTurn = -1;
        loggedPlanOwnTurn = false;
    }

    public static synchronized TurnPlan getActivePlan(AiBoardSnapshot state) {
        if (activePlan == null || state == null) return null;
        if (activePlan.turnCount != state.turnCount || activePlan.ownTurn != state.ownTurn) {
            return null;
        }
        return activePlan;
    }

    /**
     * Returns the active TurnPlan for this turn, or computes and caches the best 2-Turn Lookahead plan
     * on NORMAL/HARD. Returns null on EASY so beginner mode stays simple.
     */
    public static synchronized TurnPlan getOrComputePlan(AiBoardSnapshot state, AiDifficulty diff) {
        if (state == null || diff == null || !diff.useThreeLanePlanner) return null;
        if (activePlan != null && activePlan.turnCount == state.turnCount && activePlan.ownTurn == state.ownTurn) {
            return activePlan;
        }
        TurnPlan computed = computeBestPlan(state, diff);
        activePlan = computed;
        if (computed != null && (loggedPlanTurn != state.turnCount || loggedPlanOwnTurn != state.ownTurn)) {
            loggedPlanTurn = state.turnCount;
            loggedPlanOwnTurn = state.ownTurn;
            System.out.println("[AI-PLAN] T" + state.turnCount + (state.ownTurn ? " OWN" : " OPP")
                    + " Stance=" + computed.stance.name()
                    + " (reserve=" + computed.targetEnerReserve + "E) | " + computed.rationale);
        }
        return computed;
    }

    /**
     * Overrides the active TurnPlan stance (e.g. when Hybrid Local LLM explicitly selects a strategic stance).
     * Preserves actionsTaken recorded so far in the current turn.
     */
    public static synchronized TurnPlan overrideActiveStance(AiBoardSnapshot state, StrategicStance stance,
                                                             String customRationale, AiDifficulty diff, boolean byLlm) {
        if (state == null || stance == null) return activePlan;
        List<StanceRollout> rollouts = evaluateStances(state, diff != null ? diff : AiDifficulty.HARD);
        StanceRollout matched = null;
        for (StanceRollout r : rollouts) {
            if (r.stance == stance) {
                matched = r;
                break;
            }
        }
        int reserve = (matched != null) ? matched.targetEnerReserve : 0;
        String rationale = (customRationale != null && !customRationale.trim().isEmpty())
                ? customRationale.trim()
                : (matched != null ? matched.summary : stance.name());
        List<String> prevActions = (activePlan != null
                && activePlan.turnCount == state.turnCount
                && activePlan.ownTurn == state.ownTurn)
                ? activePlan.actionsTaken : Collections.emptyList();
        activePlan = new TurnPlan(state.turnCount, state.ownTurn, stance, reserve, rationale, byLlm, rollouts, prevActions);
        System.out.println("[AI-PLAN] T" + state.turnCount + (byLlm ? " [LLM]" : "")
                + " Stance=" + stance.name() + " (reserve=" + reserve + "E) | " + rationale);
        return activePlan;
    }

    /**
     * Records a completed action label into the current turn's memory so subsequent LLM queries
     * know what has already been played this turn (cross-click combo continuity).
     */
    public static synchronized void recordActionTaken(int turnCount, boolean ownTurn, String actionLabel) {
        if (actionLabel == null || actionLabel.trim().isEmpty()) return;
        String clean = actionLabel.trim();
        if (activePlan == null || activePlan.turnCount != turnCount || activePlan.ownTurn != ownTurn) {
            List<String> actions = new ArrayList<>();
            actions.add(clean);
            activePlan = new TurnPlan(turnCount, ownTurn, StrategicStance.TEMPO_PRESSURE, 0,
                    "Auto-initialized turn memory", false, Collections.emptyList(), actions);
            return;
        }
        List<String> updated = new ArrayList<>(activePlan.actionsTaken);
        updated.add(clean);
        if (updated.size() > 8) {
            updated = updated.subList(updated.size() - 8, updated.size());
        }
        activePlan = new TurnPlan(activePlan.turnCount, activePlan.ownTurn, activePlan.stance,
                activePlan.targetEnerReserve, activePlan.rationale, activePlan.chosenByLlm,
                activePlan.candidates, updated);
    }

    /**
     * Pure deterministic computation of the best 2-Turn Lookahead plan without mutating static cache.
     */
    public static TurnPlan computeBestPlan(AiBoardSnapshot state, AiDifficulty diff) {
        List<StanceRollout> rollouts = evaluateStances(state, diff != null ? diff : AiDifficulty.HARD);
        StanceRollout best = rollouts.get(0);
        for (StanceRollout r : rollouts) {
            if (r.utilityScore > best.utilityScore) {
                best = r;
            }
        }
        return new TurnPlan(state.turnCount, state.ownTurn, best.stance, best.targetEnerReserve,
                best.summary, false, rollouts, Collections.emptyList());
    }

    /**
     * Evaluates all 4 strategic stances using a fast 2-Turn (T & T+1) simulation.
     */
    public static List<StanceRollout> evaluateStances(AiBoardSnapshot state, AiDifficulty diff) {
        List<StanceRollout> out = new ArrayList<>(4);
        if (state == null) {
            out.add(new StanceRollout(StrategicStance.TEMPO_PRESSURE, 0, 0, 0, 0, 0, 50.0, "Default tempo"));
            return out;
        }

        boolean turn1First = (state.turnCount <= 1 && state.ownTurn);
        int baseOwnDmg = estimateTurnTOffenseDamage(state, false);
        int allInOwnDmg = estimateTurnTOffenseDamage(state, true);
        int oppCounterT1 = estimateTurnT1OpponentDamage(state);

        int defArtsRem = state.ownDefenseArtsRemaining;
        int minDefCost = state.cheapestDefenseArtsCost;
        // Fallback defense cost when snapshot didn't populate LRIG deck (e.g. minimal unit test snapshots)
        boolean assumeDefArtsExist = defArtsRem > 0 || (state.ownLrigDeckArts.isEmpty() && state.ownRecollectCount < 4);
        int effectiveDefCost = (defArtsRem > 0) ? Math.max(1, minDefCost) : Math.max(1, diff.defensiveEnerReserve);
        int growNeed = (state.ownLrigLevel < 3) ? Math.max(0, state.nextGrowEnerCost) : 0;

        // --- A. ALL_IN_LETHAL ---
        {
            int reserve = 0;
            int projEner = 0;
            int blocks = estimateSurvivalBlocks(state, projEner, assumeDefArtsExist, defArtsRem, effectiveDefCost);
            int netT1 = Math.max(0, oppCounterT1 - blocks);
            boolean lethalLikely = !turn1First && (allInOwnDmg >= state.oppLifeCloth + 1);
            boolean lethalPossible = !turn1First && (state.oppLifeCloth <= 2 && allInOwnDmg >= state.oppLifeCloth);
            boolean diesOnT1 = (netT1 > state.ownLifeCloth);

            double score = 30.0 + (allInOwnDmg * 12.0);
            if (turn1First) {
                score = -50.0; // Cannot attack on Turn 1 going first!
            } else if (lethalLikely) {
                score = 155.0 + (allInOwnDmg - state.oppLifeCloth) * 10.0;
            } else if (lethalPossible) {
                score = 122.0 + (diesOnT1 ? -15.0 : 12.0);
            } else {
                // Not lethal yet: committing 0 reserve when opponent threatens T+1 lethal is suicidal!
                score -= 25.0;
                if (diesOnT1) score -= 65.0;
                if (growNeed > 0 && state.ownEnerTotal <= growNeed + 1) score -= 35.0;
            }
            String sum = "T_dmg~" + allInOwnDmg + " vs oppLife=" + state.oppLifeCloth
                    + ", endE=" + projEner + ", T+1_risk=" + netT1 + (lethalLikely ? " [LETHAL!]" : "");
            out.add(new StanceRollout(StrategicStance.ALL_IN_LETHAL, allInOwnDmg, projEner,
                    oppCounterT1, blocks, reserve, score, sum));
        }

        // --- B. TEMPO_PRESSURE ---
        {
            int reserve = Math.min(state.ownEnerTotal, Math.max(growNeed, diff.defensiveEnerReserve));
            int projEner = Math.max(reserve, Math.min(state.ownEnerTotal, Math.max(1, state.ownEnerTotal - 2)));
            int blocks = estimateSurvivalBlocks(state, projEner, assumeDefArtsExist, defArtsRem, effectiveDefCost);
            int netT1 = Math.max(0, oppCounterT1 - blocks);
            boolean diesOnT1 = (netT1 > state.ownLifeCloth);

            double score = 88.0 + (baseOwnDmg * 6.0) - (netT1 * 5.0);
            if (diesOnT1) score -= 32.0;
            if (state.ownLifeCloth >= 4) score += 10.0;
            String sum = "T_dmg~" + baseOwnDmg + ", endE~" + projEner + ", T+1_netDmg~" + netT1
                    + " (blocks=" + blocks + ")";
            out.add(new StanceRollout(StrategicStance.TEMPO_PRESSURE, baseOwnDmg, projEner,
                    oppCounterT1, blocks, reserve, score, sum));
        }

        // --- C. GROW_RAMP ---
        {
            int reserve = Math.max(growNeed, Math.min(state.ownEnerTotal, 1));
            int projEner = Math.max(reserve, state.ownEnerTotal);
            int blocks = estimateSurvivalBlocks(state, projEner, assumeDefArtsExist, defArtsRem, effectiveDefCost);
            int netT1 = Math.max(0, oppCounterT1 - blocks);

            double score;
            if (state.ownLrigLevel >= 3) {
                score = 22.0; // Already max Center LRIG level
            } else {
                score = 72.0;
                if (turn1First) score += 45.0;
                if (growNeed > 0 && state.ownEnerTotal <= growNeed + 1) score += 42.0;
                if (state.ownHandCount <= 3) score += 14.0;
                if (netT1 > state.ownLifeCloth) score -= 28.0;
            }
            String sum = "Protect Lv" + (state.ownLrigLevel + 1) + " Grow (" + growNeed + "E), endE~"
                    + projEner + ", T+1_netDmg~" + netT1;
            out.add(new StanceRollout(StrategicStance.GROW_RAMP, Math.max(0, baseOwnDmg - 1), projEner,
                    oppCounterT1, blocks, reserve, score, sum));
        }

        // --- D. CONSERVE_DEFENSE ---
        {
            int desiredDefReserve = Math.max(effectiveDefCost, Math.max(growNeed, diff.defensiveEnerReserve));
            int reserve = Math.min(Math.max(desiredDefReserve, 2), Math.max(2, state.ownEnerTotal));
            if (state.ownEnerTotal < reserve) reserve = state.ownEnerTotal;
            int projEner = Math.max(reserve, state.ownEnerTotal);
            int blocks = estimateSurvivalBlocks(state, projEner, assumeDefArtsExist, defArtsRem, effectiveDefCost);
            int netT1 = Math.max(0, oppCounterT1 - blocks);

            // Check how much holding Ener actually saves us compared to spending down to 0 Ener
            int blocksAtZero = estimateSurvivalBlocks(state, 0, assumeDefArtsExist, defArtsRem, effectiveDefCost);
            int netAtZero = Math.max(0, oppCounterT1 - blocksAtZero);
            boolean savingPreventsDeath = (netAtZero > state.ownLifeCloth) && (netT1 <= state.ownLifeCloth);

            double score = 62.0;
            if (state.ownLifeCloth <= 2) score += 48.0;
            else if (state.ownLifeCloth <= 3) score += 28.0;
            if (savingPreventsDeath) score += 35.0;
            if (state.ownServantsInHand == 0 && oppCounterT1 >= 3) score += 16.0;
            if (defArtsRem > 0 && projEner >= effectiveDefCost) score += 14.0;
            if (state.ownLifeCloth >= 5) score -= 18.0; // Don't play overly passive at high Life!

            String sum = "Save " + reserve + "E for Defense (blocks=" + blocks
                    + " vs T+1_threat=" + oppCounterT1 + ", ownLife=" + state.ownLifeCloth + ")";
            out.add(new StanceRollout(StrategicStance.CONSERVE_DEFENSE, Math.max(0, baseOwnDmg - 1), projEner,
                    oppCounterT1, blocks, reserve, score, sum));
        }

        out.sort((a, b) -> Double.compare(b.utilityScore, a.utilityScore));
        return out;
    }

    /**
     * Parses a StrategicStance token from LLM JSON (e.g. "ALL_IN_LETHAL", "CONSERVE_DEFENSE").
     */
    public static StrategicStance parseStance(String raw) {
        if (raw == null || raw.trim().isEmpty()) return null;
        String norm = raw.trim().toUpperCase().replace('-', '_').replace(' ', '_');
        for (StrategicStance s : StrategicStance.values()) {
            if (s.name().equals(norm)) return s;
        }
        if (norm.contains("LETHAL") || norm.contains("ALL_IN")) return StrategicStance.ALL_IN_LETHAL;
        if (norm.contains("DEFENSE") || norm.contains("CONSERVE") || norm.contains("SURVIVE")) return StrategicStance.CONSERVE_DEFENSE;
        if (norm.contains("GROW") || norm.contains("RAMP")) return StrategicStance.GROW_RAMP;
        if (norm.contains("TEMPO") || norm.contains("PRESSURE")) return StrategicStance.TEMPO_PRESSURE;
        return null;
    }

    /**
     * Formats candidate stances into a compact block for LLM prompts.
     */
    public static String formatCandidatesForPrompt(List<StanceRollout> rollouts) {
        if (rollouts == null || rollouts.isEmpty()) return "";
        StringBuilder sb = new StringBuilder(256);
        for (StanceRollout r : rollouts) {
            sb.append("- ").append(r.stance.name())
              .append(" (score=").append(String.format("%.0f", r.utilityScore)).append("): ")
              .append(r.summary).append("\n");
        }
        return sb.toString();
    }

    private static int estimateTurnTOffenseDamage(AiBoardSnapshot state, boolean allIn) {
        if (state.turnCount <= 1 && state.ownTurn) return 0;
        int dmg = AiBoardEvaluator.estimateOwnPotentialDamage(state);

        // During Main Phase, account for empty lanes facing open opponent lanes that we can still fill from hand
        if (state.phase == GamePhase.MAIN) {
            int emptyOwn = Math.max(0, 3 - state.countOwnSigni());
            int playableInHand = 0;
            for (AiDecisionProvider.AiCardOption hc : state.ownHandCards) {
                if ("SIGNI".equals(hc.cardType) && hc.level <= Math.max(1, state.ownLrigLevel) && !hc.isServant) {
                    playableInHand++;
                }
            }
            int openOpp = Math.max(0, 3 - state.countOppSigni());
            int fillableOpen = Math.min(emptyOwn, Math.min(playableInHand, openOpp));
            dmg += fillableOpen;
        }

        // Discount LRIG attack slightly when opponent likely holds a Guard (Servant)
        if (!state.ownLrigDowned && state.oppHandCount >= 3 && dmg > 0) {
            dmg = Math.max(1, dmg - 1);
        }

        // All-In commits Ener / Attack ARTS / Removal to open 1-2 extra lanes
        if (allIn) {
            int extraOpeners = 0;
            if (state.ownEnerTotal >= 2 && state.countOppSigni() > 0) extraOpeners++;
            if (state.ownEnerTotal >= 4 && state.countOppSigni() >= 2) extraOpeners++;
            dmg += extraOpeners;
        }
        return Math.min(5, Math.max(0, dmg));
    }

    private static int estimateTurnT1OpponentDamage(AiBoardSnapshot state) {
        int oppNextLv = Math.min(3, state.oppLrigLevel + 1);
        int threat = 0;

        // Existing opponent SIGNI threats + empty own lanes
        int activeOppThreats = 0;
        for (LaneSnapshot opp : state.oppLanes) {
            if (!opp.occupied) continue;
            int d = AiBoardEvaluator.estimateLaneIncomingDamage(state, opp);
            if (d > 0) activeOppThreats += d;
        }
        int emptyOwnLanes = Math.max(0, 3 - state.countOwnSigni());
        threat = Math.max(activeOppThreats, Math.min(3, emptyOwnLanes));

        // On Turn T+1, opponent gets Draw 2 + Grow + Main Phase removal/openers
        int expectedOpeners = (oppNextLv >= 3) ? 2 : (oppNextLv == 2 ? 1 : 1);
        if (state.oppEnerTotal >= 3 && oppNextLv >= 3) expectedOpeners++;
        if (state.oppHandCount <= 1) expectedOpeners = Math.max(0, expectedOpeners - 1);

        int lrigAtk = 1; // Opponent's Center LRIG will attack on T+1
        return Math.min(4, Math.max(threat, Math.min(3, expectedOpeners)) + lrigAtk);
    }

    private static int estimateSurvivalBlocks(AiBoardSnapshot state, int enerAvailable,
                                              boolean assumeDefArtsExist, int defArtsRem, int minDefCost) {
        int blocks = 0;
        // Guard (Servant in hand) stops 1 LRIG attack
        if (state.ownServantsInHand > 0) blocks += 1;

        if (assumeDefArtsExist && enerAvailable >= minDefCost) {
            // 1 affordable Defense ARTS typically prevents 1-2 Life Cloth damage
            blocks += (enerAvailable >= minDefCost + 1) ? 2 : 1;
            if (defArtsRem >= 2 && enerAvailable >= (minDefCost * 2)) {
                blocks += 1;
            }
        }
        return blocks;
    }

    private AiTurnLookahead() {}
}
