package offline.ai;

import offline.ai.AiDecisionProvider.AiCardOption;
import offline.ai.AiDecisionProvider.AiZoneOption;
import offline.ai.AiStateSerializer.AiBoardSnapshot;
import offline.ai.AiStateSerializer.LaneSnapshot;
import open.batoru.core.gameplay.GameConst.SIGNIZonePosition;
import open.batoru.core.gameplay.pickers.TargetFilter.TargetHint;
import open.batoru.data.CardConst.CardColor;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure Tactical Heuristic scoring functions for WIXOSS gameplay.
 * Easily unit-testable without a live JavaFX stage.
 */
public final class AiBoardEvaluator {

    private static final Pattern POWER_OR_LESS = Pattern.compile("power\\s+(\\d+)\\s+or\\s+less");
    private static final Pattern POWER_OR_MORE = Pattern.compile("power\\s+(\\d+)\\s+or\\s+more");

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
     * Always Guards whenever a Guard card is available.
     */
    public static boolean shouldGuard(AiBoardSnapshot state, AiDifficulty diff) {
        return true;
    }

    /**
     * Estimates Life Cloth damage a single opposing SIGNI lane can deal on attack:
     * counts open lanes, Assassin, Lancer / S-Lancer (when able to banish our blocker),
     * and on-attack removal/crush abilities. Blocked vanilla SIGNI deal 0 Life Cloth damage.
     */
    public static int estimateLaneIncomingDamage(AiBoardSnapshot state, LaneSnapshot oppLane) {
        if (state == null || oppLane == null || !oppLane.occupied || oppLane.downed || oppLane.cantAttack) {
            return 0;
        }
        SIGNIZonePosition ownPos = SIGNIZonePosition.getOppositeSIGNIPosition(oppLane.pos);
        LaneSnapshot blocker = state.getOwnLane(ownPos);
        boolean blocked = (blocker != null && blocker.occupied);

        if (!blocked) {
            return Math.max(1, oppLane.crushDamage);
        }
        if (oppLane.hasAssassin) {
            return Math.max(1, oppLane.crushDamage);
        }
        if ((oppLane.hasSLancer || oppLane.hasLancer) && oppLane.power >= blocker.power) {
            return 1;
        }
        if (oppLane.hasOnAttackRemoval) {
            return Math.max(1, oppLane.crushDamage);
        }
        return 0;
    }

    /**
     * Counts how many upright opposing SIGNI can actually deal Life Cloth damage this attack phase.
     */
    public static int countDamagingOppSigni(AiBoardSnapshot state) {
        if (state == null) return 0;
        int count = 0;
        for (LaneSnapshot opp : state.oppLanes) {
            if (estimateLaneIncomingDamage(state, opp) > 0) {
                count++;
            }
        }
        return count;
    }

    /**
     * Estimates total incoming Life Cloth damage from opponent's upright SIGNI this attack phase.
     */
    public static int estimateIncomingSigniDamage(AiBoardSnapshot state) {
        if (state == null) return 0;
        int total = 0;
        for (LaneSnapshot opp : state.oppLanes) {
            total += estimateLaneIncomingDamage(state, opp);
        }
        return total;
    }

    /**
     * Whether AI should use a defensive Attack-timing Assist LRIG or ARTS during opponent's Attack Phase.
     * Evaluates actual Life Cloth damage threats (open lane, Lancer, S-Lancer, Assassin, on-attack removal)
     * instead of blindly counting upright opposing SIGNI.
     */
    public static boolean shouldUseDefensiveCutIn(AiBoardSnapshot state, AiDifficulty diff) {
        if (!diff.useDefensiveCutIn) return false;
        if (state == null) return false;
        int incomingDamage = estimateIncomingSigniDamage(state);
        if (incomingDamage <= 0) return false;
        if (incomingDamage >= state.ownLifeCloth) return true;
        if (state.ownLifeCloth <= 2) return true;
        if (incomingDamage >= 2 && state.ownLifeCloth <= 4) return true;
        return diff == AiDifficulty.HARD && (incomingDamage >= 3 || (incomingDamage >= 2 && state.ownLifeCloth <= 5));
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

    /**
     * Returns true if the ability's raw Open!batoru markup starts with a Recollect gate (&E),
     * meaning the ENTIRE ability produces zero effect unless Recollect is fulfilled
     * (e.g. WX26-P2-007 Gigantic Salvo: "&E4 or more@0 Target your center LRIG...").
     */
    public static boolean isRecollectOnlyDescription(String rawDesc) {
        if (rawDesc == null) return false;
        String s = rawDesc.trim();
        // Strip leading ability type/limit markers such as @A, @E, @U, @C, @B, $T1, $T2, @0, colons, spaces
        boolean changed = true;
        while (changed && !s.isEmpty()) {
            changed = false;
            if (s.startsWith("@A") || s.startsWith("@E") || s.startsWith("@U")
                    || s.startsWith("@C") || s.startsWith("@B") || s.startsWith("@0")
                    || s.startsWith("@>")) {
                s = s.substring(2).trim();
                changed = true;
            } else if (s.startsWith("$T") && s.length() >= 3) {
                s = s.substring(3).trim();
                changed = true;
            } else if (s.startsWith("@[")) {
                int end = s.indexOf("]@");
                if (end > 0) {
                    s = s.substring(end + 2).trim();
                    changed = true;
                }
            } else if (s.startsWith(":") || s.startsWith("：")) {
                s = s.substring(1).trim();
                changed = true;
            }
        }
        return s.startsWith("&E");
    }

    /**
     * Evaluates whether activating an ARTS / Spell / Action ability will actually yield
     * meaningful value on the current board (prevents burning cards/Ener for zero effect).
     */
    public static boolean isAbilityUsefulForBoard(
            AiBoardSnapshot state,
            String rawDesc,
            boolean hasRecollect,
            boolean recollectFulfilled,
            boolean isDefenseStep,
            boolean isAttackPreStep,
            int ownTrashCount) {
        // 1. Hard block: Recollect-only abilities (like WX26-P2-007 Gigantic Salvo) do NOTHING when Recollect is not met!
        if (hasRecollect && !recollectFulfilled && isRecollectOnlyDescription(rawDesc)) {
            return false;
        }
        if (state == null || rawDesc == null || rawDesc.trim().isEmpty()) {
            return true;
        }

        // Evaluate only the currently active portion of the description (strip unfulfilled trailing &E Recollect bonus)
        String activeRaw = rawDesc;
        if (hasRecollect && !recollectFulfilled) {
            int recIdx = activeRaw.indexOf("&E");
            if (recIdx == 0) return false;
            if (recIdx > 0) {
                activeRaw = activeRaw.substring(0, recIdx);
            }
        }
        String text = activeRaw.toLowerCase();

        boolean grantsResource = text.contains("draw")
                || text.contains("ener charge")
                || text.contains("look at")
                || text.contains("search your deck")
                || text.contains("from your deck")
                || text.contains("onto the field")
                || text.contains("to your hand")
                || text.contains("limit upper")
                || text.contains("grow")
                || text.contains("life cloth")
                || text.contains("coin");

        boolean targetsOppLrig = text.contains("opponent's lrig")
                || text.contains("opposing lrig")
                || text.contains("lrig or signi");
        boolean targetsOppSigni = text.contains("opponent's signi")
                || text.contains("opposing signi");
        boolean targetsOppZone = text.contains("opponent's signi zone");
        boolean targetsOwnSigni = text.contains("of your signi")
                || text.contains("your signi");

        boolean isPureDamageBlock = (text.contains("you would be damaged") || text.contains("disable that attack"))
                && !grantsResource
                && !text.contains("banish")
                && !text.contains("down")
                && !text.contains("freeze")
                && !text.contains("lancer")
                && !text.contains("assassin")
                && !text.contains("double crush")
                && !text.contains("power +");

        // 2. Never waste a pure defensive damage-block / disable-attack ARTS during AI's OWN Attack Pre-Step
        if (isAttackPreStep && isPureDamageBlock) {
            return false;
        }

        // 3. During Defense Step, don't waste a SIGNI-only damage-block ARTS if opponent's SIGNI deal 0 damage
        if (isDefenseStep && !grantsResource && !targetsOppLrig && !targetsOppZone) {
            if (text.contains("damaged by a signi") && estimateIncomingSigniDamage(state) == 0) {
                return false;
            }
        }

        // 4. Pure opponent-SIGNI targeting (banish/down/ener/minus/disable) with 0 valid opponent SIGNI
        if (targetsOppSigni && !targetsOppZone && !targetsOppLrig && !grantsResource && !text.contains("you would be damaged")) {
            if (state.countOppSigni() == 0) {
                return false;
            }
            // Check explicit power bounds ("power 8000 or less", "power 10000 or more")
            Matcher mLess = POWER_OR_LESS.matcher(text);
            if (mLess.find()) {
                double maxPwr = Double.parseDouble(mLess.group(1));
                boolean anyMatch = false;
                for (LaneSnapshot l : state.oppLanes) {
                    if (l.occupied && l.power <= maxPwr) {
                        anyMatch = true;
                        break;
                    }
                }
                if (!anyMatch) return false;
            }
            Matcher mMore = POWER_OR_MORE.matcher(text);
            if (mMore.find()) {
                double minPwr = Double.parseDouble(mMore.group(1));
                boolean anyMatch = false;
                for (LaneSnapshot l : state.oppLanes) {
                    if (l.occupied && l.power >= minPwr) {
                        anyMatch = true;
                        break;
                    }
                }
                if (!anyMatch) return false;
            }
        }

        // 5. Own-SIGNI-only buff/keyword grant with 0 own SIGNI (or combat-only keyword on Turn 1 going first)
        if (targetsOwnSigni && !targetsOppSigni && !targetsOppLrig && !targetsOppZone && !grantsResource) {
            if (state.countOwnSigni() == 0) {
                return false;
            }
            boolean combatOnlyKeyword = (text.contains("lancer") || text.contains("assassin") || text.contains("double crush"))
                    && !text.contains("banish") && !text.contains("down");
            if (combatOnlyKeyword && state.turnCount <= 1 && state.ownTurn) {
                return false;
            }
        }

        // 6. Trash-only recovery when Trash is empty
        if (text.contains("from your trash") && !grantsResource && !targetsOppSigni && !targetsOppLrig && ownTrashCount == 0) {
            return false;
        }

        // 7. Deck-only action when own Main Deck is empty
        if ((text.contains("from your deck") || text.contains("of your deck"))
                && !targetsOppSigni && !targetsOppLrig && !text.contains("from your trash")
                && state.ownDeckCount == 0) {
            return false;
        }

        return true;
    }

    /**
     * Scores a modal choice description (used by OverlayWindowChoiceMode, e.g. WX26-P1-008 Veggie Barrier).
     */
    public static double scoreModeChoice(AiBoardSnapshot state, String modeText) {
        if (modeText == null || modeText.trim().isEmpty()) return 10.0;
        String t = modeText.toLowerCase();
        double score = 15.0;

        boolean defending = state != null && (!state.ownTurn || state.phase == open.batoru.core.gameplay.GameConst.GamePhase.ATTACK_DEF);
        boolean hasOppSigni = state == null || state.countOppSigni() > 0;
        boolean hasOppUpright = state == null || state.countOppUprightSigni() > 0;

        if (defending) {
            if (t.contains("disable") || t.contains("can't attack") || t.contains("cannot attack")
                    || t.contains("would be damaged") || t.contains("instead you aren't damaged")) {
                score += 65.0;
            }
            if (t.contains("banish") || t.contains("down") || t.contains("freeze")
                    || t.contains("return") || t.contains("power -") || t.contains("-")) {
                score += hasOppUpright ? 50.0 : (hasOppSigni ? 20.0 : -35.0);
            }
        } else {
            if (t.contains("banish") || t.contains("down") || t.contains("return")) {
                score += hasOppSigni ? 40.0 : -30.0;
            }
        }

        if (t.contains("onto the field")) score += 38.0;
        if (t.contains("draw") || t.contains("to your hand") || t.contains("add ")) score += 32.0;
        if (t.contains("ener charge") || t.contains("ener zone")) score += 22.0;
        if (t.contains("shuffle") && t.contains("trash")) {
            score += (state != null && state.ownDeckCount <= 10) ? 45.0 : 12.0;
        }

        // Penalize opponent-SIGNI-only mode if opponent has 0 SIGNI
        if ((t.contains("opponent's signi") || t.contains("opposing signi"))
                && !t.contains("lrig") && !hasOppSigni) {
            score -= 55.0;
        }
        return score;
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
