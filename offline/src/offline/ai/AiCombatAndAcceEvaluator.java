package offline.ai;

import offline.ai.AiDecisionProvider.AiCatalogOption;
import offline.ai.AiDecisionProvider.AiPromptContext;
import offline.ai.AiStateSerializer.AiBoardSnapshot;
import offline.ai.AiStateSerializer.LaneSnapshot;
import offline.ai.AiStateSerializer.PendingAttachTarget;
import open.batoru.core.gameplay.GameConst.GamePhase;
import open.batoru.core.gameplay.GameConst.SIGNIZonePosition;
import open.batoru.data.CardConst.CardColor;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Combat threat estimation, Life Cloth lethal/damage math, Acce/Catalog scoring,
 * and board-context ability usefulness heuristics used by {@link AiBoardEvaluator}.
 */
public final class AiCombatAndAcceEvaluator {

    private static final Pattern POWER_OR_LESS = Pattern.compile("power\\s+(\\d+)\\s+or\\s+less");
    private static final Pattern POWER_OR_MORE = Pattern.compile("power\\s+(\\d+)\\s+or\\s+more");
    private static final Pattern JP_ZH_POWER_OR_LESS = Pattern.compile("(?:パワー|力量)\\s*(\\d{3,5})\\s*以下");

    private AiCombatAndAcceEvaluator() {}

    // ==================== Catalog & Acce Scoring ====================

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

    static boolean hasAcceSynergy(String name, String desc) {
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

    static boolean hasAnyOppSigniAtOrBelow(AiBoardSnapshot state, double maxPower) {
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

    // ==================== Combat, Threat & Resource Math ====================

    /**
     * Parses "power N or less" / "パワーN以下" / "力量N以下" cap from a lowercase ability description.
     */
    public static double parsePowerOrLess(String descLow) {
        if (descLow == null || descLow.isEmpty()) return 0.0;
        Matcher m = POWER_OR_LESS.matcher(descLow);
        if (m.find()) {
            try { return Double.parseDouble(m.group(1)); } catch (Exception ignored) {}
        }
        Matcher mj = JP_ZH_POWER_OR_LESS.matcher(descLow);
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

    // ==================== Ability Usefulness, Mode & Reorder Scoring ====================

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
        // Strip leading ability type/limit markers such as @A, @E, @U, @C, $T1, $T2, @0, colons, spaces
        boolean changed = true;
        while (changed && !s.isEmpty()) {
            changed = false;
            if (s.startsWith("@A") || s.startsWith("@E") || s.startsWith("@U")
                    || s.startsWith("@C") || s.startsWith("@0")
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

        boolean defending = state != null && (!state.ownTurn || state.phase == GamePhase.ATTACK_DEF);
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
}
