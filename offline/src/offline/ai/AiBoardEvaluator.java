package offline.ai;

import offline.ai.AiDecisionProvider.AiCardOption;
import offline.ai.AiDecisionProvider.AiZoneOption;
import offline.ai.AiStateSerializer.AiBoardSnapshot;
import offline.ai.AiStateSerializer.LaneSnapshot;
import open.batoru.core.gameplay.GameConst.SIGNIZonePosition;
import open.batoru.core.gameplay.pickers.TargetFilter.TargetHint;
import open.batoru.data.CardConst.CardColor;

/**
 * Pure Tactical Heuristic scoring functions for WIXOSS gameplay.
 * Easily unit-testable without a live JavaFX stage.
 */
public final class AiBoardEvaluator {

    /**
     * Higher score = MORE desirable to RETURN during Mulligan (i.e. Mulligan away).
     * Negative score = KEEP in opening hand.
     */
    public static double scoreMulliganReturn(AiBoardSnapshot state, AiCardOption c) {
        if (c == null) return 0.0;
        // Keep Servant (Guard) in opening hand
        if (c.isServant) return -25.0;
        if ("SIGNI".equals(c.cardType)) {
            if (c.level == 1) return -40.0; // Essential Turn 1 play
            if (c.level == 2) return 5.0;   // Playable Turn 2, slight return preference if looking for Lv1
            return 35.0;                    // Level 3+ dead early -> mulligan away
        }
        if ("SPELL".equals(c.cardType)) {
            return 20.0; // Spells are usually less urgent Turn 1 than Lv1 SIGNI
        }
        return 10.0;
    }

    /**
     * Higher score = MORE desirable to put into Ener Zone during Ener Phase.
     */
    public static double scoreEnerCharge(AiBoardSnapshot state, AiCardOption c) {
        if (c == null) return -100.0;
        double score = 0.0;

        // Avoid charging Servant (Guard) unless desperate
        if (c.isServant) score -= 45.0;

        // Prefer charging cards that match our Center LRIG color if we are short on that color
        CardColor lrigColor = parseColor(state.ownLrigColor);
        CardColor cardColor = parseColor(c.primaryColor);
        int haveLrigColor = state.ownEnerByColor.getOrDefault(lrigColor, 0);
        if (lrigColor != CardColor.COLORLESS && cardColor == lrigColor && haveLrigColor < 2) {
            score += 30.0;
        }

        // Unplayable high-level SIGNI (above current LRIG level + 1) are great Ener fodder
        if ("SIGNI".equals(c.cardType)) {
            if (c.level > state.ownLrigLevel + 1) {
                score += 28.0;
            } else if (c.level == state.ownLrigLevel + 1) {
                score += 8.0;
            } else if (c.level <= Math.max(1, state.ownLrigLevel)) {
                // Playable right now -> prefer keeping strong ones in hand
                score -= 12.0 + (c.power / 1000.0);
            }
        } else if ("SPELL".equals(c.cardType)) {
            score += 10.0;
        }

        return score;
    }

    /**
     * Higher score = MORE desirable to DISCARD from hand.
     */
    public static double scoreDiscard(AiBoardSnapshot state, AiCardOption c) {
        if (c == null) return 0.0;
        double score = 0.0;
        if (c.isServant) score -= 50.0;
        if ("SIGNI".equals(c.cardType)) {
            if (c.level > state.ownLrigLevel + 1) score += 25.0;
            else score -= (c.level * 5.0 + c.power / 1000.0);
        } else {
            score += 5.0;
        }
        return score;
    }

    /**
     * Evaluates playing a SIGNI from hand into a specific lane.
     * Positive score = beneficial play.
     */
    public static double scoreSigniPlay(AiBoardSnapshot state, AiCardOption signi, SIGNIZonePosition lane, AiDifficulty diff) {
        if (signi == null || lane == null) return -100.0;
        LaneSnapshot ownLane = state.getOwnLane(lane);
        LaneSnapshot oppLane = state.getOppLane(lane);

        double score = 20.0 + (signi.level * 12.0) + (signi.power / 500.0);

        // Filling an empty lane is a huge priority (protects Life Cloth + enables an attack!)
        if (ownLane == null || !ownLane.occupied) {
            score += 55.0;
        } else {
            // Replacing an existing SIGNI: only do it if significantly stronger
            double powerGain = signi.power - ownLane.power;
            if (powerGain <= 1000 && signi.level <= ownLane.level) {
                return -25.0; // Don't waste hand cards replacing an equally strong SIGNI
            }
            score += (powerGain / 400.0) - 20.0;
        }

        // Lane matchup against opposing SIGNI
        if (oppLane == null || !oppLane.occupied) {
            // Open lane = direct Life Cloth damage!
            score += (diff.useLethalAwareness && isLethalWindow(state)) ? 35.0 : 18.0;
        } else {
            if (signi.power >= oppLane.power) {
                // Can banish opposing SIGNI in battle!
                score += 22.0 + (oppLane.power / 1000.0);
            } else {
                // Would lose battle -> still okay if defending an open lane, but less ideal
                score -= 5.0;
            }
        }

        // Keep Servant in hand for Guard unless we have no other plays and an open lane
        if (signi.isServant) {
            score -= (state.ownLifeCloth <= 4) ? 45.0 : 25.0;
        }

        return score;
    }

    /**
     * Evaluates targeting a card given a TargetHint (used by ActionManualTargetCard / Search / Exceed).
     */
    public static double scoreTargetCard(AiBoardSnapshot state, AiCardOption c, TargetHint hint) {
        if (c == null) return -100.0;

        boolean offensiveHint = (hint == TargetHint.BANISH || hint == TargetHint.DOWN || hint == TargetHint.FREEZE
                || hint == TargetHint.TRASH || hint == TargetHint.HAND || hint == TargetHint.TOP
                || hint == TargetHint.BOTTOM || hint == TargetHint.SHUFFLE || hint == TargetHint.EXCLUDE
                || hint == TargetHint.ENER || hint == TargetHint.MINUS || hint == TargetHint.MUTE
                || hint == TargetHint.DELETE || hint == TargetHint.DISCARD);
        boolean buffHint = (hint == TargetHint.PLUS || hint == TargetHint.UP || hint == TargetHint.ATTACH
                || hint == TargetHint.ABILITY || hint == TargetHint.FIELD || hint == TargetHint.HEAL);

        // If targeting opponent's card (typically removal / disruption)
        if (!c.isOwnCard) {
            double threat = 30.0 + (c.level * 12.0) + (c.power / 400.0);
            if (!c.isDowned) threat += 10.0; // Upright opponent SIGNI is a live attacker/blocker
            if (buffHint) return -threat;    // Never buff opponent's card if optional!
            return threat;
        }

        // Targeting own card
        if (offensiveHint) {
            // Forced to sacrifice/trash/down own card -> pick the WEAKEST / least useful one
            double keepValue = (c.level * 12.0) + (c.power / 400.0) + (c.isServant ? 25.0 : 0.0);
            return -keepValue;
        }

        // Buffing / searching / putting own card on field / adding to hand -> pick STRONGEST playable
        double val = 20.0 + (c.level * 10.0) + (c.power / 500.0);
        if (hint == TargetHint.FIELD && c.level <= state.ownLrigLevel) val += 20.0;
        if (c.isServant && (hint == TargetHint.HAND || hint == null)) val += 15.0;
        return val;
    }

    /**
     * Evaluates selecting a FieldZone (e.g., ActionManualTargetZone).
     */
    public static double scoreZoneOption(AiBoardSnapshot state, AiZoneOption z) {
        if (z == null) return -100.0;
        double score = 10.0;
        if (z.isOwnZone) {
            if (!z.isOccupied) score += 40.0;
            else score -= (z.currentSigniPower / 500.0);
            if (!z.oppLaneOccupied) score += 15.0;
            else score += 5.0;
        } else {
            if (z.isOccupied) score += 30.0 + (z.currentSigniPower / 500.0);
        }
        return score;
    }

    /**
     * Whether AI should Guard against an opponent's LRIG attack.
     */
    public static boolean shouldGuard(AiBoardSnapshot state, AiDifficulty diff) {
        if (state == null) return true;
        if (state.ownLifeCloth <= 1) return true; // Lethal protection!
        if (diff == AiDifficulty.EASY) {
            return state.ownLifeCloth <= 3;
        }
        // Normal / Hard: Guard whenever Life Cloth <= 5 (in WIXOSS, preserving Life Cloth is almost always right)
        return state.ownLifeCloth <= 5;
    }

    /**
     * Whether AI should use a defensive Attack-timing Assist LRIG or ARTS during opponent's Attack Phase.
     */
    public static boolean shouldUseDefensiveCutIn(AiBoardSnapshot state, AiDifficulty diff) {
        if (!diff.useDefensiveCutIn) return false;
        if (state == null) return false;
        int attackers = state.countOppUprightSigni();
        if (state.ownLifeCloth <= 2) return true;
        if (attackers >= 2 && state.ownLifeCloth <= 4) return true;
        return diff == AiDifficulty.HARD && attackers >= 3 && state.ownLifeCloth <= 5;
    }

    /**
     * Ener reserve AI tries to keep during Main Phase for next Grow / defensive ARTS.
     */
    public static int calculateEnerReserve(AiBoardSnapshot state, AiDifficulty diff) {
        if (state == null) return 0;
        if (diff.useLethalAwareness && isLethalWindow(state)) {
            return 0; // All-in for lethal!
        }
        int reserve = diff.defensiveEnerReserve;
        if (state.ownLifeCloth <= 2 && diff != AiDifficulty.EASY) {
            reserve = Math.max(reserve, 2);
        }
        return reserve;
    }

    /**
     * Detects when opponent is close to losing (Life Cloth <= 2 and AI has attackers).
     */
    public static boolean isLethalWindow(AiBoardSnapshot state) {
        if (state == null) return false;
        return state.oppLifeCloth <= 2 && (state.countOwnSigni() >= 2 || state.ownLrigLevel >= 2);
    }

    public static CardColor parseColor(String name) {
        if (name == null || name.isEmpty()) return CardColor.COLORLESS;
        try {
            return CardColor.valueOf(name.trim().toUpperCase());
        } catch (Exception e) {
            return CardColor.COLORLESS;
        }
    }

    private AiBoardEvaluator() {}
}
