package offline.ai;

import offline.ai.AiAbilityClassifier.AbilityProfile;
import offline.ai.AiDecisionProvider.AiCardOption;
import offline.ai.AiStateSerializer.AiBoardSnapshot;
import offline.ai.AiStateSerializer.LaneSnapshot;
import open.batoru.core.gameplay.GameConst.SIGNIZonePosition;
import open.batoru.data.CardConst.CardColor;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Main Phase 3-lane Limit Knapsack optimizer, action-sequencing scorer,
 * Defense/Attack-Pre ARTS value calculator, and Combat Attack-Order scorer.
 * Pure static algorithms — 100% unit-testable without JavaFX.
 */
public final class AiMainPhasePlanner {

    /**
     * Represents a recommended (hand-card-index -> lane) move from the exact 3-lane Limit optimizer.
     */
    public static final class LanePlan {
        /** Maps handCardIndex -> best lane in the globally optimal 3-lane board. */
        public final Map<Integer, SIGNIZonePosition> plannedPlays = new HashMap<>();
        /** Total score delta over keeping the current board unchanged. */
        public final double gainOverCurrent;

        public LanePlan(double gainOverCurrent) {
            this.gainOverCurrent = gainOverCurrent;
        }
    }

    /**
     * Finds the globally optimal 3-lane SIGNI board assignment (LEFT, CENTER, RIGHT)
     * within state.ownLrigLimit using exact bounded search (max 3 lanes x ~8 playable hand cards -> < 0.5ms).
     */
    public static LanePlan computeOptimalLanePlan(AiBoardSnapshot state, List<AiCardOption> playableSigni, AiDifficulty diff) {
        LanePlan empty = new LanePlan(0.0);
        if (state == null || playableSigni == null || playableSigni.isEmpty()) return empty;

        SIGNIZonePosition[] lanes = SIGNIZonePosition.values(); // LEFT, CENTER, RIGHT
        LaneSnapshot[] cur = new LaneSnapshot[3];
        for (int i = 0; i < 3; i++) {
            cur[i] = state.getOwnLane(lanes[i]);
        }
        int limit = (int) Math.floor(state.ownLrigLimit);
        if (limit <= 0) limit = Math.max(2, state.ownLrigLevel * 2);

        // Cap candidate hand SIGNI to top 8 by intrinsic value so 9^3 = 729 states max (< 0.3ms)
        List<AiCardOption> pool = new ArrayList<>(playableSigni);
        if (pool.size() > 8) {
            pool.sort((a, b) -> Double.compare(intrinsicSigniValue(state, b), intrinsicSigniValue(state, a)));
            pool = pool.subList(0, 8);
        }

        double baseScore = evalBoardTuple(state, cur, lanes, -1, -1, -1, pool, diff);
        double bestScore = baseScore;
        int bestL = -1, bestC = -1, bestR = -1; // -1 means keep current lane card as-is

        int n = pool.size();
        for (int l = -1; l < n; l++) {
            if (l >= 0 && pool.get(l).isRise && (cur[0] == null || !cur[0].occupied)) continue;
            int lvL = laneLevel(cur[0], l >= 0 ? pool.get(l) : null);
            if (lvL > limit) continue;
            for (int c = -1; c < n; c++) {
                if (c >= 0 && c == l) continue;
                if (c >= 0 && pool.get(c).isRise && (cur[1] == null || !cur[1].occupied)) continue;
                int lvC = laneLevel(cur[1], c >= 0 ? pool.get(c) : null);
                if (lvL + lvC > limit) continue;
                for (int r = -1; r < n; r++) {
                    if (r >= 0 && (r == l || r == c)) continue;
                    if (r >= 0 && pool.get(r).isRise && (cur[2] == null || !cur[2].occupied)) continue;
                    int lvR = laneLevel(cur[2], r >= 0 ? pool.get(r) : null);
                    if (lvL + lvC + lvR > limit) continue;

                    double sc = evalBoardTuple(state, cur, lanes, l, c, r, pool, diff);
                    if (sc > bestScore) {
                        bestScore = sc;
                        bestL = l;
                        bestC = c;
                        bestR = r;
                    }
                }
            }
        }

        LanePlan plan = new LanePlan(bestScore - baseScore);
        if (bestL >= 0) plan.plannedPlays.put(pool.get(bestL).index, lanes[0]);
        if (bestC >= 0) plan.plannedPlays.put(pool.get(bestC).index, lanes[1]);
        if (bestR >= 0) plan.plannedPlays.put(pool.get(bestR).index, lanes[2]);
        return plan;
    }

    private static int laneLevel(LaneSnapshot existing, AiCardOption replacement) {
        if (replacement != null) return Math.max(0, replacement.level);
        if (existing != null && existing.occupied) return Math.max(0, existing.level);
        return 0;
    }

    private static double intrinsicSigniValue(AiBoardSnapshot state, AiCardOption c) {
        double v = c.level * 15.0 + c.power / 500.0;
        if (c.hasEnterAbility) v += 14.0;
        if (c.hasOnAttackAbility) v += 12.0;
        if (c.hasLancer || c.hasAssassin || c.hasDoubleCrush) v += 15.0;
        if (c.isServant) v -= 30.0;
        return v;
    }

    private static double evalBoardTuple(AiBoardSnapshot state, LaneSnapshot[] cur, SIGNIZonePosition[] lanes,
                                         int lIdx, int cIdx, int rIdx, List<AiCardOption> pool, AiDifficulty diff) {
        int[] picks = new int[]{lIdx, cIdx, rIdx};
        double total = 0.0;
        boolean turn1First = (state.turnCount <= 1 && state.ownTurn);
        boolean lethal = diff.useLethalAwareness && AiBoardEvaluator.isLethalWindow(state);

        for (int i = 0; i < 3; i++) {
            SIGNIZonePosition pos = lanes[i];
            LaneSnapshot existing = cur[i];
            LaneSnapshot opp = state.getOppLane(pos);
            AiCardOption rep = (picks[i] >= 0) ? pool.get(picks[i]) : null;

            boolean occ;
            int lv;
            double pwr;
            boolean downed;
            boolean lancer, assassin, doubleCrush, onAtk, enter, servant;

            if (rep != null) {
                occ = true;
                lv = rep.level;
                pwr = rep.power;
                downed = false;
                lancer = rep.hasLancer;
                assassin = rep.hasAssassin;
                doubleCrush = rep.hasDoubleCrush;
                onAtk = rep.hasOnAttackAbility;
                enter = rep.hasEnterAbility;
                servant = rep.isServant;

                // Replacing an existing occupied lane costs a card + loses existing body
                if (existing != null && existing.occupied) {
                    if (rep.isRise && existing.isRise && !existing.downed) {
                        total -= 120.0; // NEVER Rise a Rise SIGNI onto an already-Risen upright SIGNI!
                    } else {
                        double pwrGain = pwr - existing.power;
                        if (pwrGain <= 1000 && lv <= existing.level && !enter && !assassin && !lancer && !doubleCrush) {
                            total -= 45.0; // Discourage wasteful lateral replacement
                        } else {
                            total -= 18.0; // Replacement card cost
                        }
                    }
                }
                // Enter ability value when newly played
                if (enter) total += 16.0;
                // Keep Servant in hand for Guard unless lane would otherwise stay empty!
                if (servant) {
                    total -= (state.ownServantsInHand <= 1 ? 52.0 : 28.0);
                }
            } else if (existing != null && existing.occupied) {
                occ = true;
                lv = existing.level;
                pwr = existing.power;
                downed = existing.downed;
                lancer = existing.hasLancer || existing.hasSLancer;
                assassin = existing.hasAssassin;
                doubleCrush = existing.crushDamage >= 2;
                onAtk = existing.hasOnAttackRemoval;
                enter = false;
                servant = false;
            } else {
                occ = false;
                lv = 0;
                pwr = 0;
                downed = false;
                lancer = assassin = doubleCrush = onAtk = enter = servant = false;
            }

            if (!occ) {
                // Empty lane leaves Life Cloth exposed on opponent's turn
                total -= 55.0;
                continue;
            }

            // Base board presence value
            total += 40.0 + (lv * 14.0) + (pwr / 450.0);
            if (onAtk && !turn1First && !downed) total += 14.0;

            // Lane-specific matchup scoring
            if (turn1First) {
                // Turn 1 going first: no attack phase, prioritize high defensive power
                total += pwr / 600.0;
            } else if (!downed) {
                if (opp == null || !opp.occupied) {
                    // Open lane = direct Life Cloth damage!
                    total += lethal ? 42.0 : 26.0;
                    if (doubleCrush && state.oppLifeCloth >= 2) total += 28.0;
                } else {
                    if (assassin) {
                        // Assassin shines against high-power blockers we can't banish!
                        total += (pwr < opp.power) ? 38.0 : 24.0;
                        if (doubleCrush && state.oppLifeCloth >= 2) total += 20.0;
                    } else if (pwr >= opp.power) {
                        // Power breakpoint: can banish opposing SIGNI in battle!
                        total += 28.0 + (opp.power / 1000.0);
                        if (lancer) total += 34.0; // Lancer deals Life Cloth damage on banish!
                    } else {
                        // Blocked and loses battle
                        total -= 6.0;
                    }
                }
            }
        }
        return total;
    }

    /**
     * Backward-compatible 4-arg Main Phase ability scorer.
     */
    public static double scoreMainPhaseAbility(AiBoardSnapshot state, AbilityProfile p,
                                               boolean isLrigDeck, AiDifficulty diff) {
        return scoreMainPhaseAbility(state, p, isLrigDeck, null, diff);
    }

    /**
     * Scores a Main Phase Spell / Action Ability / LRIG Deck Ability dynamically using its AbilityProfile
     * (starts at 0.0 so zero-gain abilities NEVER beat PASS, blocks self-Lancer/Assassin on empty or
     * non-matching lanes, blocks deploying SIGNI when all 3 lanes are full, and values Acce / Ener-to-Hand accurately).
     */
    public static double scoreMainPhaseAbility(AiBoardSnapshot state, AbilityProfile p,
                                               boolean isLrigDeck, LaneSnapshot sourceLane, AiDifficulty diff) {
        if (state == null || p == null) return 0.0;
        if (p.hasRecollect && !p.recollectFulfilled && p.isRecollectOnly) return -100.0;

        boolean turn1First = (state.turnCount <= 1 && state.ownTurn);
        int emptyLanes = Math.max(0, 3 - state.countOwnSigni());
        AiTurnLookahead.TurnPlan plan = AiTurnLookahead.getOrComputePlan(state, diff);
        AiTurnLookahead.StrategicStance stance = (plan != null) ? plan.stance : null;
        boolean lethal = (diff.useLethalAwareness && AiBoardEvaluator.isLethalWindow(state))
                || stance == AiTurnLookahead.StrategicStance.ALL_IN_LETHAL;

        // Protect exact Ener needed for next Center LRIG Grow (and color needs) on NORMAL/HARD!
        int enerReserve = AiBoardEvaluator.calculateEnerReserve(state, diff);
        int enerAfter = state.ownEnerTotal - p.enerCost;
        if (!lethal && p.enerCost > 0) {
            if (diff.useGrowEnerReserve && state.ownLrigLevel < 3 && state.nextGrowEnerCost > 0) {
                if (enerAfter < state.nextGrowEnerCost && !p.rampsEner) {
                    if (!p.isAssistGrow) return -30.0;
                }
                if (wouldBreakGrowColors(state, p) && !p.rampsEner && !p.isAssistGrow) {
                    return -25.0;
                }
            }
            if (enerAfter < enerReserve && !p.isAssistGrow && !p.rampsEner) {
                return -10.0;
            }
        }

        // Permanent game-long Emblem ARTS (e.g. Blizzard Wing, Star Dust, Riding Through the Flames,
        // One Form Divided into Many, Scissor Hands): ALWAYS play FIRST as early as possible (Turn 1+)!
        if (p.isGameLongEmblem) {
            return 165.0 - (p.enerCost * 4.0);
        }

        // Strict guard for opponent SIGNI-zone attack lock abilities (e.g. WX26-P2-007 Gigantic Salvo $T2):
        // Never waste Exceed when all 3 opponent SIGNI zones are already locked this turn!
        String actDescLow = p.activeDescription != null ? p.activeDescription.toLowerCase() : "";
        if (p.blocksDamageOrAttack
                && (actDescLow.contains("signi zone") || actDescLow.contains("シグニゾーン") || actDescLow.contains("精灵区"))
                && AiStateSerializer.countLockedOppSigniZonesThisTurn(state.turnCount) >= 3) {
            return -100.0;
        }

        // Strict guard for self-targeted combat keyword grants ("this SIGNI gains Lancer/Assassin/Double Crush"):
        // Never pay Coins/Ener when the source SIGNI already has it, is downed, or faces an empty/unmatchable lane!
        if (sourceLane != null && p.targetsThisSigniOnly && p.isNonStackableKeywordGrant()) {
            if (turn1First || sourceLane.downed || sourceLane.cantAttack) return -100.0;
            LaneSnapshot opp = state.getOppLane(sourceLane.pos);
            boolean oppOcc = (opp != null && opp.occupied);
            if (p.grantsLancer) {
                if (sourceLane.hasLancer || sourceLane.hasSLancer) return -100.0; // Already has Lancer!
                if (!oppOcc) return -100.0; // Facing empty lane -> Lancer does NOTHING!
                if (sourceLane.power < opp.power) return -100.0; // Can't banish opponent in battle!
                if (p.lancerPowerCap > 0 && opp.power > p.lancerPowerCap) return -100.0; // Exceeds Lancer power cap!
            } else if (p.grantsAssassin) {
                if (sourceLane.hasAssassin || !oppOcc) return -100.0;
            } else if (p.grantsDoubleCrush) {
                if (sourceLane.crushDamage >= 2 || state.oppLifeCloth < 2) return -100.0;
            }
        }

        // Never activate a deploy-only ability (e.g. Mont Blanc @A #D: Put 1 SIGNI from under onto field)
        // when all 3 lanes are ALREADY full!
        if (p.deploysSigni && emptyLanes == 0 && !p.isResourceOrInfo() && !p.removesOppSigni && !p.attachesAcce) {
            return -50.0;
        }

        // Never activate a Trash-targeting ability/ARTS (e.g. WX24-P4-032 Invitation to Beauty's Exhibition:
        // "Target up to 2 cards from your trash, put into ener...") when own Trash is empty (also prevents
        // upstream Open!batoru NPE when 0 targets are returned!), and hold 2-card Trash ARTS until >= 2 cards!
        boolean isModalChoice = actDescLow.contains("choose ") || actDescLow.contains("どちらか") || actDescLow.contains("以下选");
        if (p.recoversTrash && !p.millsSelf && !p.isGameLongEmblem && !isModalChoice) {
            if (state.ownTrashCount == 0) {
                return -100.0;
            }
            if (isLrigDeck && p.isArts && state.ownTrashCount < 2
                    && (actDescLow.contains("2 ") || actDescLow.contains("２枚") || actDescLow.contains("2张"))) {
                return -45.0;
            }
        }

        // Patience for finite one-shot Main-Phase LRIG Deck ARTS (e.g. WX25-P1-046 Exchange Enhance,
        // WX26-P1-042 Spiral Whip, WX24-D1-09 Draw Enhance):
        // Don't burn them on Turn 1 / Lv1 when hand ALREADY has playable Lv1 SIGNIs!
        // Save them for Lv2-Lv3 when Limit Upper / cheating out Lv2-Lv3 SIGNI + on-attack banish actually shine!
        if (isLrigDeck && p.isArts && !lethal) {
            int playableSigni = countPlayableHandSigni(state);
            boolean handBricked = (playableSigni == 0 && emptyLanes > 0) || state.ownHandCount <= 2;

            // Spiral Whip (deploys SIGNI from deck + grants on-attack banish):
            // Never waste on Turn 1 going first (no attack phase!) or at Lv1 when hand already has playable SIGNI!
            if (p.deploysSigni) {
                if (turn1First) return -55.0;
                if (state.ownLrigLevel <= 1 && !handBricked && playableSigni >= Math.min(2, emptyLanes)) {
                    return -45.0;
                }
            }

            // Removal + Search ARTS (e.g. WX26-P1-037 Blazing Sword Heirloom: Banish <=10000 + Look 5 add 2 Valor):
            // NEVER burn when opponent has 0 matching SIGNI to banish (or Turn 1 going first) unless hand is genuinely bricked!
            // (Excludes deploy ARTS like Spiral Whip that cheat a free SIGNI onto an open lane.)
            if (p.removesOppSigni && p.drawsOrSearches && !p.deploysSigni && countMatchingOppSigni(state, p) == 0) {
                if (turn1First || !handBricked) {
                    return -35.0;
                }
            }

            // Exchange Enhance / Draw Enhance (hand refresh + Limit Upper):
            // At Lv1 (Limit 2), Limit Upper isn't needed yet; hold until Lv2+ unless hand is bricked/low!
            if ((p.addsLimitUpper || p.drawsOrSearches) && !p.deploysSigni && !p.removesOppSigni) {
                if (state.ownLrigLevel <= 1 && !handBricked && playableSigni >= Math.min(2, emptyLanes) && state.ownHandCount >= 4) {
                    return -35.0;
                }
            }
        }

        // 0-net-card hand cycling / rummage (e.g. WX26-P1-075 Billy the Kid @A #C: Discard up to 3, draw equal):
        // Do NOT spend Coins/Ener/Down cycling while we STILL have playable SIGNI for empty lanes,
        // or when hand has < 2 dead/duplicate cycleable cards!
        if (p.isHandCycleLoot && !p.removesOppSigni && !p.deploysSigni && !p.rampsEner && !p.addsLimitUpper) {
            int cycleable = AiBoardEvaluator.countCycleableHandCards(state);
            int playableSigni = countPlayableHandSigni(state);
            boolean handBricked = (playableSigni == 0 && emptyLanes > 0);
            boolean hasPlayableForEmpty = (playableSigni > 0 && emptyLanes > 0);
            boolean paidCycle = (p.coinCost > 0 || p.enerCost > 0 || p.hasDownCost);
            if (!handBricked && (cycleable < 2 || (paidCycle && hasPlayableForEmpty))) {
                return -40.0; // Play available SIGNI first; don't burn a Coin for 0-net cycling!
            }
            double cycleScore = (handBricked ? 44.0 : 26.0) + Math.min(18.0, cycleable * 6.0);
            cycleScore -= p.enerCost * 9.0;
            cycleScore -= p.coinCost * 6.0;
            if (p.hasDownCost) cycleScore -= 16.0;
            return cycleScore;
        }

        // Start at 0.0 (PASS baseline): an ability MUST yield genuine net value exceeding its cost!
        double score = 0.0;

        // 1. Resource / Info / Ramp effects — HIGHEST priority BEFORE playing SIGNI from hand!
        AiDeckPlaybook pb = state.deckPlaybook;
        if (p.drawsOrSearches) {
            score += (diff.useThreeLanePlanner && emptyLanes > 0) ? 78.0 : 48.0;
        }
        if (p.millsSelf && state.ownDeckCount >= 8) {
            boolean trashDeck = pb != null && pb.hasMechanic(AiDeckPlaybook.DeckMechanic.TRASH_SYNERGY);
            score += trashDeck ? 46.0 : 20.0;
        }
        if (p.millsOpp && state.oppDeckCount <= 12) {
            score += (state.oppDeckCount <= 6) ? 45.0 : 22.0;
        }
        if (p.gainsCoin) {
            boolean coinDeck = pb != null && pb.hasMechanic(AiDeckPlaybook.DeckMechanic.COIN_GIMMICK);
            score += coinDeck ? 30.0 : 18.0;
        }
        if (p.oppDiscards && state.oppHandCount > 0) {
            boolean discDeck = pb != null && pb.hasMechanic(AiDeckPlaybook.DeckMechanic.HAND_DISRUPTION);
            score += (state.oppHandCount >= 2 ? 42.0 : 26.0) + (discDeck ? 14.0 : 0.0);
        }
        if (p.crushesLife && state.oppLifeCloth > 0) {
            score += lethal ? 95.0 : 68.0;
        }
        if (p.isMainPhaseShield) {
            // Main-phase protective setup (e.g. Tawil Primal: until end of opp next turn, prevent damage)
            score += (state.ownLifeCloth <= 4) ? 58.0 : 34.0;
        }
        if (p.usesSpecialGimmick && score <= 0.0 && !p.blocksDamageOrAttack) {
            // Deck-specific LRIG/SIGNI engine abilities (e.g. Princess Ripple #F Song Fragment, Virus, Charm, Copy)
            score += 36.0;
        }
        if (p.movesEnerToHand && !p.drawsOrSearches) {
            // Ener-to-Hand is a resource SWAP (-1 Ener, +1 Hand), not net +1 resource!
            // Only worthwhile when hand is low AND Ener is abundant (e.g. Sesame Oil #C #C)
            if (state.ownHandCount <= 3 && state.ownEnerTotal >= Math.max(4, state.nextGrowEnerCost + 2)) {
                score += 24.0;
            } else {
                score -= 20.0;
            }
        }
        if (p.rampsEner) {
            score += (state.ownEnerTotal < state.nextGrowEnerCost + 2) ? 66.0 : 34.0;
        }
        if (p.addsLimitUpper) {
            score += 72.0; // Limit Upper unlocks stronger 3-lane boards immediately!
        }
        if (p.recoversTrash && state.ownTrashCount > 0) {
            score += (state.ownHandCount <= 4) ? 50.0 : 30.0;
        }
        if (p.attachesAcce && state.countOwnSigni() > 0) {
            score += 28.0; // Free/cheap Acce craft unlocks Mel synergies (Happy Wedding / Omurice / Peach Tart)
        }

        // 2. Free SIGNI deployment from Deck/Trash — ONLY when we have an empty lane!
        if (p.deploysSigni && emptyLanes > 0) {
            score += 66.0;
        }

        // 3. Opponent SIGNI removal — higher value when opponent has dangerous blockers
        if (p.removesOppSigni) {
            if (state.countOppSigni() > 0) {
                int matchCount = countMatchingOppSigni(state, p);
                if (matchCount == 0 && !p.isResourceOrInfo() && !p.oppDiscards && !p.millsSelf && !p.crushesLife) return -40.0;
                score += 44.0 + Math.min(24.0, matchCount * 10.0);
                if (p.freezesOpp && pb != null && pb.hasMechanic(AiDeckPlaybook.DeckMechanic.FREEZE_CONTROL)) {
                    score += 12.0;
                }
                if (lethal) score += 25.0;
            } else if (!p.isResourceOrInfo() && !p.oppDiscards && !p.millsSelf && !p.crushesLife) {
                return -40.0;
            }
        }

        // 4. Offensive buffs / keywords (Double Crush, Lancer, Assassin, +Power, Can't Guard)
        if (p.buffsOwnSigni || p.disruptsOppLrig) {
            if (turn1First && !p.isResourceOrInfo() && !p.removesOppSigni && !p.deploysSigni) {
                return -50.0; // Turn 1 going first has no attack phase!
            }
            if (p.grantsLancer && !p.isResourceOrInfo() && !p.removesOppSigni) {
                if (state.countOppSigni() == 0) return -60.0;
                if (p.lancerPowerCap > 0 && !anyOppSigniAtOrBelow(state, p.lancerPowerCap)) {
                    return -60.0; // No opponent SIGNI matches Lancer power cap!
                }
            }
            if (state.countOwnSigni() > 0 || p.disruptsOppLrig) {
                score += lethal ? 52.0 : 28.0;
                if (diff.useThreeLanePlanner && emptyLanes > 0 && !p.isResourceOrInfo()) {
                    score -= 18.0;
                }
            }
        }

        // 5. Opponent Ener Burn
        if (p.burnsOppEner && state.oppEnerTotal >= 2) {
            score += (state.oppLrigLevel >= 3 ? 30.0 : 14.0);
        }

        // 6. Life Cloth heal
        if (p.healsOrAddsLife) {
            score += (state.ownLifeCloth <= 3) ? 58.0 : 28.0;
        }

        // 7. Assist LRIG Grow in Main Phase
        if (p.isAssistGrow) {
            score += 38.0;
        }

        // 8. Recollect building: modest bonus for cheap ARTS when building toward Recollect 4
        if (isLrigDeck && p.isArts && state.ownRecollectCount < 4 && p.enerCost <= 1 && score > 0.0) {
            score += 12.0;
        }

        // 9. Cost efficiency penalty (prefer 0-cost / cheap value over burning Ener/Coins on minor gains)
        score -= p.enerCost * (diff == AiDifficulty.HARD ? 9.0 : 6.0);
        if (p.hasDownCost) score -= (turn1First ? 6.0 : 18.0); // Downing an attacker has real combat cost
        if (p.discardCost > 0) score -= p.discardCost * (state.ownHandCount <= 2 ? 24.0 : 10.0);
        if (p.hasTrashCost) score -= 10.0;
        if (p.coinCost > 0) score -= p.coinCost * 5.0;

        // 10. 2-Turn Lookahead Stance alignment (keeps all Main Phase clicks aligned with our Turn Plan!)
        if (stance != null && score > -50.0) {
            if (stance == AiTurnLookahead.StrategicStance.ALL_IN_LETHAL) {
                if (p.removesOppSigni || p.grantsLancer || p.grantsAssassin || p.grantsDoubleCrush || p.disruptsOppLrig) {
                    score += 32.0;
                }
            } else if (stance == AiTurnLookahead.StrategicStance.CONSERVE_DEFENSE) {
                if (p.enerCost > 0 && !p.rampsEner && !p.healsOrAddsLife && !p.isAssistGrow) {
                    score -= 22.0; // Conserve Ener for opponent's T+1 Defense Step!
                }
                if (p.rampsEner || p.healsOrAddsLife) {
                    score += 18.0;
                }
            } else if (stance == AiTurnLookahead.StrategicStance.GROW_RAMP) {
                if (p.drawsOrSearches || p.rampsEner) {
                    score += 18.0;
                }
            }
        }

        // If pure defensive block ARTS in Main Phase (NOT a Main-Phase shield like Tawil Primal) -> don't waste it!
        if (p.blocksDamageOrAttack && !p.isMainPhaseShield && !p.isResourceOrInfo()
                && !p.removesOppSigni && !p.deploysSigni && !p.healsOrAddsLife
                && !p.oppDiscards && !p.millsSelf && !p.crushesLife) {
            return -60.0;
        }

        return score;
    }

    private static int countPlayableHandSigni(AiBoardSnapshot state) {
        if (state == null || state.ownHandCards == null || state.ownHandCards.isEmpty()) return 0;
        int maxLv = Math.max(1, state.ownLrigLevel);
        int count = 0;
        for (AiCardOption c : state.ownHandCards) {
            if ("SIGNI".equals(c.cardType) && c.level > 0 && c.level <= maxLv) {
                if (c.isServant && state.ownServantsInHand <= 1) continue; // Keep sole Guard in hand
                count++;
            }
        }
        return count;
    }

    private static boolean anyOppSigniAtOrBelow(AiBoardSnapshot state, double maxPower) {
        if (state == null) return false;
        for (LaneSnapshot l : state.oppLanes) {
            if (l.occupied && l.power <= maxPower) return true;
        }
        return false;
    }

    /**
     * Backward-compatible 3-arg Attack-Pre ability scorer.
     */
    public static double scoreAttackPreAbility(AiBoardSnapshot state, AbilityProfile p, AiDifficulty diff) {
        return scoreAttackPreAbility(state, p, null, diff);
    }

    /**
     * Scores an Attack-timing LRIG Deck ARTS / Assist LRIG during AI's own ATTACK_PRE step.
     * Strictly holds Defense-role ARTS (blocksDamageOrAttack, opponent-turn clauses like Saint Veil,
     * Playbook DEFENSE_SAVE ARTS, and Attack-timing removal ARTS like Gothically Boundary) for the
     * opponent's ATTACK_DEF step unless closing out a genuine LETHAL window!
     */
    public static double scoreAttackPreAbility(AiBoardSnapshot state, AbilityProfile p, String cardName, AiDifficulty diff) {
        if (state == null || p == null || !diff.useLethalAwareness) return -50.0;
        if (p.hasRecollect && !p.recollectFulfilled && p.isRecollectOnly) return -100.0;
        if (p.hasOpponentTurnClause) return -80.0;
        if (p.blocksDamageOrAttack && !p.removesOppSigni && !p.buffsOwnSigni && !p.disruptsOppLrig) return -80.0;

        AiTurnLookahead.TurnPlan plan = AiTurnLookahead.getOrComputePlan(state, diff);
        AiTurnLookahead.StrategicStance stance = (plan != null) ? plan.stance : null;
        boolean lethal = AiBoardEvaluator.isLethalWindow(state)
                || stance == AiTurnLookahead.StrategicStance.ALL_IN_LETHAL;

        // Defense-role ARTS (e.g. Saint Veil, Gothically Boundary, Frozen Gear, White Hole, Veggie Barrier):
        // NEVER burn them on your own non-lethal Attack Pre-Step — save them for opponent's Attack Phase!
        boolean playbookDefenseSave = (state.deckPlaybook != null && cardName != null
                && state.deckPlaybook.getArtsTiming(cardName) == AiDeckPlaybook.ArtsTimingRole.DEFENSE_SAVE);
        boolean isDefensiveRemovalArts = p.isArts && p.removesOppSigni
                && !p.grantsLancer && !p.grantsAssassin && !p.grantsDoubleCrush
                && !p.disruptsOppLrig && !p.crushesLife;
        if ((playbookDefenseSave || p.blocksDamageOrAttack || isDefensiveRemovalArts) && !lethal) {
            return -60.0;
        }

        int reserve = AiBoardEvaluator.calculateEnerReserve(state, diff);
        if (!lethal && (state.ownEnerTotal - p.enerCost) < reserve) {
            return -20.0;
        }
        if (stance == AiTurnLookahead.StrategicStance.CONSERVE_DEFENSE && !lethal && p.enerCost > 0) {
            return -25.0; // Save Ener for opponent's T+1 Defense Step!
        }

        double score = -5.0;
        if (p.removesOppSigni && countMatchingOppSigni(state, p) > 0) {
            // Count how many matching opp SIGNI are currently blocking our upright attackers!
            int blockedAttackers = countBlockedOwnAttackers(state, p);
            if (blockedAttackers > 0) {
                score = 45.0 + blockedAttackers * 20.0 + (lethal ? 35.0 : 0.0);
            } else if (lethal) {
                score = 30.0;
            }
        }
        if (p.buffsOwnSigni && state.countOwnSigni() > 0) {
            score = Math.max(score, lethal ? 55.0 : (diff == AiDifficulty.HARD ? 22.0 : 10.0));
        }
        if (p.disruptsOppLrig && lethal) {
            score = Math.max(score, 70.0);
        }
        if (p.crushesLife && state.oppLifeCloth > 0) {
            score = Math.max(score, lethal ? 85.0 : 40.0);
        }
        score -= p.enerCost * 8.0;
        return score;
    }

    /**
     * Estimates global damage-block charges granted by a defensive ARTS
     * (e.g. Prayer for Divine Blessings = 2, single "would be damaged" block = 1).
     * Targeted attack-disable ARTS (Veggie Barrier, High-Speed Takeoff) return 0 here
     * because their specific disabled target card is tracked directly in neutralizedOppCardIds.
     */
    public static int estimateGrantedDamageBlocks(AbilityProfile p) {
        if (p == null) return 0;
        String t = p.activeDescription.toLowerCase();
        boolean isGlobalDamageBlock = t.contains("you would be damaged") || t.contains("aren't damaged")
                || t.contains("ダメージを受けない") || t.contains("不会受到伤害");
        if (!isGlobalDamageBlock) return 0;
        if (t.contains("next time after that") || t.contains("次とその次") || t.contains("再下一次")) {
            return 2;
        }
        return 1;
    }

    /**
     * Scores a Defensive ARTS / Assist LRIG during opponent's ATTACK_DEF step,
     * accounting for already-disabled attackers, active damage blocks, and ARTS-per-turn budget
     * so AI NEVER dumps 3 defensive ARTS in a single non-lethal Defense Step!
     */
    public static double scoreDefenseAbility(AiBoardSnapshot state, AbilityProfile p, AiDifficulty diff) {
        if (state == null || p == null || !diff.useDefensiveCutIn) return -50.0;
        if (p.hasRecollect && !p.recollectFulfilled && p.isRecollectOnly) return -100.0;

        int rawSigniDmg = AiBoardEvaluator.estimateIncomingSigniDamage(state);
        int effectiveSigniDmg = Math.max(0, rawSigniDmg - state.activeDamageBlocksThisTurn);
        int leftoverBlocks = Math.max(0, state.activeDamageBlocksThisTurn - rawSigniDmg);
        int lrigThreat = (!state.oppLrigDowned && state.ownServantsInHand == 0 && leftoverBlocks == 0) ? 1 : 0;
        int totalThreat = effectiveSigniDmg + lrigThreat;

        // 1. All damaging SIGNI are already neutralized/blocked -> STOP DEFENDING!
        if (effectiveSigniDmg == 0 && !(p.disruptsOppLrig && lrigThreat > 0 && totalThreat >= state.ownLifeCloth + 1)) {
            return -100.0;
        }

        boolean facingLethal = totalThreat >= state.ownLifeCloth + 1 || effectiveSigniDmg >= state.ownLifeCloth;
        if (!facingLethal && !AiBoardEvaluator.shouldUseDefensiveCutIn(state, diff)) {
            return -20.0;
        }

        // 2. Defense ARTS-per-turn budget: NEVER blow 2-3 ARTS in one non-lethal turn!
        if (!facingLethal) {
            if (state.defenseArtsUsedThisTurn >= 2) {
                return -80.0; // Never spend a 3rd defensive ARTS when not facing lethal!
            }
            if (state.defenseArtsUsedThisTurn >= 1 && (state.ownLifeCloth >= 3 || effectiveSigniDmg <= 1)) {
                return -50.0; // Already defended once this turn; save remaining LRIG Deck ARTS for later turns!
            }
        }

        double score = 35.0;
        int grantedBlocks = estimateGrantedDamageBlocks(p);
        if (p.blocksDamageOrAttack) {
            score += (grantedBlocks >= 2 && effectiveSigniDmg >= 2) ? 45.0 : 35.0;
        }
        if (p.removesOppSigni && countMatchingOppSigni(state, p) > 0) {
            int damagingMatches = countDamagingMatchingOppSigni(state, p);
            score += damagingMatches > 0 ? (30.0 + damagingMatches * 14.0) : -40.0;
        }
        if (p.disruptsOppLrig && lrigThreat > 0) score += 28.0;
        if (p.healsOrAddsLife) score += 30.0;
        if (p.isAssistGrow) score += 18.0;

        if (facingLethal) {
            score += 45.0;
            score -= p.enerCost * 2.0;
        } else {
            score -= p.enerCost * 12.0;
            // Don't blow a 3-Ener / 2-block / LRIG-trashing ARTS (like Prayer for Divine Blessings) on 1 non-lethal damage!
            if ((p.enerCost >= 3 || grantedBlocks >= 2) && effectiveSigniDmg <= 1 && state.ownLifeCloth >= 3) {
                return -40.0;
            }
            if (p.isArts && state.ownRecollectCount < 4 && p.enerCost <= 1) {
                score += 10.0;
            }
        }
        return score;
    }

    /**
     * Scores the attack priority of an upright own SIGNI during ATTACK_SIGNI.
     * Priority (first -> last):
     *   Double Crush (when dealing >=2 Life damage)
     *   > Lancer = Assassin = On-Attack Removal (equal tactical tier)
     *   > Winning / Open lane
     *   > Losing lane (last)
     */
    public static double scoreSigniAttackOrder(AiBoardSnapshot state, LaneSnapshot ownLane, AiDifficulty diff) {
        if (state == null || ownLane == null || !ownLane.occupied || ownLane.downed || ownLane.cantAttack) {
            return -100.0;
        }
        LaneSnapshot opp = state.getOppLane(ownLane.pos);
        boolean oppOccupied = (opp != null && opp.occupied);

        if (!diff.useSmartTactics) {
            // Simple EASY ordering
            if (!oppOccupied) return 90.0;
            if (ownLane.power >= opp.power) return 75.0 + (opp.power / 1000.0);
            return 35.0;
        }

        boolean canLancer = (ownLane.hasLancer || ownLane.hasSLancer) && oppOccupied && ownLane.power >= opp.power;
        boolean canHitLife = !oppOccupied || ownLane.hasAssassin || canLancer;

        // 1. Double Crush first when it can actually deal >= 2 Life Cloth damage
        if (ownLane.crushDamage >= 2 && state.oppLifeCloth >= 2 && canHitLife) {
            return 125.0 + ownLane.crushDamage * 5.0;
        }

        // 2. Lancer = Assassin = On-Attack Removal (equal tactical tier)
        if (ownLane.hasOnAttackRemoval || ownLane.hasAssassin || canLancer) {
            double tieBreaker = (ownLane.power / 100000.0);
            if (oppOccupied && ownLane.power >= opp.power) {
                tieBreaker += (opp.power / 20000.0);
            }
            return 105.0 + tieBreaker;
        }

        // 3. Normal open lane or winning battle (banish opposing SIGNI)
        if (!oppOccupied) {
            return 90.0 + (ownLane.power / 10000.0);
        }
        if (ownLane.power >= opp.power) {
            return 76.0 + (opp.power / 1000.0);
        }

        // 4. Losing battle with no Assassin/On-Attack effect -> swing last (minimal priority)
        return 18.0;
    }

    private static boolean wouldBreakGrowColors(AiBoardSnapshot state, AbilityProfile p) {
        if (state.nextGrowColorNeeds == null || state.nextGrowColorNeeds.isEmpty()) return false;
        for (Map.Entry<CardColor, Integer> need : state.nextGrowColorNeeds.entrySet()) {
            CardColor col = need.getKey();
            if (col == null || col == CardColor.COLORLESS) continue;
            int required = need.getValue();
            int have = state.ownEnerByColor.getOrDefault(col, 0);
            int spend = p.colorCosts.getOrDefault(col, 0);
            if (spend > 0 && (have - spend) < required) {
                return true;
            }
        }
        return false;
    }

    private static int countMatchingOppSigni(AiBoardSnapshot state, AbilityProfile p) {
        int c = 0;
        for (LaneSnapshot l : state.oppLanes) {
            if (!l.occupied) continue;
            if (p.maxTargetPower > 0 && l.power > p.maxTargetPower) continue;
            if (p.minTargetPower > 0 && l.power < p.minTargetPower) continue;
            c++;
        }
        return c;
    }

    private static int countBlockedOwnAttackers(AiBoardSnapshot state, AbilityProfile p) {
        int c = 0;
        for (LaneSnapshot own : state.ownLanes) {
            if (!own.occupied || own.downed || own.cantAttack) continue;
            LaneSnapshot opp = state.getOppLane(own.pos);
            if (opp == null || !opp.occupied) continue;
            if (p.maxTargetPower > 0 && opp.power > p.maxTargetPower) continue;
            if (p.minTargetPower > 0 && opp.power < p.minTargetPower) continue;
            c++;
        }
        return c;
    }

    private static int countDamagingMatchingOppSigni(AiBoardSnapshot state, AbilityProfile p) {
        int c = 0;
        for (LaneSnapshot opp : state.oppLanes) {
            if (!opp.occupied) continue;
            if (AiBoardEvaluator.estimateLaneIncomingDamage(state, opp) <= 0) continue;
            if (p.maxTargetPower > 0 && opp.power > p.maxTargetPower) continue;
            if (p.minTargetPower > 0 && opp.power < p.minTargetPower) continue;
            c++;
        }
        return c;
    }

    private AiMainPhasePlanner() {}
}
