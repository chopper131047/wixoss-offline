package offline.ai;

import offline.ai.AiStateSerializer.AiBoardSnapshot;
import offline.common.OfflineConfig;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;

/**
 * Default Phase 2 Tactical Heuristic implementation of AiDecisionProvider.
 * Also serves as the deterministic fallback for a future LlmDecisionProvider.
 */
public final class HeuristicDecisionProvider implements AiDecisionProvider {

    private final AiDifficulty difficulty;
    private final Random rng;

    public HeuristicDecisionProvider(AiDifficulty difficulty) {
        this(difficulty, new Random());
    }

    public HeuristicDecisionProvider(AiDifficulty difficulty, Random rng) {
        this.difficulty = difficulty != null ? difficulty : AiDifficulty.NORMAL;
        this.rng = rng != null ? rng : new Random();
    }

    public AiDifficulty getDifficulty() {
        return difficulty;
    }

    @Override
    public AiFreeAction chooseFreeAction(AiBoardSnapshot state, List<AiFreeAction> legalActions) {
        if (legalActions == null || legalActions.isEmpty()) {
            return AiFreeAction.pass("no legal actions");
        }
        AiFreeAction best = null;
        double bestScore = Double.NEGATIVE_INFINITY;
        List<ScoredIndex> scoredActions = new ArrayList<>(legalActions.size());
        for (int i = 0; i < legalActions.size(); i++) {
            AiFreeAction act = legalActions.get(i);
            double s = act.heuristicScore + noise(25.0);
            scoredActions.add(new ScoredIndex(i, s));
            if (s > bestScore) {
                bestScore = s;
                best = act;
            }
        }
        if (best != null && legalActions.size() > 1) {
            logWhyFreeActions(state, legalActions, scoredActions, best);
        }
        return best != null ? best : AiFreeAction.pass("fallback");
    }

    @Override
    public List<Integer> chooseCardIndices(AiBoardSnapshot state, AiPromptContext ctx,
                                           List<AiCardOption> candidates, int minPicks, int maxPicks) {
        List<Integer> result = new ArrayList<>();
        if (candidates == null || candidates.isEmpty() || maxPicks <= 0) return result;

        int effMin = Math.max(0, Math.min(minPicks, candidates.size()));
        int effMax = Math.max(effMin, Math.min(maxPicks, candidates.size()));
        if (ctx.kind == PromptKind.ENER_CHARGE) {
            effMax = Math.min(effMax, 1);
        }
        // When optionally pulling cards from own Ener Zone to Hand (e.g. High-Speed Takeoff),
        // preserve at least 2 Ener (or nextGrowEnerCost) so AI doesn't starve itself of Ener!
        if (effMin == 0 && state != null && ctx.targetHint == open.batoru.core.gameplay.pickers.TargetFilter.TargetHint.HAND
                && candidates.get(0).isOwnCard
                && candidates.get(0).location == open.batoru.core.gameplay.GameConst.CardLocation.ENER) {
            int keepEner = Math.max(2, state.nextGrowEnerCost);
            int maxSafePull = (state.ownHandCount <= 1) ? effMax : Math.max(1, state.ownEnerTotal - keepEner);
            effMax = Math.min(effMax, maxSafePull);
        }
        // Prevent infinite optional repeat-MOVE loops (e.g. ActionExchange with min=0)
        if (effMin == 0 && state != null && ctx.targetHint == open.batoru.core.gameplay.pickers.TargetFilter.TargetHint.MOVE) {
            if (AiStateSerializer.wasMoveZoneSkippedThisTurn(state.turnCount)
                    || AiStateSerializer.getMoveTargetPicksThisTurn(state.turnCount) >= 2) {
                logWhy("CardPicker (" + ctx.kind + ", hint=MOVE): stopped optional repeat move loop");
                return result;
            }
        }
        // During Guard step: Guard when vulnerable, SKIP Guard when already protected from LRIG damage!
        if ((state != null && state.guardStep) || ctx.kind == PromptKind.GUARD_YES_NO) {
            if (AiBoardEvaluator.shouldGuard(state, difficulty)) {
                effMin = Math.max(effMin, Math.min(1, effMax));
            } else if (effMin == 0) {
                logWhy("CardPicker (" + ctx.kind + "): skipped Guard (protected or non-lethal)");
                return result; // Protected (Paul Bunyan LB / LRIG Barrier / Damage Block) -> keep Servant #!
            }
        }

        // Iterative distinct-power selection for putting Trash SIGNI under our SIGNI (e.g. WX26-P1-105 Code Eat Sesame Oil):
        // Pick #1 matches the facing opponent SIGNI power; Pick #2 covers a SECOND DISTINCT opponent SIGNI power!
        boolean isTrashUnderPick = effMax >= 1 && !candidates.isEmpty()
                && candidates.get(0).isOwnCard
                && candidates.get(0).location == open.batoru.core.gameplay.GameConst.CardLocation.TRASH
                && (ctx.targetHint == open.batoru.core.gameplay.pickers.TargetFilter.TargetHint.UNDER
                || (ctx.description != null && (ctx.description.toLowerCase().contains("under this signi")
                || ctx.description.contains("の下に置") || ctx.description.contains("下面"))));
        if (isTrashUnderPick) {
            Set<Integer> pickedPowers = new HashSet<>();
            Set<Integer> pickedIndices = new HashSet<>();
            while (result.size() < effMax) {
                AiCardOption bestOpt = null;
                double bestScore = Double.NEGATIVE_INFINITY;
                for (AiCardOption c : candidates) {
                    if (pickedIndices.contains(c.index)) continue;
                    double s = AiBoardEvaluator.scoreTrashUnderCard(state, c, pickedPowers) + noise(4.0);
                    if (s > bestScore) {
                        bestScore = s;
                        bestOpt = c;
                    }
                }
                if (bestOpt == null) break;
                if (result.size() < effMin || bestScore > 5.0) {
                    result.add(bestOpt.index);
                    pickedIndices.add(bestOpt.index);
                    pickedPowers.add((int) Math.round(bestOpt.power));
                } else {
                    break;
                }
            }
            logWhy("TrashUnder (" + ctx.kind + "): picked " + formatCardSelections(candidates, result));
            return result;
        }

        boolean isHandCycle = ((ctx.targetHint == open.batoru.core.gameplay.pickers.TargetFilter.TargetHint.BOTTOM
                || ctx.targetHint == open.batoru.core.gameplay.pickers.TargetFilter.TargetHint.TOP)
                && !candidates.isEmpty()
                && candidates.get(0).location == open.batoru.core.gameplay.GameConst.CardLocation.HAND);
        String ctxDescLow = ctx.description != null ? ctx.description.toLowerCase() : "";
        boolean isRummageDiscard = (ctx.kind == PromptKind.DISCARD && effMin == 0
                && (ctxDescLow.contains("draw") || ctxDescLow.contains("引く") || ctxDescLow.contains("抽")));
        double jitter = (isHandCycle || isRummageDiscard) ? 3.0 : 15.0;

        List<ScoredIndex> scored = new ArrayList<>(candidates.size());
        for (AiCardOption c : candidates) {
            double s = scoreCardOption(state, ctx, c, isRummageDiscard);
            scored.add(new ScoredIndex(c.index, s + noise(jitter)));
        }
        scored.sort(Comparator.comparingDouble((ScoredIndex si) -> si.score).reversed());

        for (ScoredIndex si : scored) {
            if (result.size() >= effMax) break;
            if (result.size() < effMin) {
                result.add(si.index);
            } else {
                // Optional additional picks: only pick if score is strictly positive
                double threshold = (ctx.kind == PromptKind.MULLIGAN) ? 10.0 : 5.0;
                if (si.score > threshold) {
                    result.add(si.index);
                }
            }
        }
        if (ctx.targetHint == open.batoru.core.gameplay.pickers.TargetFilter.TargetHint.MOVE
                && state != null && !result.isEmpty()) {
            AiStateSerializer.recordMoveTargetPick(state.turnCount);
        }
        logWhyCardPicks(ctx, candidates, scored, result);
        return result;
    }

    @Override
    public List<Integer> chooseZoneIndices(AiBoardSnapshot state, AiPromptContext ctx,
                                           List<AiZoneOption> candidates, int minPicks, int maxPicks) {
        List<Integer> result = new ArrayList<>();
        if (candidates == null || candidates.isEmpty() || maxPicks <= 0) return result;

        int effMin = Math.max(0, Math.min(minPicks, candidates.size()));
        int effMax = Math.max(effMin, Math.min(maxPicks, candidates.size()));
        if (ctx.kind == PromptKind.ENER_CHARGE) {
            effMax = Math.min(effMax, 1);
        }

        List<ScoredIndex> scored = new ArrayList<>(candidates.size());
        for (AiZoneOption z : candidates) {
            scored.add(new ScoredIndex(z.index, AiBoardEvaluator.scoreZoneOption(state, z) + noise(10.0)));
        }
        scored.sort(Comparator.comparingDouble((ScoredIndex si) -> si.score).reversed());

        for (int i = 0; i < scored.size() && result.size() < effMax; i++) {
            if (result.size() < effMin || scored.get(i).score > 15.0) {
                result.add(scored.get(i).index);
            }
        }
        if (result.isEmpty() && state != null && effMax > 0) {
            if (AiStateSerializer.getMoveTargetPicksThisTurn(state.turnCount) > 0 && !candidates.get(0).isOwnZone) {
                result.add(scored.get(0).index);
            } else {
                AiStateSerializer.recordMoveZoneSkipped(state.turnCount);
            }
        }
        if (candidates.size() > 1) {
            logWhyZonePicks(ctx, candidates, scored, result);
        }
        return result;
    }

    @Override
    public boolean chooseYesNo(AiBoardSnapshot state, AiPromptContext ctx) {
        if (ctx.kind == PromptKind.GUARD_YES_NO || (state != null && state.guardStep)) {
            boolean guard = AiBoardEvaluator.shouldGuard(state, difficulty);
            logWhyYesNo(ctx, guard, guard ? "guard-needed" : "guard-skipped");
            return guard;
        }
        String titleLow = ctx.title != null ? ctx.title.toLowerCase() : "";
        String descLow = ctx.description != null ? ctx.description.toLowerCase() : "";
        // Warn confirmation about skipping Grow or wasted effect -> say NO
        if (titleLow.contains("warn") || descLow.contains("skip") || descLow.contains("will be wasted")) {
            logWhyYesNo(ctx, false, "warn-skip");
            return false;
        }
        // Bug 2.2 fix: decline optional Bet / cost-reduction Yes/No when unreduced Ener is already payable
        if (AiBoardEvaluator.shouldSkipOptionalCostReduction(state, ctx, difficulty)) {
            logWhyYesNo(ctx, false, "skip-cost-reduction");
            return false;
        }
        // Skip optional removal-only Enter/Auto costs (e.g. WX26-P1-075 Billy the Kid @E [Discard 1 Valor]: Banish <=5000)
        // when opponent has ZERO valid matching SIGNI on the field -> never discard / pay cost for nothing!
        if (state != null && !descLow.isEmpty()) {
            boolean mentionsBanishOpp = (descLow.contains("banish") || descLow.contains("バニッシュ") || descLow.contains("破坏"))
                    && (descLow.contains("opponent") || descLow.contains("対戦相手") || descLow.contains("对手"));
            boolean hasNonRemovalUpside = descLow.contains("draw") || descLow.contains("search")
                    || descLow.contains("ener charge") || descLow.contains("to your hand")
                    || descLow.contains("life cloth") || descLow.contains("引く") || descLow.contains("エナチャージ");
            if (mentionsBanishOpp && !hasNonRemovalUpside) {
                if (state.countOppSigni() == 0) {
                    logWhyYesNo(ctx, false, "no-opp-removal-target");
                    return false;
                }
                double cap = AiBoardEvaluator.parsePowerOrLess(descLow);
                if (cap > 0) {
                    boolean anyMatch = false;
                    for (AiStateSerializer.LaneSnapshot l : state.oppLanes) {
                        if (l.occupied && l.power <= cap) {
                            anyMatch = true;
                            break;
                        }
                    }
                    if (!anyMatch) {
                        logWhyYesNo(ctx, false, "no-opp-target<=cap(" + (int) cap + ")");
                        return false;
                    }
                }
            }
        }
        // Skip optional combat-only keyword buffs (e.g. Lancer on WX26-P1-099) on Turn 1 going first (no attack phase!)
        // or when opponent has no SIGNI matching the Lancer power cap
        if (state != null && !descLow.isEmpty()) {
            boolean combatOnlyBuff = (descLow.contains("lancer") || descLow.contains("assassin") || descLow.contains("double crush"))
                    && !descLow.contains("draw") && !descLow.contains("ener charge")
                    && !descLow.contains("to your hand") && !descLow.contains("banish");
            if (combatOnlyBuff) {
                if (state.turnCount <= 1 && state.ownTurn) {
                    logWhyYesNo(ctx, false, "t1-no-attack-phase");
                    return false;
                }
                if (descLow.contains("lancer") || descLow.contains("ランサー")) {
                    if (state.countOppSigni() == 0) {
                        logWhyYesNo(ctx, false, "lancer-no-opp-signi");
                        return false;
                    }
                    double cap = AiAbilityClassifier.parseLancerPowerCap(descLow);
                    if (cap > 0) {
                        boolean anyMatch = false;
                        for (AiStateSerializer.LaneSnapshot l : state.oppLanes) {
                            if (l.occupied && l.power <= cap) {
                                anyMatch = true;
                                break;
                            }
                        }
                        if (!anyMatch) {
                            logWhyYesNo(ctx, false, "lancer-no-target<=cap(" + (int) cap + ")");
                            return false;
                        }
                    }
                }
            }
        }
        // Default: activate beneficial optional effects
        logWhyYesNo(ctx, true, "beneficial-optional");
        return true;
    }

    @Override
    public List<Integer> chooseModeIndices(AiBoardSnapshot state, AiPromptContext ctx,
                                           List<String> enabledModes, int minPicks, int maxPicks) {
        List<Integer> picks = new ArrayList<>();
        if (enabledModes == null || enabledModes.isEmpty()) return picks;

        int effMin = Math.max(0, Math.min(minPicks, enabledModes.size()));
        int effMax = Math.max(effMin, Math.min(maxPicks, enabledModes.size()));
        if (effMax == 0) return picks;

        List<ScoredIndex> scored = new ArrayList<>(enabledModes.size());
        for (int i = 0; i < enabledModes.size(); i++) {
            double s = AiBoardEvaluator.scoreModeChoice(state, enabledModes.get(i)) + noise(10.0);
            scored.add(new ScoredIndex(i, s));
        }
        scored.sort(Comparator.comparingDouble((ScoredIndex si) -> si.score).reversed());

        for (ScoredIndex si : scored) {
            if (picks.size() >= effMax) break;
            if (picks.size() < effMin || si.score > 5.0) {
                picks.add(si.index);
            }
        }
        return picks;
    }

    @Override
    public int chooseCostIndex(AiBoardSnapshot state, AiPromptContext ctx,
                               List<Integer> payableCostIds, boolean canSkip) {
        if (payableCostIds == null || payableCostIds.isEmpty()) return -1;
        if (ctx.kind == PromptKind.GUARD_COST || (state != null && state.guardStep)) {
            if (canSkip && !AiBoardEvaluator.shouldGuard(state, difficulty)) {
                return -1;
            }
        }
        // Bug 2.2 fix: skip optional Bet / cost-reduction cost when full Ener cost is already affordable!
        if (canSkip && AiBoardEvaluator.shouldSkipOptionalCostReduction(state, ctx, difficulty)) {
            return -1;
        }
        // Pick first payable cost (usually cheapest / primary cost option)
        return payableCostIds.get(0);
    }

    @Override
    public List<Integer> chooseCatalogOptions(AiBoardSnapshot state, AiPromptContext ctx,
                                              List<AiCatalogOption> options, int minPicks) {
        List<Integer> picks = new ArrayList<>();
        if (options == null || options.isEmpty()) return picks;
        int count = Math.max(1, Math.min(minPicks, options.size()));

        List<ScoredIndex> scored = new ArrayList<>(options.size());
        for (int i = 0; i < options.size(); i++) {
            double s = AiBoardEvaluator.scoreCatalogOption(state, ctx, options.get(i)) + noise(22.0);
            scored.add(new ScoredIndex(i, s));
        }
        scored.sort((a, b) -> Double.compare(b.score, a.score));
        for (int i = 0; i < count && i < scored.size(); i++) {
            picks.add(scored.get(i).index);
        }
        return picks;
    }

    @Override
    public List<Integer> chooseCatalogIndices(AiBoardSnapshot state, AiPromptContext ctx,
                                              List<String> imageSets, int minPicks) {
        List<Integer> picks = new ArrayList<>();
        if (imageSets == null || imageSets.isEmpty()) return picks;
        int count = Math.max(1, Math.min(minPicks, imageSets.size()));
        int start = (difficulty == AiDifficulty.EASY && imageSets.size() > count)
                ? rng.nextInt(imageSets.size() - count + 1) : 0;
        for (int i = 0; i < count; i++) {
            picks.add((start + i) % imageSets.size());
        }
        return picks;
    }

    private double noise(double scale) {
        if (difficulty.noiseAmplitude <= 0.0) return 0.0;
        return (rng.nextDouble() * 2.0 - 1.0) * scale * difficulty.noiseAmplitude;
    }

    private static void logWhy(String msg) {
        if (OfflineConfig.isAiVerboseLog()) {
            System.out.println("[AI-WHY] " + msg);
        }
    }

    private static void logWhyFreeActions(AiBoardSnapshot state, List<AiFreeAction> legal,
                                          List<ScoredIndex> scored, AiFreeAction chosen) {
        if (!OfflineConfig.isAiVerboseLog() || legal.size() <= 1) return;
        List<ScoredIndex> sorted = new ArrayList<>(scored);
        sorted.sort(Comparator.comparingDouble((ScoredIndex si) -> si.score).reversed());
        StringBuilder sb = new StringBuilder();
        sb.append("FreeAction (").append(state != null ? state.phase : "?").append("): ");
        int limit = Math.min(3, sorted.size());
        for (int i = 0; i < limit; i++) {
            if (i > 0) sb.append(" | ");
            ScoredIndex si = sorted.get(i);
            AiFreeAction act = legal.get(si.index);
            String label = act.label != null && !act.label.isEmpty() ? act.label : act.kind.name();
            sb.append("[").append(i + 1).append("] ").append(label)
                    .append(" (").append(String.format(java.util.Locale.ROOT, "%.1f", si.score)).append(")");
            if (act == chosen) sb.append("*");
        }
        System.out.println("[AI-WHY] " + sb);
    }

    private static void logWhyCardPicks(AiPromptContext ctx, List<AiCardOption> candidates,
                                        List<ScoredIndex> sorted, List<Integer> chosen) {
        if (!OfflineConfig.isAiVerboseLog() || candidates.isEmpty()) return;
        Set<Integer> pickedSet = new HashSet<>(chosen);
        StringBuilder sb = new StringBuilder();
        sb.append("CardPicker (").append(ctx != null ? ctx.kind : "CARD");
        if (ctx != null && ctx.targetHint != null) sb.append(", hint=").append(ctx.targetHint);
        sb.append("): ");
        int limit = Math.min(4, sorted.size());
        for (int i = 0; i < limit; i++) {
            if (i > 0) sb.append(" | ");
            ScoredIndex si = sorted.get(i);
            AiCardOption c = findOptionByIndex(candidates, si.index);
            String name = (c != null && c.name != null && !c.name.isEmpty()) ? c.name : ("#" + si.index);
            String loc = (c != null && c.location != null) ? (" " + c.location.name()) : "";
            sb.append("[").append(name).append(loc).append("=")
                    .append(String.format(java.util.Locale.ROOT, "%.1f", si.score))
                    .append(pickedSet.contains(si.index) ? "*" : "").append("]");
        }
        System.out.println("[AI-WHY] " + sb);
    }

    private static void logWhyZonePicks(AiPromptContext ctx, List<AiZoneOption> candidates,
                                        List<ScoredIndex> sorted, List<Integer> chosen) {
        if (!OfflineConfig.isAiVerboseLog() || candidates.isEmpty()) return;
        Set<Integer> pickedSet = new HashSet<>(chosen);
        StringBuilder sb = new StringBuilder();
        sb.append("ZonePicker (").append(ctx != null ? ctx.kind : "ZONE").append("): ");
        int limit = Math.min(3, sorted.size());
        for (int i = 0; i < limit; i++) {
            if (i > 0) sb.append(" | ");
            ScoredIndex si = sorted.get(i);
            AiZoneOption z = (si.index >= 0 && si.index < candidates.size()) ? candidates.get(si.index) : null;
            String label = (z != null && z.position != null) ? z.position.name() : ("#" + si.index);
            sb.append("[").append(label).append("=")
                    .append(String.format(java.util.Locale.ROOT, "%.1f", si.score))
                    .append(pickedSet.contains(si.index) ? "*" : "").append("]");
        }
        System.out.println("[AI-WHY] " + sb);
    }

    private static void logWhyYesNo(AiPromptContext ctx, boolean yes, String reason) {
        if (!OfflineConfig.isAiVerboseLog()) return;
        String title = (ctx != null && ctx.title != null) ? ctx.title.replaceAll("\\s+", " ").trim() : "";
        if (title.length() > 40) title = title.substring(0, 40) + "...";
        System.out.println("[AI-WHY] YesNo (" + (ctx != null ? ctx.kind : "CHOICE")
                + (title.isEmpty() ? "" : ", \"" + title + "\"") + ") -> " + (yes ? "YES" : "NO")
                + " [" + reason + "]");
    }

    private static AiCardOption findOptionByIndex(List<AiCardOption> candidates, int idx) {
        for (AiCardOption c : candidates) {
            if (c.index == idx) return c;
        }
        return null;
    }

    private static String formatCardSelections(List<AiCardOption> candidates, List<Integer> chosen) {
        if (chosen == null || chosen.isEmpty()) return "[]";
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < chosen.size(); i++) {
            if (i > 0) sb.append(", ");
            AiCardOption c = findOptionByIndex(candidates, chosen.get(i));
            sb.append(c != null && c.name != null && !c.name.isEmpty() ? c.name : ("#" + chosen.get(i)));
        }
        return sb.append("]").toString();
    }

    /** Shared heuristic card scorer used by both HeuristicDecisionProvider and LLM Overlay prompts. */
    public static double scoreCardOption(AiBoardSnapshot state, AiPromptContext ctx, AiCardOption c) {
        String ctxDescLow = (ctx != null && ctx.description != null) ? ctx.description.toLowerCase() : "";
        boolean isRummageDiscard = (ctx != null && ctx.kind == PromptKind.DISCARD
                && (ctxDescLow.contains("draw") || ctxDescLow.contains("引く") || ctxDescLow.contains("抽")));
        return scoreCardOption(state, ctx, c, isRummageDiscard);
    }

    public static double scoreCardOption(AiBoardSnapshot state, AiPromptContext ctx, AiCardOption c, boolean isRummageDiscard) {
        if (ctx == null || c == null) return 0.0;
        switch (ctx.kind) {
            case MULLIGAN:
                return AiBoardEvaluator.scoreMulliganReturn(state, c);
            case ENER_CHARGE:
                return AiBoardEvaluator.scoreEnerCharge(state, c);
            case DISCARD:
                return isRummageDiscard
                        ? AiBoardEvaluator.scoreHandCycleReturn(state, c)
                        : AiBoardEvaluator.scoreDiscard(state, c);
            default:
                return AiBoardEvaluator.scoreTargetCard(state, ctx, c, ctx.targetHint);
        }
    }

    private static final class ScoredIndex {
        final int index;
        final double score;

        ScoredIndex(int index, double score) {
            this.index = index;
            this.score = score;
        }
    }
}
