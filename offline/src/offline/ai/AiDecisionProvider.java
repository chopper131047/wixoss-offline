package offline.ai;

import open.batoru.core.gameplay.CardIndex;
import open.batoru.core.gameplay.GameConst.CardLocation;
import open.batoru.core.gameplay.GameConst.SIGNIZonePosition;
import open.batoru.core.gameplay.pickers.TargetFilter.TargetHint;
import open.batoru.data.ability.Ability;
import open.batoru.game.FieldZone;
import open.batoru.game._3d.Card3D;

import java.util.List;

/**
 * Pluggable AI decision interface.
 * Phase 2 uses HeuristicDecisionProvider (100% offline Tactical Heuristic).
 * Future Phase 3 can plug in an LlmDecisionProvider (Ollama / Gemini / OpenAI API)
 * without changing AiController, AiOverlayResolver, or AiPhaseStrategy.
 */
public interface AiDecisionProvider {

    enum FreeActionKind {
        PLAY_SIGNI,
        CAST_SPELL,
        ACTIVATE_FIELD_ABILITY,
        USE_LRIG_DECK_ABILITY,
        ATTACK_SIGNI,
        ATTACK_LRIG,
        PASS_PHASE,
        WAIT_ASYNC
    }

    final class AiFreeAction {
        public final FreeActionKind kind;
        public final String label;
        public final Card3D card3D;
        public final CardIndex cardIndex;
        public final Ability ability;
        public final SIGNIZonePosition targetLane;
        public final double heuristicScore;
        public final String effectSnippet;

        public AiFreeAction(FreeActionKind kind, String label, Card3D card3D, CardIndex cardIndex,
                            Ability ability, SIGNIZonePosition targetLane, double heuristicScore) {
            this(kind, label, card3D, cardIndex, ability, targetLane, heuristicScore, "");
        }

        public AiFreeAction(FreeActionKind kind, String label, Card3D card3D, CardIndex cardIndex,
                            Ability ability, SIGNIZonePosition targetLane, double heuristicScore,
                            String effectSnippet) {
            this.kind = kind;
            this.label = label;
            this.card3D = card3D;
            this.cardIndex = cardIndex;
            this.ability = ability;
            this.targetLane = targetLane;
            this.heuristicScore = heuristicScore;
            this.effectSnippet = effectSnippet != null ? effectSnippet : "";
        }

        public static AiFreeAction pass(String reason) {
            return new AiFreeAction(FreeActionKind.PASS_PHASE, "PASS (" + reason + ")", null, null, null, null, 0.0);
        }

        public static AiFreeAction waitAsync() {
            return new AiFreeAction(FreeActionKind.WAIT_ASYNC, "WAIT_ASYNC", null, null, null, null, 0.0);
        }

        @Override
        public String toString() {
            return kind + ": " + label + " [score=" + String.format("%.1f", heuristicScore) + "]";
        }
    }

    enum PromptKind {
        MULLIGAN,
        ENER_CHARGE,
        TARGET_CARD,
        TARGET_ZONE,
        SEARCH_DECK,
        DISCARD,
        EXCEED,
        GUARD_YES_NO,
        GUARD_COST,
        CHOICE_YES_NO,
        CHOICE_COST,
        CHOICE_MODE,
        LIFE_BURST,
        CATALOG_CRAFT,
        GENERIC
    }

    final class AiPromptContext {
        public final PromptKind kind;
        public final String title;
        public final String description;
        public final TargetHint targetHint;
        public final boolean optional;
        public final boolean isCostReductionPrompt;

        public AiPromptContext(PromptKind kind, String title, String description, TargetHint targetHint, boolean optional) {
            this(kind, title, description, targetHint, optional, false);
        }

        public AiPromptContext(PromptKind kind, String title, String description, TargetHint targetHint,
                               boolean optional, boolean isCostReductionPrompt) {
            this.kind = kind != null ? kind : PromptKind.GENERIC;
            this.title = title != null ? title : "";
            this.description = description != null ? description : "";
            this.targetHint = targetHint;
            this.optional = optional;
            this.isCostReductionPrompt = isCostReductionPrompt;
        }
    }

    final class AiCardOption {
        public final int index;
        public final Card3D card3D;
        public final CardIndex cardIndex;
        public final String name;
        public final String imageSet;
        public final String cardType;
        public final int level;
        public final double power;
        public final String primaryColor;
        public final boolean isOwnCard;
        public final CardLocation location;
        public final boolean isServant;
        public final boolean hasLifeBurst;
        public final boolean isDowned;
        public final boolean hasEnterAbility;
        public final boolean hasOnAttackAbility;
        public final boolean hasActionAbility;
        public final boolean hasLancer;
        public final boolean hasAssassin;
        public final boolean hasDoubleCrush;
        public final boolean isRise;
        public final String abilitySummary;

        public AiCardOption(int index, Card3D card3D, CardIndex cardIndex, String name, String imageSet,
                            String cardType, int level, double power, String primaryColor,
                            boolean isOwnCard, CardLocation location, boolean isServant,
                            boolean hasLifeBurst, boolean isDowned) {
            this(index, card3D, cardIndex, name, imageSet, cardType, level, power, primaryColor,
                    isOwnCard, location, isServant, hasLifeBurst, isDowned,
                    false, false, false, false, false, false, false, "");
        }

        public AiCardOption(int index, Card3D card3D, CardIndex cardIndex, String name, String imageSet,
                            String cardType, int level, double power, String primaryColor,
                            boolean isOwnCard, CardLocation location, boolean isServant,
                            boolean hasLifeBurst, boolean isDowned,
                            boolean hasEnterAbility, boolean hasOnAttackAbility, boolean hasActionAbility,
                            boolean hasLancer, boolean hasAssassin, boolean hasDoubleCrush,
                            String abilitySummary) {
            this(index, card3D, cardIndex, name, imageSet, cardType, level, power, primaryColor,
                    isOwnCard, location, isServant, hasLifeBurst, isDowned,
                    hasEnterAbility, hasOnAttackAbility, hasActionAbility,
                    hasLancer, hasAssassin, hasDoubleCrush, false, abilitySummary);
        }

        public AiCardOption(int index, Card3D card3D, CardIndex cardIndex, String name, String imageSet,
                            String cardType, int level, double power, String primaryColor,
                            boolean isOwnCard, CardLocation location, boolean isServant,
                            boolean hasLifeBurst, boolean isDowned,
                            boolean hasEnterAbility, boolean hasOnAttackAbility, boolean hasActionAbility,
                            boolean hasLancer, boolean hasAssassin, boolean hasDoubleCrush,
                            boolean isRise, String abilitySummary) {
            this.index = index;
            this.card3D = card3D;
            this.cardIndex = cardIndex;
            this.name = name != null ? name : "";
            this.imageSet = imageSet != null ? imageSet : "";
            this.cardType = cardType != null ? cardType : "";
            this.level = level;
            this.power = power;
            this.primaryColor = primaryColor != null ? primaryColor : "COLORLESS";
            this.isOwnCard = isOwnCard;
            this.location = location;
            this.isServant = isServant;
            this.hasLifeBurst = hasLifeBurst;
            this.isDowned = isDowned;
            this.hasEnterAbility = hasEnterAbility;
            this.hasOnAttackAbility = hasOnAttackAbility;
            this.hasActionAbility = hasActionAbility;
            this.hasLancer = hasLancer;
            this.hasAssassin = hasAssassin;
            this.hasDoubleCrush = hasDoubleCrush;
            this.isRise = isRise;
            this.abilitySummary = abilitySummary != null ? abilitySummary : "";
        }
    }

    final class AiZoneOption {
        public final int index;
        public final FieldZone zone;
        public final SIGNIZonePosition position;
        public final boolean isOwnZone;
        public final boolean isOccupied;
        public final double currentSigniPower;
        public final boolean oppLaneOccupied;
        public final double oppLanePower;

        public AiZoneOption(int index, FieldZone zone, SIGNIZonePosition position, boolean isOwnZone,
                            boolean isOccupied, double currentSigniPower,
                            boolean oppLaneOccupied, double oppLanePower) {
            this.index = index;
            this.zone = zone;
            this.position = position;
            this.isOwnZone = isOwnZone;
            this.isOccupied = isOccupied;
            this.currentSigniPower = currentSigniPower;
            this.oppLaneOccupied = oppLaneOccupied;
            this.oppLanePower = oppLanePower;
        }
    }

    /** True when this provider uses an LLM that can evaluate unclassified/novel card text directly. */
    default boolean isLlmHybridMode() {
        return false;
    }

    /** True while an async LLM request is in-flight (prevents false stall diagnostics). */
    default boolean isWaitingAsync() {
        return false;
    }

    /** Choose the best free action in Main / Attack / Cut-In Phase (or PASS_PHASE / WAIT_ASYNC). */
    AiFreeAction chooseFreeAction(AiStateSerializer.AiBoardSnapshot state, List<AiFreeAction> legalActions);

    /**
     * Choose between minPicks and maxPicks indices from the validated card options.
     * May return null when an async LLM decision is still in-flight (caller retries next tick).
     */
    List<Integer> chooseCardIndices(AiStateSerializer.AiBoardSnapshot state, AiPromptContext ctx,
                                    List<AiCardOption> candidates, int minPicks, int maxPicks);

    /** Choose between minPicks and maxPicks indices from the validated zone options. */
    List<Integer> chooseZoneIndices(AiStateSerializer.AiBoardSnapshot state, AiPromptContext ctx,
                                    List<AiZoneOption> candidates, int minPicks, int maxPicks);

    /** Choose Yes (true) or No (false) for confirmation / Guard / ability prompts. */
    boolean chooseYesNo(AiStateSerializer.AiBoardSnapshot state, AiPromptContext ctx);

    /**
     * Async-capable Yes/No choice. Returns null while waiting for an in-flight LLM call;
     * defaults to synchronous chooseYesNo(state, ctx).
     */
    default Boolean chooseYesNoAsync(AiStateSerializer.AiBoardSnapshot state, AiPromptContext ctx) {
        return chooseYesNo(state, ctx);
    }

    /**
     * Choose mode indices (from enabledModes) between minPicks and maxPicks.
     * May return null when an async LLM decision is still in-flight.
     */
    List<Integer> chooseModeIndices(AiStateSerializer.AiBoardSnapshot state, AiPromptContext ctx,
                                    List<String> enabledModes, int minPicks, int maxPicks);

    /** Choose a payable cost ID from payableCostIds, or -1 to skip if canSkip is true. */
    int chooseCostIndex(AiStateSerializer.AiBoardSnapshot state, AiPromptContext ctx,
                        List<Integer> payableCostIds, boolean canSkip);

    final class AiCatalogOption {
        public final int index;
        public final String imageSet;
        public final String name;
        public final String description;
        public final int level;
        public final double power;

        public AiCatalogOption(int index, String imageSet, String name, String description, int level, double power) {
            this.index = index;
            this.imageSet = imageSet != null ? imageSet : "";
            this.name = name != null ? name : "";
            this.description = description != null ? description : "";
            this.level = level;
            this.power = power;
        }
    }

    /** Choose minPicks indices from a card catalog list (e.g., Mel Craft Acce). */
    List<Integer> chooseCatalogIndices(AiStateSerializer.AiBoardSnapshot state, AiPromptContext ctx,
                                       List<String> imageSets, int minPicks);

    /**
     * Rich catalog selection with full card metadata (name, description, level, power).
     * Defaults to delegating to chooseCatalogIndices for backward compatibility.
     */
    default List<Integer> chooseCatalogOptions(AiStateSerializer.AiBoardSnapshot state, AiPromptContext ctx,
                                               List<AiCatalogOption> options, int minPicks) {
        List<String> sets = new java.util.ArrayList<>(options != null ? options.size() : 0);
        if (options != null) {
            for (AiCatalogOption o : options) {
                sets.add(o != null ? o.imageSet : "");
            }
        }
        return chooseCatalogIndices(state, ctx, sets, minPicks);
    }
}
