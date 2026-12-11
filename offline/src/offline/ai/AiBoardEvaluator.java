package offline.ai;

import offline.ai.AiDecisionProvider.AiCardOption;
import offline.ai.AiDecisionProvider.AiCatalogOption;
import offline.ai.AiDecisionProvider.AiPromptContext;
import offline.ai.AiDecisionProvider.AiZoneOption;
import offline.ai.AiStateSerializer.AiBoardSnapshot;
import offline.ai.AiStateSerializer.LaneSnapshot;
import offline.ai.AiStateSerializer.PendingAttachTarget;
import open.batoru.core.gameplay.GameConst.CardLocation;
import open.batoru.core.gameplay.GameConst.GamePhase;
import open.batoru.core.gameplay.GameConst.SIGNIZonePosition;
import open.batoru.core.gameplay.pickers.TargetFilter.TargetHint;
import open.batoru.data.CardConst.CardColor;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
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
     * Effective LRIG level for THIS turn's Main Phase:
     * during Ener/Draw/Up Phase before Grow, if we can afford the next Grow this turn,
     * cards of level (ownLrigLevel + 1) are playable THIS VERY TURN and must NOT be treated as dead fodder!
     */
    public static int getEffectiveTurnLevel(AiBoardSnapshot state) {
        if (state == null) return 1;
        int lv = Math.max(0, state.ownLrigLevel);
        boolean preGrowPhase = state.ownTurn && (state.phase == GamePhase.ENER
                || state.phase == GamePhase.DRAW || state.phase == GamePhase.UP);
        if (preGrowPhase && lv < 3) {
            if (lv == 0) return 1; // Auto Lv0 -> Lv1 Grow
            if (state.ownEnerTotal + 1 >= state.nextGrowEnerCost) {
                return lv + 1; // About to Grow this turn!
            }
        }
        return Math.max(1, lv);
    }

    /**
     * Unified card retention value (higher = MORE important to KEEP in hand / pick on search;
     * lower = better fodder for Ener Charge / Discard / TrashCost).
     * Considers Servants, turn-adjusted effective level (pre-Grow aware!), duplicates,
     * power, and full ability quality (Enter, On-Attack, Attack-Phase-Start, keywords).
     */
    public static double evaluateCardKeepValue(AiBoardSnapshot state, AiCardOption c) {
        if (c == null) return 0.0;

        int sameNameInHand = 0;
        int sameLevelSigniInHand = 0;
        int servantsInHand = state != null ? state.ownServantsInHand : 0;
        if (state != null && state.ownHandCards != null && !state.ownHandCards.isEmpty()) {
            int countedServants = 0;
            for (AiCardOption hc : state.ownHandCards) {
                if (hc.isServant) countedServants++;
                if (!c.name.isEmpty() && c.name.equals(hc.name)) sameNameInHand++;
                if ("SIGNI".equals(hc.cardType) && !hc.isServant && hc.level == c.level) sameLevelSigniInHand++;
            }
            servantsInHand = Math.max(servantsInHand, countedServants);
        }

        // 1. Servant (Guard) value scales by how many we already hold
        if (c.isServant) {
            if (servantsInHand <= 0) {
                // Searching/picking a Servant when holding 0 Servants in hand!
                return (state != null && state.ownLifeCloth <= 5) ? 95.0 : 78.0;
            }
            if (servantsInHand == 1) return 76.0;
            if (servantsInHand == 2) return 54.0;
            return 22.0; // 3rd+ Servant is surplus -> safe to charge/discard/mulligan
        }

        int effLv = getEffectiveTurnLevel(state);
        String sumLow = c.abilitySummary != null ? c.abilitySummary.toLowerCase() : "";
        double val = 0.0;

        // 2. Curve playability based on effective level THIS turn
        if ("SIGNI".equals(c.cardType)) {
            if (c.level == effLv) {
                // Headline play THIS turn (e.g. Lv3 Boss on Turn 3 Ener Phase right before Grow!)
                val += 42.0;
            } else if (c.level == effLv - 1) {
                // Great Limit filler (Lv2 at Lv3, or Lv1 at Lv2)
                val += 28.0;
            } else if (c.level < effLv - 1) {
                // Low-level SIGNI late game (e.g. Lv1 at Lv3): keep 1 for Limit 6 (3+2+1), excess Lv1s are prime fodder!
                val += (sameLevelSigniInHand <= 1) ? 18.0 : 5.0;
            } else if (c.level == effLv + 1) {
                // Next turn's curve: keep 1 strong copy, extra copies are good Ener fodder
                val += (sameLevelSigniInHand <= 1) ? 24.0 : 8.0;
            } else {
                // 2+ turns away (e.g. Lv3 on Turn 1) -> unplayable early, prime Mulligan / Ener fodder
                val += 2.0;
            }

            // 3. Power & ability quality (catches Enter, On-Attack, Attack-Phase-Start bosses like WX26-P1-061!)
            val += c.power / 800.0;
            if (c.hasEnterAbility) {
                val += 10.0;
                if (sumLow.contains("draw") || sumLow.contains("look at") || sumLow.contains("search")
                        || sumLow.contains("banish") || sumLow.contains("ener") || sumLow.contains("under this")) {
                    val += 7.0;
                }
            }
            boolean hasAttackPhaseTrigger = c.hasOnAttackAbility
                    || sumLow.contains("beginning of your attack")
                    || sumLow.contains("whenever this signi attacks")
                    || sumLow.contains("アタックフェイズ開始時")
                    || sumLow.contains("アタックしたとき");
            if (hasAttackPhaseTrigger) {
                val += 14.0;
            }
            boolean hasCombatKeywordOrBigBuff = c.hasLancer || c.hasAssassin || c.hasDoubleCrush
                    || sumLow.contains("lancer") || sumLow.contains("assassin") || sumLow.contains("double crush")
                    || sumLow.contains("+5000") || sumLow.contains("+6000") || sumLow.contains("banish");
            if (hasCombatKeywordOrBigBuff) {
                val += 11.0;
            }
            if (c.hasActionAbility) {
                val += 5.0;
            }
        } else if ("SPELL".equals(c.cardType)) {
            boolean highValueSpell = sumLow.contains("draw") || sumLow.contains("look at")
                    || sumLow.contains("search") || sumLow.contains("banish") || sumLow.contains("onto the field");
            val += highValueSpell ? 34.0 : 18.0;
            if (state != null && state.turnCount <= 1) {
                val -= 10.0; // Turn 1 prioritizes SIGNI curve over Spells
            }
        } else {
            val += 15.0;
        }

        // 4. Duplicate discount: holding 2+ copies of the exact same card makes one copy safer to charge/discard
        if (sameNameInHand >= 2 && c.location == CardLocation.HAND) {
            val -= 14.0;
        }

        // 5. Playbook-guided card value adjustments (adapts 0ms micro-decisions to ANY deck!)
        if (state != null && state.deckPlaybook != null) {
            AiDeckPlaybook pb = state.deckPlaybook;
            if (pb.isKeyCard(c.name)) {
                val += 16.0;
            }
            if (pb.matchesDominantClass(c.abilitySummary)) {
                val += 6.0;
            }
        }

        return val;
    }

    /**
     * Higher score = MORE desirable to RETURN during Mulligan (i.e. Mulligan away).
     * Negative score = KEEP in opening hand.
     * Curve-aware: keeps 2-3 Lv1 SIGNI, 1-2 Servants, and 1 strong Lv2 if Lv1s are already secured.
     */
    public static double scoreMulliganReturn(AiBoardSnapshot state, AiCardOption c) {
        if (c == null) return 0.0;
        int lv1Count = 0;
        int servantCount = 0;
        if (state != null && state.ownHandCards != null) {
            for (AiCardOption hc : state.ownHandCards) {
                if (hc.isServant) servantCount++;
                else if ("SIGNI".equals(hc.cardType) && hc.level == 1) lv1Count++;
            }
        }
        // Keep 1-2 Servants (Guard) in opening hand, return excess 3rd+ Servants
        if (c.isServant) {
            return (servantCount >= 3) ? 15.0 : -28.0;
        }
        double pbAdj = 0.0;
        if (state != null && state.deckPlaybook != null) {
            AiDeckPlaybook pb = state.deckPlaybook;
            if (pb.isMulliganKeep(c.name)) pbAdj -= 24.0;
            if (pb.isEnerPriority(c.name) && c.level <= 2) pbAdj -= 8.0;
        }
        if ("SIGNI".equals(c.cardType)) {
            if (c.level == 1) {
                // Essential Turn 1 play; keep Enter/strong Lv1s, return surplus 4th+ vanilla Lv1
                double keepBonus = c.hasEnterAbility ? -12.0 : 0.0;
                return ((lv1Count >= 4 && !c.hasEnterAbility) ? 12.0 : (-42.0 + keepBonus)) + pbAdj;
            }
            if (c.level == 2) {
                // If we already have >= 2 Lv1s, keeping a strong Lv2 smooths Turn 2 curve!
                return ((lv1Count >= 2) ? -12.0 : 12.0) + pbAdj;
            }
            return 38.0 + pbAdj; // Level 3+ dead early -> mulligan away
        }
        if ("SPELL".equals(c.cardType)) {
            return 22.0 + pbAdj; // Spells are usually less urgent Turn 1 than Lv1 SIGNI
        }
        return 10.0 + pbAdj;
    }

    /**
     * Higher score = MORE desirable to put into Ener Zone during Ener Phase.
     * Pre-Grow aware (NEVER charges your Lv3 Boss right before Growing to Lv3!),
     * respects nextGrowColorNeeds, prefers charging duplicates / obsolete Lv1s / weak field Lv1s,
     * and skips charging from hand when Ener is already abundant and hand is low.
     */
    public static double scoreEnerCharge(AiBoardSnapshot state, AiCardOption c) {
        if (c == null) return -100.0;
        boolean fromField = isSigniFieldLocation(c.location);

        if (fromField) {
            double score = 0.0;
            int effLv = getEffectiveTurnLevel(state);
            // Charging a weak obsolete Lv1 SIGNI off the field when LRIG is Lv2+ frees Limit AND builds Ener!
            if (effLv >= 2 && c.level <= 1 && c.power <= 4000) {
                score += (effLv >= 3) ? 32.0 : 22.0;
            } else {
                // Don't strip strong/relevant blockers off the field unnecessarily
                score -= 28.0 + (c.level * 10.0) + (c.power / 1000.0);
            }
            return score;
        }

        // Base score inversely proportional to unified keep value
        double keepVal = evaluateCardKeepValue(state, c);
        double score = 38.0 - keepVal;

        // If Ener is already abundant and hand is low, strongly discourage charging from hand!
        if (state != null) {
            int comfortableEner = Math.max(4, state.nextGrowEnerCost + 3);
            if (state.ownEnerTotal >= comfortableEner && state.ownHandCount <= 3) {
                score -= 24.0;
            }
        }

        // Prefer charging cards that fulfill missing colors for NEXT Center LRIG Grow or Center LRIG color!
        CardColor lrigColor = state != null ? parseColor(state.ownLrigColor) : CardColor.COLORLESS;
        CardColor cardColor = parseColor(c.primaryColor);
        if (state != null && cardColor != CardColor.COLORLESS) {
            int growNeed = state.nextGrowColorNeeds.getOrDefault(cardColor, 0);
            int haveColor = state.ownEnerByColor.getOrDefault(cardColor, 0);
            if (growNeed > 0 && haveColor < growNeed) {
                score += 32.0; // Critical color missing for next Grow!
            } else if (lrigColor != CardColor.COLORLESS && cardColor == lrigColor && haveColor < 2) {
                score += 22.0;
            }
        }

        // Playbook-driven Ener Charge priority (e.g. #F Song Fragment cards for Princess Ripple!)
        if (state != null && state.deckPlaybook != null && !c.isServant) {
            AiDeckPlaybook pb = state.deckPlaybook;
            boolean isSongFrag = pb.hasMechanic(AiDeckPlaybook.DeckMechanic.SONG_FRAGMENT)
                    && c.abilitySummary != null
                    && (c.abilitySummary.contains("#F") || c.abilitySummary.toLowerCase().contains("song fragment"));
            if (pb.isEnerPriority(c.name) || isSongFrag) {
                score += 36.0;
            } else if (pb.isKeyCard(c.name)) {
                score -= 12.0;
            }
        }

        return score;
    }

    /**
     * Higher score = MORE desirable to DISCARD from hand (for hand-size limit, DiscardCost, or optional loot).
     * Uses unified keep value so AI discards duplicates / obsolete Lv1s / dead early Lv3s
     * instead of discarding Servants or key Boss SIGNIs!
     */
    public static double scoreDiscard(AiBoardSnapshot state, AiCardOption c) {
        if (c == null) return 0.0;
        return 34.0 - evaluateCardKeepValue(state, c);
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
            // NEVER Rise a Rise SIGNI on top of an already-Risen upright SIGNI!
            if (signi.isRise && ownLane.isRise && !ownLane.downed) {
                return -80.0;
            }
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
     * Backward-compatible 3-arg target card evaluator.
     */
    public static double scoreTargetCard(AiBoardSnapshot state, AiCardOption c, TargetHint hint) {
        return scoreTargetCard(state, null, c, hint);
    }

    /**
     * Context-aware card targeting evaluator (Pillar 4 + Bug 2.1 fix):
     * - Bug 2.1 fix: TargetHint.HAND / ENER on own cards from LOOKED / DECK / TRASH / LIFE_CLOTH
     *   is ALWAYS a beneficial resource gain (positive score), never treated as offensive sacrifice!
     * - Defense Step: prioritizes opponent SIGNI that actually deal Life Cloth damage
     *   (Double Crush / Assassin / open lane / Lancer) over blocked 0-damage vanilla SIGNI!
     * - Offense: prioritizes opponent blockers facing our upright attackers!
     * - Buffs: matches +power to losing battles that flip to wins, Lancer to winning battles,
     *   Assassin to losing battles, Double Crush to open lanes!
     */
    public static double scoreTargetCard(AiBoardSnapshot state, AiPromptContext ctx, AiCardOption c, TargetHint hint) {
        if (c == null) return -100.0;

        String descLow = (ctx != null && ctx.description != null) ? ctx.description.toLowerCase() : "";
        boolean fromField = isSigniFieldLocation(c.location);
        boolean fromResourceSource = (c.location == CardLocation.LOOKED
                || c.location == CardLocation.REVEALED
                || c.location == CardLocation.DECK_MAIN
                || c.location == CardLocation.TRASH
                || c.location == CardLocation.DECK_LRIG
                || c.location == CardLocation.TRASH_LRIG
                || c.location == CardLocation.LIFE_CLOTH);

        // Distinguish truly harmful actions on own cards from beneficial resource-gain hints (Bug 2.1 fix!)
        boolean isBeneficialOwnPickup = c.isOwnCard && (
                (hint == TargetHint.HAND && !fromField)
                        || (hint == TargetHint.ENER && fromResourceSource)
                        || (hint == TargetHint.FIELD)
                        || (ctx != null && ctx.kind == AiDecisionProvider.PromptKind.SEARCH_DECK && !fromField)
        );

        boolean offensiveHint = !isBeneficialOwnPickup && (
                hint == TargetHint.BANISH || hint == TargetHint.DOWN || hint == TargetHint.FREEZE
                        || hint == TargetHint.TRASH || (hint == TargetHint.HAND && (!c.isOwnCard || fromField))
                        || hint == TargetHint.TOP || hint == TargetHint.BOTTOM || hint == TargetHint.SHUFFLE
                        || hint == TargetHint.EXCLUDE || (hint == TargetHint.ENER && !fromResourceSource)
                        || hint == TargetHint.MINUS || hint == TargetHint.MUTE
                        || hint == TargetHint.DELETE || hint == TargetHint.DISCARD
        );
        boolean beneficialOppBuff = (hint == TargetHint.PLUS || hint == TargetHint.UP || hint == TargetHint.HEAL);

        // 1. Targeting OPPONENT's card (removal / freeze / down / bounce / mute / disable-attack)
        if (!c.isOwnCard) {
            double threat = 30.0 + (c.level * 12.0) + (c.power / 400.0);
            if (!c.isDowned) threat += 10.0;
            if (beneficialOppBuff && !descLow.contains("can't attack") && !descLow.contains("cannot attack")
                    && !descLow.contains("disable")) {
                return -threat; // Never beneficially buff opponent's card if optional!
            }

            boolean defending = state != null && (!state.ownTurn || state.phase == GamePhase.ATTACK_DEF);
            boolean alreadyNeutralized = c.isDowned
                    || (c.cardIndex != null && AiStateSerializer.isOppCardNeutralizedThisTurn(c.cardIndex.getId()));
            if (defending && alreadyNeutralized) {
                return -200.0; // NEVER double-target an already-disabled or already-downed attacker!
            }

            if (defending && c.location == CardLocation.LRIG) {
                if (state.oppLrigDowned) return -200.0;
                // Only prioritize disabling opponent LRIG when we have NO Guard (Servant) in hand
                return (state.ownServantsInHand == 0) ? 110.0 : 15.0;
            }

            LaneSnapshot oppLane = findLaneForCard(state, c, false);
            if (state != null && oppLane != null && oppLane.occupied) {
                if (defending) {
                    if (oppLane.cantAttack || oppLane.downed) {
                        return -200.0; // Already neutralized this turn!
                    }
                    // Defense Step: prioritize actual Life Cloth damage threats over blocked 0-damage SIGNI!
                    int dmg = estimateLaneIncomingDamage(state, oppLane);
                    if (dmg > 0) {
                        threat += 120.0 * dmg;
                    } else {
                        return -40.0; // Blocked vanilla deals 0 damage right now — skip if optional, always last if mandatory!
                    }
                } else {
                    // Offense (Main / Attack-Pre): removing a blocker facing our upright attacker = +1/+2 Life damage!
                    SIGNIZonePosition ownPos = SIGNIZonePosition.getOppositeSIGNIPosition(oppLane.pos);
                    LaneSnapshot ownFacing = state.getOwnLane(ownPos);
                    if (ownFacing != null && ownFacing.occupied && !ownFacing.downed && !ownFacing.cantAttack) {
                        threat += 65.0;
                        if (ownFacing.power < oppLane.power) threat += 35.0; // Unblocks a losing lane!
                        if (ownFacing.crushDamage >= 2 && state.oppLifeCloth >= 2) threat += 30.0;
                    }
                    if (oppLane.hasAssassin || oppLane.hasLancer || oppLane.hasSLancer || oppLane.hasOnAttackRemoval) {
                        threat += 22.0; // Dangerous threat on opponent's next turn
                    }
                }
            }
            return threat;
        }

        // 2. Returning own HAND cards to bottom/top of deck for hand-refresh (e.g. WX25-P1-046 Exchange Enhance):
        //    Actively cycle dead/duplicate/off-curve cards while keeping Servants and key playable curve cards!
        if ((hint == TargetHint.BOTTOM || hint == TargetHint.TOP) && c.location == CardLocation.HAND) {
            return scoreHandCycleReturn(state, c);
        }

        // 2a. Putting own TRASH cards under a SIGNI (e.g. WX26-P1-105 Code Eat Sesame Oil):
        //     Match the exact power of the opponent's SIGNI across from our SIGNI (and other opponent SIGNI)!
        if (c.location == CardLocation.TRASH
                && (hint == TargetHint.UNDER || descLow.contains("under this signi") || descLow.contains("の下に置") || descLow.contains("下面"))) {
            return scoreTrashUnderCard(state, c, null);
        }

        // 2b. Forced sacrifice / discard / trash / self-bounce on OWN card -> pick WEAKEST / lowest keep value
        if (offensiveHint) {
            return -evaluateCardKeepValue(state, c);
        }

        // 3. Selecting an Acce / Accessory card to attach from Deck / LRIG Deck / Hand / Trash
        //    (e.g., Mel-Cheers searching LRIG Deck for Ketchacha / Back Fat Mashimashi / Soft-Boiled Egg)
        if (hint == TargetHint.ATTACH && !isSigniFieldLocation(c.location)
                && (c.location == CardLocation.DECK_LRIG || looksLikeAcceCard(c.name, c.abilitySummary))) {
            return scoreAcceCard(state, c.name, c.abilitySummary, c.level, c.power);
        }

        // 3b. Beneficial pickup of OWN card to Hand / Field / Ener (e.g. Look-top-5, Search Deck, Trash recovery)
        if (isBeneficialOwnPickup || (fromResourceSource && !offensiveHint)) {
            double val = 20.0 + evaluateCardKeepValue(state, c);
            if (hint == TargetHint.FIELD && state != null && c.level <= Math.max(1, state.ownLrigLevel)) {
                val += 25.0;
            }
            return val;
        }

        // 4. Buffing OWN field SIGNI (+power, Lancer, Assassin, Double Crush, Up, Attach)
        double val = 25.0 + (c.level * 10.0) + (c.power / 500.0);
        LaneSnapshot ownLane = findLaneForCard(state, c, true);
        if (state != null && ownLane != null && ownLane.occupied) {
            LaneSnapshot opp = state.getOppLane(ownLane.pos);
            boolean oppOcc = (opp != null && opp.occupied);

            if (hint == TargetHint.ATTACH) {
                // Choosing WHICH own SIGNI receives an Acce:
                // Prioritize SIGNI with Acce synergy (Happy Wedding, Omurice, Peach Tart),
                // upright attackers that can leverage Choco Spray / Steak Sauce / Mayonnaise!
                if (hasAcceSynergy(c.name, c.abilitySummary)) {
                    val += 48.0;
                }
                if (ownLane.downed) {
                    val -= 45.0; // Avoid wasting an offensive Acce on an already-downed SIGNI
                } else {
                    if (oppOcc && ownLane.power < opp.power && (ownLane.power + 3000.0) >= opp.power) {
                        val += 32.0; // +3000 Acce flips a losing battle!
                    }
                    if (ownLane.power >= 10000.0 && state.ownEnerTotal >= 3 && hasAnyOppSigniAtOrBelow(state, ownLane.power)) {
                        val += 35.0; // Prime candidate for On-Attack Removal Acce (Choco Spray)!
                    }
                    if (oppOcc && ownLane.power >= opp.power) {
                        val += 22.0; // Prime candidate for Battle-Banish Ener Charge (Steak Sauce) or Lancer!
                    }
                }
            } else if (descLow.contains("lancer") || descLow.contains("ランサー")) {
                // Lancer only deals Life damage if facing an opposing SIGNI we can banish!
                if (oppOcc && !ownLane.downed && ownLane.power >= opp.power) val += 105.0;
                else if (oppOcc && !ownLane.downed) val += 10.0;
                else val -= 80.0; // Useless on an open lane!
            } else if (descLow.contains("assassin") || descLow.contains("アサシン")) {
                // Assassin shines on a lane blocked by a stronger SIGNI!
                if (oppOcc && !ownLane.downed && ownLane.power < opp.power) val += 110.0;
                else if (oppOcc && !ownLane.downed) val += 55.0;
                else val -= 80.0; // Useless on an open lane!
            } else if (descLow.contains("double crush") || descLow.contains("ダブルクラッシュ")) {
                // Double Crush shines on an open lane or Assassin lane when opponent has >= 2 Life!
                if (!ownLane.downed && (!oppOcc || ownLane.hasAssassin)) {
                    val += (state.oppLifeCloth >= 2) ? 110.0 : 25.0;
                } else {
                    val -= 35.0;
                }
            } else if (hint == TargetHint.PLUS || descLow.contains("power +") || descLow.contains("gets +")) {
                double delta = AiAbilityClassifier.parsePowerPlusDelta(descLow);
                if (delta <= 0) delta = 3000.0;
                if (oppOcc && !ownLane.downed && ownLane.power < opp.power && (ownLane.power + delta) >= opp.power) {
                    val += 105.0; // Flips a losing battle into a winning banish!
                } else if (oppOcc && !ownLane.downed && ownLane.power < opp.power) {
                    val += 30.0;
                }
            } else if (hint == TargetHint.UP && ownLane.downed) {
                val += 80.0; // Strongly prefer upping an actually downed SIGNI!
            }
        }
        return val;
    }

    /**
     * Evaluates a catalog option (e.g. Mel-Angel's Kiss Craft Acce selection:
     * Mayonnaise +3000 vs Steak Sauce Battle-Banish Ener Charge vs Choco Spray On-Attack Banish).
     */
    public static double scoreCatalogOption(AiBoardSnapshot state, AiPromptContext ctx, AiCatalogOption opt) {
        if (opt == null) return -100.0;
        String desc = opt.description != null ? opt.description : "";
        String ctxDesc = (ctx != null && ctx.description != null) ? ctx.description.toLowerCase() : "";
        boolean isAcceCatalog = looksLikeAcceCard(opt.name, desc)
                || ctxDesc.contains("acce") || ctxDesc.contains("accessory")
                || ctxDesc.contains("アクセ") || ctxDesc.contains("附属");
        if (isAcceCatalog) {
            return scoreAcceCard(state, opt.name, desc, opt.level, opt.power);
        }
        // Generic non-Acce catalog selection (e.g. naming a card): prefer higher level / power
        return 20.0 + (opt.level * 6.0) + (opt.power / 1000.0);
    }

    /**
     * Context-aware scoring for Acce / Accessory cards (supports EN, JP, ZH descriptions):
     *   - On-Attack Removal Acce (e.g. Code Eat Choco Spray): highest priority when affordable & a valid target exists!
     *   - Lancer Acce (e.g. Back Fat Mashimashi): highest priority when facing a banishable blocker!
     *   - Battle-Banish Ener Charge Acce (e.g. Code Eat Steak Sauce): high priority when winning battle (especially when Ener <= 6)!
     *   - Survival / Leave-Field Replacement Acce (e.g. Soft-Boiled Egg): great on Turn 1 or protecting a key Boss SIGNI!
     *   - Pure Power Buff Acce (e.g. Code Eat Mayonnaise +3000, Ketchacha +10000): top pick ONLY when it flips a losing lane,
     *     boosts Omurice's half-power removal threshold, or on Turn 1 / open lanes where offensive triggers can't fire!
     */
    public static double scoreAcceCard(AiBoardSnapshot state, String name, String desc, int level, double power) {
        String d = desc != null ? desc.toLowerCase() : "";
        String n = name != null ? name.toLowerCase() : "";

        // Resolve the target SIGNI receiving this Acce (remembered from step 1, or best upright own SIGNI fallback)
        LaneSnapshot targetLane = null;
        double targetPower = 0.0;
        int targetLevel = 0;
        boolean targetDowned = false;
        String targetName = "";

        PendingAttachTarget pending = AiStateSerializer.getPendingAttachTarget(state);
        if (pending != null) {
            targetName = pending.name != null ? pending.name.toLowerCase() : "";
            targetPower = pending.power;
            targetLevel = pending.level;
            targetDowned = pending.downed;
            if (state != null && pending.lanePos != null) {
                LaneSnapshot live = state.getOwnLane(pending.lanePos);
                if (live != null && live.occupied) {
                    targetLane = live;
                    targetPower = live.power;
                    targetLevel = live.level;
                    targetDowned = live.downed;
                    if (targetName.isEmpty()) targetName = live.name.toLowerCase();
                }
            }
        }
        if (targetLane == null && state != null) {
            for (LaneSnapshot l : state.ownLanes) {
                if (l.occupied && !l.downed && (targetLane == null || l.power > targetLane.power)) {
                    targetLane = l;
                }
            }
            if (targetLane != null) {
                targetPower = targetLane.power;
                targetLevel = targetLane.level;
                targetDowned = targetLane.downed;
                targetName = targetLane.name.toLowerCase();
            }
        }

        LaneSnapshot oppFacing = (state != null && targetLane != null) ? state.getOppLane(targetLane.pos) : null;
        boolean oppOcc = (oppFacing != null && oppFacing.occupied);
        boolean cantAttackNow = targetDowned || (state != null && state.turnCount <= 1);

        // Account for Code Happy Wedding on our field (grants +1 Ener and +5000 power to Acce'd SIGNI at Attack Phase start!)
        boolean hasWedding = hasOwnLaneNamed(state, "happy wedding", "ウェディング", "婚礼蛋糕");
        double effectivePower = targetPower + (hasWedding && state != null && state.phase == GamePhase.MAIN ? 5000.0 : 0.0);
        int effectiveEner = (state != null ? state.ownEnerTotal : 0) + (hasWedding && state != null && state.phase == GamePhase.MAIN ? 1 : 0);

        // Classify Acce effect
        boolean isOnAttackRemoval = (d.contains("attacks") || d.contains("アタックしたとき") || d.contains("攻击时"))
                && (d.contains("banish") || d.contains("バニッシュ") || d.contains("破坏")
                || d.contains("trash") || d.contains("return") || d.contains("power -"));
        boolean isLancer = d.contains("lancer") || d.contains("ランサー") || d.contains("枪兵");
        boolean isEnerOnBanish = d.contains("ener charge") || d.contains("エナチャージ") || d.contains("能量填充");
        boolean isSurvival = (d.contains("leave the field") || d.contains("場を離れる") || d.contains("离场"))
                && (d.contains("instead") || d.contains("代わりに") || d.contains("替代"));
        double plusDelta = AiAbilityClassifier.parsePowerPlusDelta(d);

        // 1. On-Attack Removal Acce (e.g. Code Eat Choco Spray: pay G G X -> banish opp SIGNI with power <= this SIGNI)
        if (isOnAttackRemoval) {
            if (state == null || cantAttackNow || state.countOppSigni() == 0) {
                return 10.0;
            }
            int enerCost = parseSymbolEnerCost(d);
            int greenNeed = countSymbolOccurrences(d, "%g");
            if (enerCost == 0 && (d.contains("pay") || d.contains("支払") || d.contains("支付"))) {
                enerCost = 3; // Safe default if description stripped %G %G %X tokens
            }
            int ownGreen = state.ownEnerByColor.getOrDefault(CardColor.GREEN, 0);
            boolean greenOk = (greenNeed == 0) || state.ownEnerByColor.isEmpty()
                    || (ownGreen + (hasWedding ? 1 : 0) >= greenNeed);
            boolean canAfford = (effectiveEner >= enerCost) && greenOk;
            if (!canAfford) {
                return 8.0; // Can't pay the on-attack cost — pick a free Acce instead!
            }

            boolean powerCapped = d.contains("equal to or less than this signi")
                    || d.contains("このシグニのパワー以下") || d.contains("这只精灵的力量以下");
            double cap = powerCapped ? effectivePower : Double.MAX_VALUE;
            int matchingOpp = 0;
            boolean facingMatches = false;
            boolean highThreatMatches = false;
            for (LaneSnapshot opp : state.oppLanes) {
                if (opp.occupied && opp.power <= cap) {
                    matchingOpp++;
                    if (oppFacing != null && opp.pos == oppFacing.pos) facingMatches = true;
                    if (opp.level >= 3 || opp.power >= 10000.0 || opp.hasLancer || opp.hasAssassin || opp.hasOnAttackRemoval) {
                        highThreatMatches = true;
                    }
                }
            }
            if (matchingOpp == 0) {
                return 9.0; // No opponent SIGNI within power cap!
            }

            double score = 98.0;
            if (facingMatches) score += 24.0;      // Clears own lane -> +1 direct Life Cloth damage!
            if (matchingOpp >= 2) score += 8.0;
            if (highThreatMatches) score += 10.0;
            if (state.oppLifeCloth <= 3) score += 14.0; // Push for lethal!
            if (effectiveEner >= enerCost + 2) score += 10.0; // Plenty of Ener left for defense!
            if (state.ownLifeCloth <= 2 && (effectiveEner - enerCost) < 2) {
                score -= 28.0; // Keep Ener for defensive ARTS when low on Life!
            }
            return score;
        }

        // 2. Lancer Acce (e.g. Back Fat Mashimashi)
        if (isLancer) {
            if (!cantAttackNow && oppOcc && effectivePower >= oppFacing.power) {
                double score = 116.0;
                if (state != null && state.oppLifeCloth <= 3) score += 12.0;
                return score;
            }
            return (!cantAttackNow && oppOcc) ? 18.0 : 8.0;
        }

        // 3. Battle-Banish Ener Charge Acce (e.g. Code Eat Steak Sauce)
        if (isEnerOnBanish) {
            if (!cantAttackNow && oppOcc && effectivePower >= oppFacing.power) {
                double score = 82.0;
                if (state != null && state.ownEnerTotal <= 4) score += 26.0;      // Ener-hungry -> top priority!
                else if (state != null && state.ownEnerTotal <= 6) score += 12.0; // Solid resource advantage!
                return score;
            }
            return 14.0; // Can't banish in battle on open lane or losing matchup
        }

        // 4. Survival / Leave-Field Replacement Acce (e.g. Soft-Boiled Egg)
        if (isSurvival) {
            if (cantAttackNow || (!oppOcc && (targetLevel >= 3 || targetPower >= 10000.0))) {
                return 78.0;
            }
            double score = 56.0;
            if (state != null && state.ownLifeCloth <= 3) score += 12.0;
            return score;
        }

        // 5. Pure Power Buff Acce (e.g. Code Eat Mayonnaise +3000, Ketchacha +10000)
        if (plusDelta > 0.0) {
            // Top value ONLY when the +power actually flips a losing battle into a winning banish!
            if (!cantAttackNow && oppOcc && effectivePower < oppFacing.power && (effectivePower + plusDelta) >= oppFacing.power) {
                return 112.0;
            }
            // High value on Code Order Omurice when the power boost unlocks a new half-power banish target!
            if (!cantAttackNow && state != null
                    && (targetName.contains("omurice") || targetName.contains("オムライス") || targetName.contains("蛋包饭"))) {
                double oldHalf = effectivePower / 2.0;
                double newHalf = (effectivePower + plusDelta) / 2.0;
                for (LaneSnapshot opp : state.oppLanes) {
                    if (opp.occupied && opp.power > oldHalf && opp.power <= newHalf) {
                        return 94.0;
                    }
                }
            }
            // Decent defensive/board value when unable to attack (Turn 1) or facing an open lane
            if (cantAttackNow || !oppOcc) {
                return 58.0 + Math.min(18.0, plusDelta / 1000.0);
            }
            // Already winning the lane without needing +power -> lower than Steak Sauce / Choco Spray / Lancer!
            if (effectivePower >= oppFacing.power) {
                return 30.0 + Math.min(10.0, plusDelta / 2000.0);
            }
            // Still losing even with +power (e.g. 5000 + 3000 < 12000) -> weak
            return 24.0 + Math.min(8.0, plusDelta / 2000.0);
        }

        // Fallback for unrecognized Acce cards
        return 35.0 + (level * 4.0) + (n.contains("choco") ? 10.0 : 0.0);
    }

    public static boolean looksLikeAcceCard(String name, String desc) {
        String d = desc != null ? desc.toLowerCase() : "";
        return d.contains("attached to it as an") || d.contains("accessorized with")
                || d.contains("これにアクセされている") || d.contains("被此牌附属的精灵")
                || d.contains("[[acce]]") || d.contains("[[accessory]]") || d.contains("【アクセ】");
    }

    private static boolean hasAcceSynergy(String name, String desc) {
        String n = name != null ? name.toLowerCase() : "";
        String d = desc != null ? desc.toLowerCase() : "";
        return n.contains("happy wedding") || n.contains("omurice") || n.contains("peach tart")
                || n.contains("ウェディング") || n.contains("オムライス") || n.contains("ピーチタルト")
                || d.contains("[[acce]]") || d.contains("[[accessory]]")
                || d.contains("【アクセ】") || d.contains("【附属】");
    }

    private static boolean hasOwnLaneNamed(AiBoardSnapshot state, String en, String jp, String zh) {
        if (state == null) return false;
        for (LaneSnapshot l : state.ownLanes) {
            if (!l.occupied || l.name == null) continue;
            String ln = l.name.toLowerCase();
            if (ln.contains(en) || ln.contains(jp) || ln.contains(zh)) return true;
        }
        return false;
    }

    private static boolean hasAnyOppSigniAtOrBelow(AiBoardSnapshot state, double maxPower) {
        if (state == null) return false;
        for (LaneSnapshot opp : state.oppLanes) {
            if (opp.occupied && opp.power <= maxPower) return true;
        }
        return false;
    }

    private static int parseSymbolEnerCost(String descLow) {
        if (descLow == null || descLow.isEmpty()) return 0;
        int total = 0;
        for (String sym : new String[]{"%g", "%r", "%b", "%w", "%k", "%x"}) {
            total += countSymbolOccurrences(descLow, sym);
        }
        return total;
    }

    private static int countSymbolOccurrences(String text, String token) {
        if (text == null || token == null || token.isEmpty()) return 0;
        int count = 0;
        int idx = 0;
        while ((idx = text.indexOf(token, idx)) >= 0) {
            // Skip zero-cost tokens like %g0
            int after = idx + token.length();
            if (after < text.length() && text.charAt(after) == '0') {
                idx = after;
                continue;
            }
            count++;
            idx = after;
        }
        return count;
    }

    private static boolean isSigniFieldLocation(CardLocation loc) {
        return loc == CardLocation.SIGNI_LEFT || loc == CardLocation.SIGNI_CENTER || loc == CardLocation.SIGNI_RIGHT;
    }

    private static LaneSnapshot findLaneForCard(AiBoardSnapshot state, AiCardOption c, boolean own) {
        if (state == null || c == null) return null;
        SIGNIZonePosition pos = null;
        if (c.location == CardLocation.SIGNI_LEFT) pos = SIGNIZonePosition.LEFT;
        else if (c.location == CardLocation.SIGNI_CENTER) pos = SIGNIZonePosition.CENTER;
        else if (c.location == CardLocation.SIGNI_RIGHT) pos = SIGNIZonePosition.RIGHT;
        if (pos == null) return null;
        List<LaneSnapshot> lanes = own ? state.ownLanes : state.oppLanes;
        for (LaneSnapshot l : lanes) {
            if (l.pos == pos) return l;
        }
        return null;
    }

    /**
     * Evaluates returning a card from HAND to bottom/top of deck for hand-cycling effects
     * (e.g. WX25-P1-046 Exchange Enhance: put up to 5 cards from hand to bottom, draw that many + 1).
     * Positive score (> 5.0) = actively cycle this card away for a fresh draw;
     * Negative score = KEEP this card in hand.
     */
    public static double scoreHandCycleReturn(AiBoardSnapshot state, AiCardOption c) {
        if (c == null) return -50.0;
        int effLv = getEffectiveTurnLevel(state);
        int sameNameInHand = 0;
        int sameLevelSigniInHand = 0;
        int servantsInHand = state != null ? state.ownServantsInHand : 0;
        int playableThisTurn = 0;
        if (state != null && state.ownHandCards != null && !state.ownHandCards.isEmpty()) {
            int countedServants = 0;
            for (AiCardOption hc : state.ownHandCards) {
                if (hc.isServant) countedServants++;
                if (!c.name.isEmpty() && c.name.equals(hc.name)) sameNameInHand++;
                if ("SIGNI".equals(hc.cardType) && !hc.isServant) {
                    if (hc.level == c.level) sameLevelSigniInHand++;
                    if (hc.level <= effLv) playableThisTurn++;
                }
            }
            servantsInHand = Math.max(servantsInHand, countedServants);
        }

        // 1. Servants (Guard): ALWAYS keep 1-2 Guards; cycle 3rd+ surplus Guard!
        if (c.isServant) {
            if (servantsInHand >= 3) return 28.0;
            return (servantsInHand <= 1) ? -48.0 : -26.0;
        }

        int emptyLanes = state != null ? Math.max(0, 3 - state.countOwnSigni()) : 3;
        boolean boardFull = (emptyLanes == 0);
        String sumLow = c.abilitySummary != null ? c.abilitySummary.toLowerCase() : "";
        boolean hasStrongText = c.hasEnterAbility || c.hasOnAttackAbility || c.hasLancer
                || c.hasAssassin || c.hasDoubleCrush
                || sumLow.contains("draw") || sumLow.contains("search") || sumLow.contains("banish")
                || sumLow.contains("ener") || sumLow.contains("under this");

        if ("SIGNI".equals(c.cardType)) {
            double score = 0.0;

            if (c.level >= effLv + 2) {
                // Unplayable for 2+ turns (e.g. Lv3 SIGNI at LRIG Lv1) -> always cycle!
                score = 46.0;
            } else if (c.level == effLv + 1) {
                // Next turn's curve (e.g. Lv3 at LRIG Lv2): keep 1 strong copy, cycle extra copies!
                if (sameLevelSigniInHand >= 2 || sameNameInHand >= 2) {
                    score = 30.0;
                } else {
                    score = hasStrongText ? -18.0 : 12.0;
                }
            } else if (c.level < effLv - 1) {
                // Outdated low-level SIGNI late game (e.g. Lv1 at LRIG Lv3) -> prime cycle fodder!
                score = (boardFull || sameLevelSigniInHand >= 2 || !hasStrongText) ? 34.0 : 16.0;
            } else if (c.level == effLv - 1) {
                // Secondary curve (e.g. Lv1 at Lv2, or Lv2 at Lv3)
                if (boardFull) {
                    score = hasStrongText ? 12.0 : 28.0;
                } else if (sameNameInHand >= 2 || sameLevelSigniInHand >= 3) {
                    score = 26.0;
                } else if (!hasStrongText && c.power <= 5000.0) {
                    score = 22.0;
                } else if (playableThisTurn > emptyLanes + 1) {
                    score = 14.0;
                } else {
                    score = -16.0;
                }
            } else {
                // Headline curve level (c.level == effLv, e.g. Lv2 at Lv2, Lv3 at Lv3)
                if (sameNameInHand >= 2 && (boardFull || sameNameInHand >= 3)) {
                    score = 22.0;
                } else if (boardFull && !hasStrongText && c.power <= 8000.0) {
                    score = 18.0;
                } else if (sameNameInHand >= 2 && playableThisTurn > emptyLanes + 1) {
                    score = 14.0;
                } else {
                    score = hasStrongText ? -32.0 : -14.0;
                }
            }

            // Extra duplicate bonus to avoid holding 2-3 copies of the same SIGNI
            if (sameNameInHand >= 2 && score > -20.0) {
                score += 10.0;
            }
            return score;
        }

        // Spells: keep strong utility spells, cycle low-impact or duplicate spells
        if ("SPELL".equals(c.cardType)) {
            boolean highValueSpell = sumLow.contains("draw") || sumLow.contains("look at")
                    || sumLow.contains("search") || sumLow.contains("banish") || sumLow.contains("onto the field");
            if (sameNameInHand >= 2) return 18.0;
            return highValueSpell ? -20.0 : 16.0;
        }
        return 10.0;
    }

    /**
     * Evaluates selecting a Trash SIGNI to put UNDER our SIGNI (e.g. WX26-P1-105 Code Eat Sesame Oil,
     * whose @A [G][X] grants Lancer specifically against opponent SIGNI matching the power of SIGNI under it).
     * Heavily prioritizes:
     *   1) Exact power match with the opponent SIGNI directly across from the active/newly-entered SIGNI
     *   2) Exact power match with any other opponent SIGNI on the field
     *   3) Distinct power coverage (strongly penalizing duplicate powers when picking 2 cards!)
     */
    public static double scoreTrashUnderCard(AiBoardSnapshot state, AiCardOption c, Set<Integer> alreadyPickedPowers) {
        if (c == null) return -100.0;
        int candPower = (int) Math.round(c.power);

        // Penalize picking a 2nd card with the exact same power as one already chosen (cover 2 distinct powers!)
        if (alreadyPickedPowers != null && alreadyPickedPowers.contains(candPower)) {
            return -160.0 + (c.level * 2.0);
        }

        LaneSnapshot sourceLane = resolveTrashUnderSourceLane(state);
        LaneSnapshot oppFacing = (state != null && sourceLane != null) ? state.getOppLane(sourceLane.pos) : null;
        double sourcePower = (sourceLane != null && sourceLane.occupied) ? sourceLane.power : 12000.0;

        // 1. Exact match with directly facing opponent SIGNI -> top priority!
        if (oppFacing != null && oppFacing.occupied && (int) Math.round(oppFacing.power) == candPower) {
            return (oppFacing.power <= sourcePower) ? 280.0 : 210.0;
        }

        // 2. Exact match with ANY other occupied opponent SIGNI on the field
        if (state != null) {
            for (LaneSnapshot opp : state.oppLanes) {
                if (opp.occupied && (int) Math.round(opp.power) == candPower) {
                    return (opp.power <= sourcePower) ? 155.0 : 120.0;
                }
            }
        }

        // 3. No exact opponent match on board right now -> prefer high-frequency WIXOSS power tiers
        //    likely to be played next turn (12000, 8000, 10000, 5000, 3000)
        if (candPower == 12000) return 58.0;
        if (candPower == 8000) return 52.0;
        if (candPower == 10000) return 46.0;
        if (candPower == 5000) return 38.0;
        if (candPower == 3000) return 30.0;
        return 20.0 + Math.min(20.0, candPower / 600.0);
    }

    private static LaneSnapshot resolveTrashUnderSourceLane(AiBoardSnapshot state) {
        if (state == null) return null;
        // 1. Prefer the exact lane where a SIGNI just entered this turn (e.g. Sesame Oil @E)
        SIGNIZonePosition lastPos = AiStateSerializer.getLastEnteredOwnSigniPos(state);
        if (lastPos != null) {
            LaneSnapshot l = state.getOwnLane(lastPos);
            if (l != null && l.occupied) return l;
        }
        // 2. Fallback: find an upright Code Eat Sesame Oil on our field
        for (LaneSnapshot l : state.ownLanes) {
            if (!l.occupied || l.name == null) continue;
            String ln = l.name.toLowerCase();
            if (ln.contains("sesame oil") || ln.contains("ゴマアブラ") || ln.contains("胡麻油")) {
                return l;
            }
        }
        return null;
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
            // NEVER pick an opponent SIGNI zone we ALREADY locked this turn (e.g. WX26-P2-007 Gigantic Salvo $T2)!
            if (state != null && z.position != null
                    && AiStateSerializer.isOppSigniZoneLockedThisTurn(state.turnCount, z.position)) {
                return -500.0;
            }
            score += 15.0;
            if (z.isOccupied) {
                score += 40.0 + (z.currentSigniPower / 400.0);
            }
            // Prefer locking an opponent zone facing our empty lane (blocks guaranteed damage next turn!)
            if (!z.oppLaneOccupied) {
                score += 18.0;
            }
            // Mild deterministic tie-break (CENTER > LEFT > RIGHT) when multiple empty lanes remain
            if (z.position == SIGNIZonePosition.CENTER) score += 3.0;
            else if (z.position == SIGNIZonePosition.LEFT) score += 1.5;
        }
        return score;
    }

    /**
     * Counts how many cards in hand are genuinely desirable to cycle away (dead/duplicate/off-curve).
     * Used to gate 0-net-card rummage/loot abilities (e.g. WX26-P1-075 Billy the Kid @A #C) so AI
     * never wastes Coins when its hand already has playable cards!
     */
    public static int countCycleableHandCards(AiBoardSnapshot state) {
        if (state == null || state.ownHandCards == null || state.ownHandCards.isEmpty()) return 0;
        int count = 0;
        for (AiCardOption hc : state.ownHandCards) {
            if (scoreHandCycleReturn(state, hc) > 10.0) {
                count++;
            }
        }
        return count;
    }

    /**
     * Parses "power N or less" / "パワーN以下" / "力量N以下" cap from a lowercase ability description.
     */
    public static double parsePowerOrLess(String descLow) {
        if (descLow == null || descLow.isEmpty()) return 0.0;
        Matcher m = POWER_OR_LESS.matcher(descLow);
        if (m.find()) {
            try { return Double.parseDouble(m.group(1)); } catch (Exception ignored) {}
        }
        Pattern jpZh = Pattern.compile("(?:パワー|力量)\\s*(\\d{3,5})\\s*以下");
        Matcher mj = jpZh.matcher(descLow);
        if (mj.find()) {
            try { return Double.parseDouble(mj.group(1)); } catch (Exception ignored) {}
        }
        return 0.0;
    }

    /**
     * Whether AI should Guard against an opponent's LRIG attack.
     * Skips Guard when already protected from LRIG damage (e.g. Paul Bunyan LB, LRIG Barrier, active damage block)
     * so AI NEVER throws away a precious Servant # Guard for nothing!
     */
    public static boolean shouldGuard(AiBoardSnapshot state, AiDifficulty diff) {
        if (state != null && (state.ownLrigDamageProtected || state.activeDamageBlocksThisTurn > 0)) {
            return false;
        }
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
     * On NORMAL/HARD, protects exact nextGrowEnerCost when LRIG < Lv3 unless lethal!
     */
    public static int calculateEnerReserve(AiBoardSnapshot state, AiDifficulty diff) {
        if (state == null) return 0;
        AiTurnLookahead.TurnPlan plan = AiTurnLookahead.getActivePlan(state);
        if (plan != null && plan.stance == AiTurnLookahead.StrategicStance.ALL_IN_LETHAL) {
            return 0; // Active 2-Turn Lookahead plan says push for lethal!
        }
        if (diff.useLethalAwareness && isLethalWindow(state)) {
            return 0; // All-in for lethal!
        }
        int reserve = diff.defensiveEnerReserve;
        if (diff.useGrowEnerReserve && state.ownLrigLevel < 3 && state.nextGrowEnerCost > 0) {
            reserve = Math.max(reserve, state.nextGrowEnerCost);
        }
        if (state.ownLifeCloth <= 2 && diff != AiDifficulty.EASY) {
            reserve = Math.max(reserve, 2);
        }
        if (plan != null && diff != AiDifficulty.EASY) {
            reserve = Math.max(reserve, plan.targetEnerReserve);
        }
        return reserve;
    }

    /**
     * Estimates total guaranteed Life Cloth damage AI can deal this turn
     * (open lanes + Assassin + winning Lancer + Double Crush + upright LRIG).
     */
    public static int estimateOwnPotentialDamage(AiBoardSnapshot state) {
        if (state == null) return 0;
        int dmg = 0;
        for (LaneSnapshot own : state.ownLanes) {
            if (!own.occupied || own.downed || own.cantAttack) continue;
            LaneSnapshot opp = state.getOppLane(own.pos);
            boolean blocked = (opp != null && opp.occupied);
            if (!blocked || own.hasAssassin) {
                dmg += Math.max(1, own.crushDamage);
            } else if ((own.hasLancer || own.hasSLancer) && own.power >= opp.power) {
                dmg += 1;
            } else if (own.hasOnAttackRemoval) {
                dmg += 1;
            }
        }
        if (!state.ownLrigDowned) {
            dmg += 1;
        }
        return dmg;
    }

    /**
     * Detects when opponent is close to losing (Life Cloth <= 2 and AI has real lethal/pressure).
     */
    public static boolean isLethalWindow(AiBoardSnapshot state) {
        if (state == null) return false;
        if (state.oppLifeCloth <= 0) return true;
        int potential = estimateOwnPotentialDamage(state);
        if (potential >= state.oppLifeCloth + 1) return true;
        return state.oppLifeCloth <= 2 && (state.countOwnSigni() >= 2 || state.ownLrigLevel >= 2);
    }

    /**
     * Bug 2.2 fix: decides whether AI should SKIP an optional Bet / Cost-Reduction prompt
     * (such as WX26-P1-003 Heated Headlong Rush Bet 3 Coins to reduce 1 Colorless Ener)
     * when the unreduced Ener cost is already comfortably payable (canSkip == true).
     */
    public static boolean shouldSkipOptionalCostReduction(AiBoardSnapshot state, AiPromptContext ctx, AiDifficulty diff) {
        if (ctx == null || !ctx.optional) return false;
        if (!ctx.isCostReductionPrompt) return false;
        if (state == null) return true;
        // Skip paying Bet Coins / Discard / Field cost to reduce Ener whenever we have comfortable Ener!
        int threshold = diff == AiDifficulty.HARD ? Math.max(2, state.nextGrowEnerCost + 1) : 2;
        return state.ownEnerTotal >= threshold;
    }

    /**
     * Scores an effect entry in OverlayWindowEffectReorder (higher = resolve FIRST).
     * Resolves Draw / Search / Ener Charge / Power-Up BEFORE Banish-by-power / Discard / Costs.
     */
    public static double scoreReorderEntry(String entryText) {
        if (entryText == null || entryText.isEmpty()) return 10.0;
        String t = entryText.toLowerCase();
        double s = 20.0;
        if (t.contains("draw") || t.contains("search") || t.contains("look at") || t.contains("引く")) s += 40.0;
        if (t.contains("ener charge") || t.contains("エナチャージ")) s += 35.0;
        if (t.contains("power +") || t.contains("gets +") || t.contains("パワーは＋")) s += 30.0;
        if (t.contains("power -") || t.contains("gets -") || t.contains("パワーを－")) s += 25.0;
        if (t.contains("banish") || t.contains("バニッシュ")) s += 10.0;
        if (t.contains("discard") || t.contains("捨てる")) s -= 15.0;
        return s;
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

        // Permanent game-long Emblem ARTS (Blizzard Wing, Star Dust, Riding Through the Flames,
        // One Form Divided into Many, Scissor Hands) are ALWAYS useful on Turn 1 regardless of board state!
        if (text.contains("during this game, you gain") || text.contains("for the rest of the game")
                || text.contains("このゲームの間、あなたは") || text.contains("这场游戏期间，你得到")) {
            return true;
        }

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
        if (state != null && state.deckPlaybook != null) {
            AiDeckPlaybook pb = state.deckPlaybook;
            if (pb.hasMechanic(AiDeckPlaybook.DeckMechanic.TRASH_SYNERGY)
                    && (t.contains("trash") || t.contains("トラッシュ"))) {
                score += 18.0;
            }
            if (pb.hasMechanic(AiDeckPlaybook.DeckMechanic.HAND_DISRUPTION)
                    && (t.contains("discard") || t.contains("捨て"))) {
                score += 22.0;
            }
            if (pb.hasMechanic(AiDeckPlaybook.DeckMechanic.FREEZE_CONTROL)
                    && (t.contains("freeze") || t.contains("凍結"))) {
                score += 18.0;
            }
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
