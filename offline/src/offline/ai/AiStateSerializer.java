package offline.ai;

import offline.ai.AiAbilityClassifier.AbilityProfile;
import offline.ai.AiDecisionProvider.AiCardOption;
import offline.common.JsonUtil;
import offline.common.OfflineConfig;
import offline.server.DeckFileLoader;
import open.batoru.catalog.description.DescriptionParser;
import open.batoru.core.Deck.DeckType;
import open.batoru.core.Game;
import open.batoru.core.Game.GamePlayerRole;
import open.batoru.core.gameplay.CardIndex;
import open.batoru.core.gameplay.GameConst.AttackModifierFlag;
import open.batoru.core.gameplay.GameConst.CardLocation;
import open.batoru.core.gameplay.GameConst.CardStateFlag;
import open.batoru.core.gameplay.GameConst.GameEventId;
import open.batoru.core.gameplay.GameConst.GamePhase;
import open.batoru.core.gameplay.GameConst.SIGNIZonePosition;
import open.batoru.core.gameplay.GameRules;
import open.batoru.core.gameplay.actions.ActionManualGrow;
import open.batoru.core.gameplay.actions.override.OverrideAction;
import open.batoru.core.gameplay.actions.override.OverrideResult;
import open.batoru.core.gameplay.rulechecks.RuleCheck.RuleCheckState;
import open.batoru.core.gameplay.rulechecks.card.CardRuleCheckRegistry.CardRuleCheckType;
import open.batoru.core.gameplay.rulechecks.player.PlayerRuleCheckRegistry.PlayerRuleCheckType;
import open.batoru.data.Card;
import open.batoru.data.CardConst.CardColor;
import open.batoru.data.CardConst.CardType;
import open.batoru.data.CardLoader;
import open.batoru.data.ability.ARTSAbility;
import open.batoru.data.ability.Ability;
import open.batoru.data.ability.AbilityCostList;
import open.batoru.data.ability.ActionAbility;
import open.batoru.data.ability.AutoAbility;
import open.batoru.data.ability.CardAbilities;
import open.batoru.data.ability.EnterAbility;
import open.batoru.data.ability.cost.AbilityCost;
import open.batoru.data.ability.cost.EnerCost;
import open.batoru.data.ability.events.EventDamage;
import open.batoru.data.ability.stock.StockAbility;
import open.batoru.data.ability.stock.StockAbilityAssassin;
import open.batoru.data.ability.stock.StockAbilityDoubleCrush;
import open.batoru.data.ability.stock.StockAbilityLancer;
import open.batoru.data.ability.stock.StockAbilitySLancer;
import open.batoru.data.ability.stock.StockAbilityTripleCrush;
import open.batoru.data.ability.stock.StockPlayerAbilityLRIGBarrier;
import open.batoru.game.GameField;
import open.batoru.game.PlayerField;
import open.batoru.game.ZoneSIGNI;
import open.batoru.game._3d.Card3D;
import open.batoru.ui.UI;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Captures a clean, immutable snapshot of the live Open!batoru board state.
 * Used directly by HeuristicDecisionProvider and also serializable to compact JSON
 * for future LLM integration (Phase 3).
 */
public final class AiStateSerializer {

    // Per-turn Defense Step tracking (prevents double-targeting disabled attackers & spamming 3 ARTS in 1 turn)
    private static int trackedDefenseTurn = -1;
    private static final Set<Integer> neutralizedOppCardIdsThisTurn = new HashSet<>();
    private static final Set<SIGNIZonePosition> lockedOppSigniZonesThisTurn = new HashSet<>();
    private static int activeDamageBlocksThisTurn = 0;
    private static int defenseArtsUsedThisTurn = 0;
    private static int moveTargetPicksThisTurn = 0;
    private static boolean moveZoneSkippedThisTurn = false;

    // Recently entered own SIGNI lane (so Enter abilities like WX26-P1-105 Code Eat Sesame Oil know
    // which exact lane they just landed in and match Trash card powers against the facing opponent SIGNI!)
    private static int lastEnteredOwnSigniTurn = -1;
    private static SIGNIZonePosition lastEnteredOwnSigniPos = null;
    private static String lastEnteredOwnSigniName = "";

    // Pending Acce/Accessory attach target tracking (remembers which own SIGNI was just targeted in step 1
    // so step 2 — CardCatalog or SearchDeck — picks the optimal Acce for THAT exact SIGNI & lane!)
    public static final class PendingAttachTarget {
        public final int turnNumber;
        public final SIGNIZonePosition lanePos;
        public final String name;
        public final int level;
        public final double power;
        public final boolean downed;
        public final String summary;

        public PendingAttachTarget(int turnNumber, SIGNIZonePosition lanePos, String name,
                                   int level, double power, boolean downed, String summary) {
            this.turnNumber = turnNumber;
            this.lanePos = lanePos;
            this.name = name != null ? name : "";
            this.level = level;
            this.power = power;
            this.downed = downed;
            this.summary = summary != null ? summary : "";
        }
    }

    private static PendingAttachTarget pendingAttachTarget = null;

    // Fair Deck Blueprint & Active Deck Playbook (loaded once per match from own decklist file — NEVER reads hidden main deck order!)
    private static volatile boolean deckBlueprintAttempted = false;
    private static volatile String cachedDeckBlueprintSummary = "";
    private static volatile boolean deckPlaybookAttempted = false;
    private static volatile AiDeckPlaybook activeDeckPlaybook = null;

    public static final class LrigDeckArtsInfo {
        public final String name;
        public final String type;
        public final int enerCost;
        public final boolean isDefenseArts;
        public final String compactLabel;

        public LrigDeckArtsInfo(String name, String type, int enerCost, boolean isDefenseArts, String compactLabel) {
            this.name = name != null ? name : "";
            this.type = type != null ? type : "ARTS";
            this.enerCost = Math.max(0, enerCost);
            this.isDefenseArts = isDefenseArts;
            this.compactLabel = compactLabel != null ? compactLabel : this.name;
        }
    }

    public static synchronized void resetDeckBlueprintCache() {
        deckBlueprintAttempted = false;
        cachedDeckBlueprintSummary = "";
        deckPlaybookAttempted = false;
        activeDeckPlaybook = null;
    }

    public static synchronized void setActiveDeckPlaybook(AiDeckPlaybook playbook) {
        activeDeckPlaybook = playbook;
        deckPlaybookAttempted = true;
    }

    public static AiDeckPlaybook getActiveDeckPlaybook() {
        if (!deckPlaybookAttempted) {
            synchronized (AiStateSerializer.class) {
                if (!deckPlaybookAttempted) {
                    deckPlaybookAttempted = true;
                    activeDeckPlaybook = loadPlaybookFromConfigFast();
                }
            }
        }
        return activeDeckPlaybook;
    }

    private static AiDeckPlaybook loadPlaybookFromConfigFast() {
        try {
            String pathStr = OfflineConfig.getAiDeckPath();
            if (pathStr == null || pathStr.isEmpty()) return null;
            Path p = Path.of(pathStr);
            if (!Files.exists(p)) return null;
            DeckFileLoader.ParsedDeck parsed = DeckFileLoader.loadDeck(p);
            if (parsed == null) return null;
            AiDeckPlaybook staticPb = AiDeckAnalyzer.analyzeStatic(parsed.mainDeck, parsed.lrigDeck);
            AiDeckPlaybook cached = AiDeckAnalyzer.loadCachedPlaybook(staticPb.deckHash);
            if (cached != null) {
                AiDeckPlaybook merged = (cached.source == AiDeckPlaybook.PlaybookSource.LLM_SYNTHESIZED)
                        ? staticPb.mergeWithLlm(cached) : cached;
                System.out.println("[AI-PLAYBOOK] Loaded cached playbook (" + merged.deckHash + "): " + merged.toShortStatusSummary());
                return merged;
            }
            System.out.println("[AI-PLAYBOOK] Built instant static playbook (" + staticPb.deckHash + "): " + staticPb.toShortStatusSummary());
            return staticPb;
        } catch (Exception ignored) {
            return null;
        }
    }

    public static String getDeckBlueprintSummary() {
        if (!deckBlueprintAttempted) {
            deckBlueprintAttempted = true;
            cachedDeckBlueprintSummary = buildDeckBlueprintFromConfig();
        }
        return cachedDeckBlueprintSummary;
    }

    /**
     * Builds a compact (~80-110 token) fair Deck Blueprint from the AI's own decklist file.
     * Knows ONLY what cards exist in the decklist and their counts (like a human player knowing their own deck),
     * NEVER peeking at shuffled deck order or Life Cloth.
     */
    public static String buildDeckBlueprintFromCardSets(List<String> mainSets, List<String> lrigSets) {
        if ((mainSets == null || mainSets.isEmpty()) && (lrigSets == null || lrigSets.isEmpty())) {
            return "";
        }
        StringBuilder sb = new StringBuilder(256);
        // 1. Center Lv3 LRIG + LRIG Deck ARTS count
        String bossLrig = "";
        int artsCount = 0;
        if (lrigSets != null) {
            for (String img : lrigSets) {
                Card c = CardLoader.getCardByImageSet(img);
                if (c == null) continue;
                if (c.getType() == CardType.LRIG && c.getLevel() >= 3) {
                    bossLrig = c.getName();
                } else if (c.getType() == CardType.ARTS || c.getType() == CardType.PIECE) {
                    artsCount++;
                }
            }
        }
        if (!bossLrig.isEmpty()) {
            sb.append("LRIG=").append(bossLrig).append(" (").append(artsCount).append(" ARTS/Piece); ");
        }

        // 2. Group Main Deck by card name: list Guards (Servants) + top Lv3 bosses / Spells (up to 6 key cards)
        Map<String, Integer> counts = new LinkedHashMap<>();
        Map<String, Card> refs = new LinkedHashMap<>();
        int totalServants = 0;
        if (mainSets != null) {
            for (String img : mainSets) {
                Card c = CardLoader.getCardByImageSet(img);
                if (c == null) continue;
                String name = c.getName() != null ? c.getName() : img;
                if (name.toLowerCase().contains("servant")) {
                    totalServants++;
                    continue;
                }
                counts.merge(name, 1, Integer::sum);
                refs.putIfAbsent(name, c);
            }
        }
        if (totalServants > 0) {
            sb.append("Guards=").append(totalServants).append("; ");
        }
        List<String> keyEntries = new ArrayList<>();
        // Prioritize Lv3 SIGNI & Spells first, then Lv2 SIGNI with notable roles
        for (int pass = 0; pass < 2 && keyEntries.size() < 6; pass++) {
            for (Map.Entry<String, Integer> e : counts.entrySet()) {
                if (keyEntries.size() >= 6) break;
                Card c = refs.get(e.getKey());
                if (c == null) continue;
                boolean isBossOrSpell = (c.getType() == CardType.SPELL) || (c.getLevel() >= 3);
                if ((pass == 0 && !isBossOrSpell) || (pass == 1 && (isBossOrSpell || c.getLevel() < 2))) continue;
                String role = AiAbilityClassifier.summarizeCardRole(
                        c.getName(), c.getType() != null ? c.getType().name() : "", c.getLevel(), c.getDescription());
                if (pass == 1 && role.isEmpty()) continue;
                String tag = c.getName() + " x" + e.getValue()
                        + (c.getLevel() > 0 ? (" Lv" + c.getLevel()) : "")
                        + (!role.isEmpty() ? ("(" + role + ")") : "");
                keyEntries.add(tag);
            }
        }
        if (!keyEntries.isEmpty()) {
            sb.append("KeyMain: ").append(String.join(", ", keyEntries));
        }
        return sb.toString().trim();
    }

    private static String buildDeckBlueprintFromConfig() {
        try {
            String pathStr = OfflineConfig.getAiDeckPath();
            if (pathStr == null || pathStr.isEmpty()) return "";
            Path p = Path.of(pathStr);
            if (!Files.exists(p)) return "";
            DeckFileLoader.ParsedDeck parsed = DeckFileLoader.loadDeck(p);
            if (parsed == null) return "";
            String summary = buildDeckBlueprintFromCardSets(parsed.mainDeck, parsed.lrigDeck);
            if (!summary.isEmpty()) {
                System.out.println("[AI-DECK] Loaded fair Deck Blueprint: " + summary);
            }
            return summary;
        } catch (Exception ignored) {
            return "";
        }
    }

    public static synchronized void recordPendingAttachTarget(AiBoardSnapshot state, AiCardOption opt) {
        if (opt == null) return;
        SIGNIZonePosition pos = null;
        if (opt.location == CardLocation.SIGNI_LEFT) pos = SIGNIZonePosition.LEFT;
        else if (opt.location == CardLocation.SIGNI_CENTER) pos = SIGNIZonePosition.CENTER;
        else if (opt.location == CardLocation.SIGNI_RIGHT) pos = SIGNIZonePosition.RIGHT;
        int turn = state != null ? state.turnCount : 0;
        pendingAttachTarget = new PendingAttachTarget(
                turn, pos, opt.name, opt.level, opt.power, opt.isDowned, opt.abilitySummary);
    }

    public static synchronized void recordPendingAttachTarget(int turnCount, SIGNIZonePosition lanePos,
                                                              String name, int level, double power,
                                                              boolean downed, String summary) {
        pendingAttachTarget = new PendingAttachTarget(turnCount, lanePos, name, level, power, downed, summary);
    }

    public static synchronized PendingAttachTarget getPendingAttachTarget(AiBoardSnapshot state) {
        if (pendingAttachTarget == null) return null;
        if (state != null && pendingAttachTarget.turnNumber != state.turnCount) {
            pendingAttachTarget = null;
            return null;
        }
        return pendingAttachTarget;
    }

    public static synchronized void clearPendingAttachTarget() {
        pendingAttachTarget = null;
    }

    public static synchronized void syncDefenseTurn(int turnCount) {
        if (turnCount != trackedDefenseTurn) {
            trackedDefenseTurn = turnCount;
            neutralizedOppCardIdsThisTurn.clear();
            lockedOppSigniZonesThisTurn.clear();
            activeDamageBlocksThisTurn = 0;
            defenseArtsUsedThisTurn = 0;
            moveTargetPicksThisTurn = 0;
            moveZoneSkippedThisTurn = false;
            pendingAttachTarget = null;
            lastEnteredOwnSigniTurn = -1;
            lastEnteredOwnSigniPos = null;
            lastEnteredOwnSigniName = "";
        }
    }

    public static synchronized void recordLockedOppSigniZone(int turnCount, SIGNIZonePosition pos) {
        if (pos == null) return;
        syncDefenseTurn(turnCount);
        lockedOppSigniZonesThisTurn.add(pos);
    }

    public static synchronized boolean isOppSigniZoneLockedThisTurn(int turnCount, SIGNIZonePosition pos) {
        if (pos == null || turnCount != trackedDefenseTurn) return false;
        return lockedOppSigniZonesThisTurn.contains(pos);
    }

    public static synchronized int countLockedOppSigniZonesThisTurn(int turnCount) {
        if (turnCount != trackedDefenseTurn) return 0;
        return lockedOppSigniZonesThisTurn.size();
    }

    public static synchronized void recordLastEnteredOwnSigni(int turnCount, SIGNIZonePosition pos, String name) {
        if (pos == null) return;
        syncDefenseTurn(turnCount);
        lastEnteredOwnSigniTurn = turnCount;
        lastEnteredOwnSigniPos = pos;
        lastEnteredOwnSigniName = name != null ? name : "";
    }

    public static synchronized SIGNIZonePosition getLastEnteredOwnSigniPos(AiBoardSnapshot state) {
        if (lastEnteredOwnSigniPos == null) return null;
        if (state != null && lastEnteredOwnSigniTurn != state.turnCount) return null;
        return lastEnteredOwnSigniPos;
    }

    public static synchronized String getLastEnteredOwnSigniName(AiBoardSnapshot state) {
        if (state != null && lastEnteredOwnSigniTurn != state.turnCount) return "";
        return lastEnteredOwnSigniName;
    }

    public static synchronized void recordNeutralizedOppCard(int turnCount, int cardId) {
        syncDefenseTurn(turnCount);
        neutralizedOppCardIdsThisTurn.add(cardId);
    }

    public static synchronized void recordDefenseArtsUsed(int turnCount, int damageBlocksGranted) {
        syncDefenseTurn(turnCount);
        defenseArtsUsedThisTurn++;
        if (damageBlocksGranted > 0) {
            activeDamageBlocksThisTurn += damageBlocksGranted;
        }
    }

    public static synchronized boolean isOppCardNeutralizedThisTurn(int cardId) {
        return neutralizedOppCardIdsThisTurn.contains(cardId);
    }

    public static synchronized void recordMoveTargetPick(int turnCount) {
        syncDefenseTurn(turnCount);
        moveTargetPicksThisTurn++;
    }

    public static synchronized int getMoveTargetPicksThisTurn(int turnCount) {
        return (turnCount == trackedDefenseTurn) ? moveTargetPicksThisTurn : 0;
    }

    public static synchronized void recordMoveZoneSkipped(int turnCount) {
        syncDefenseTurn(turnCount);
        moveZoneSkippedThisTurn = true;
    }

    public static synchronized boolean wasMoveZoneSkippedThisTurn(int turnCount) {
        return (turnCount == trackedDefenseTurn) && moveZoneSkippedThisTurn;
    }

    public static synchronized void resetDefenseTracking() {
        trackedDefenseTurn = -1;
        neutralizedOppCardIdsThisTurn.clear();
        lockedOppSigniZonesThisTurn.clear();
        activeDamageBlocksThisTurn = 0;
        defenseArtsUsedThisTurn = 0;
        moveTargetPicksThisTurn = 0;
        moveZoneSkippedThisTurn = false;
        pendingAttachTarget = null;
        lastEnteredOwnSigniTurn = -1;
        lastEnteredOwnSigniPos = null;
        lastEnteredOwnSigniName = "";
    }

    public static final class LaneSnapshot {
        public final SIGNIZonePosition pos;
        public final boolean occupied;
        public final String name;
        public final int level;
        public final double power;
        public final boolean downed;
        public final boolean cantAttack;
        public final boolean hasLancer;
        public final boolean hasSLancer;
        public final boolean hasAssassin;
        public final boolean hasOnAttackRemoval;
        public final int crushDamage;
        public final boolean isRise;

        public LaneSnapshot(SIGNIZonePosition pos, boolean occupied, String name, int level, double power, boolean downed) {
            this(pos, occupied, name, level, power, downed, false, false, false, false, false, 1, false);
        }

        public LaneSnapshot(SIGNIZonePosition pos, boolean occupied, String name, int level, double power, boolean downed,
                            boolean cantAttack, boolean hasLancer, boolean hasSLancer,
                            boolean hasAssassin, boolean hasOnAttackRemoval, int crushDamage) {
            this(pos, occupied, name, level, power, downed, cantAttack, hasLancer, hasSLancer,
                    hasAssassin, hasOnAttackRemoval, crushDamage, false);
        }

        public LaneSnapshot(SIGNIZonePosition pos, boolean occupied, String name, int level, double power, boolean downed,
                            boolean cantAttack, boolean hasLancer, boolean hasSLancer,
                            boolean hasAssassin, boolean hasOnAttackRemoval, int crushDamage, boolean isRise) {
            this.pos = pos;
            this.occupied = occupied;
            this.name = name != null ? name : "";
            this.level = level;
            this.power = power;
            this.downed = downed;
            this.cantAttack = cantAttack;
            this.hasLancer = hasLancer;
            this.hasSLancer = hasSLancer;
            this.hasAssassin = hasAssassin;
            this.hasOnAttackRemoval = hasOnAttackRemoval;
            this.crushDamage = Math.max(1, crushDamage);
            this.isRise = isRise;
        }
    }

    public static final class AiBoardSnapshot {
        public final int turnCount;
        public final GamePhase phase;
        public final boolean ownTurn;
        public final boolean guardStep;

        public final int ownLrigLevel;
        public final double ownLrigLimit;
        public final int ownSigniLimitUsed;
        public final String ownLrigColor;
        public final boolean ownLrigDowned;

        public final int ownLifeCloth;
        public final int oppLifeCloth;
        public final int ownHandCount;
        public final int oppHandCount;
        public final int ownDeckCount;
        public final int oppDeckCount;
        public final int ownEnerTotal;
        public final int oppEnerTotal;
        public final Map<CardColor, Integer> ownEnerByColor;

        public final List<LaneSnapshot> ownLanes;
        public final List<LaneSnapshot> oppLanes;

        // Enriched tactical telemetry (Pillar 1)
        public final int ownServantsInHand;
        public final int ownTrashCount;
        public final int oppTrashCount;
        public final int oppLrigLevel;
        public final boolean oppLrigDowned;
        public final int nextGrowEnerCost;
        public final Map<CardColor, Integer> nextGrowColorNeeds;
        public final int ownRecollectCount;
        public final List<AiCardOption> ownHandCards;
        public final int activeDamageBlocksThisTurn;
        public final int defenseArtsUsedThisTurn;
        public final List<LrigDeckArtsInfo> ownLrigDeckArts;
        public final int ownDefenseArtsRemaining;
        public final int cheapestDefenseArtsCost;
        public final String deckBlueprintSummary;
        public final boolean ownLrigDamageProtected;
        public final AiDeckPlaybook deckPlaybook;

        public AiBoardSnapshot(int turnCount, GamePhase phase, boolean ownTurn, boolean guardStep,
                               int ownLrigLevel, double ownLrigLimit, int ownSigniLimitUsed,
                               String ownLrigColor, boolean ownLrigDowned,
                               int ownLifeCloth, int oppLifeCloth,
                               int ownHandCount, int oppHandCount,
                               int ownDeckCount, int oppDeckCount,
                               int ownEnerTotal, int oppEnerTotal,
                               Map<CardColor, Integer> ownEnerByColor,
                               List<LaneSnapshot> ownLanes, List<LaneSnapshot> oppLanes) {
            this(turnCount, phase, ownTurn, guardStep,
                    ownLrigLevel, ownLrigLimit, ownSigniLimitUsed, ownLrigColor, ownLrigDowned,
                    ownLifeCloth, oppLifeCloth, ownHandCount, oppHandCount,
                    ownDeckCount, oppDeckCount, ownEnerTotal, oppEnerTotal,
                    ownEnerByColor, ownLanes, oppLanes,
                    0, 0, 0, Math.min(3, Math.max(0, ownLrigLevel)), false,
                    0, new EnumMap<>(CardColor.class), 0, new ArrayList<>(), 0, 0);
        }

        public AiBoardSnapshot(int turnCount, GamePhase phase, boolean ownTurn, boolean guardStep,
                               int ownLrigLevel, double ownLrigLimit, int ownSigniLimitUsed,
                               String ownLrigColor, boolean ownLrigDowned,
                               int ownLifeCloth, int oppLifeCloth,
                               int ownHandCount, int oppHandCount,
                               int ownDeckCount, int oppDeckCount,
                               int ownEnerTotal, int oppEnerTotal,
                               Map<CardColor, Integer> ownEnerByColor,
                               List<LaneSnapshot> ownLanes, List<LaneSnapshot> oppLanes,
                               int ownServantsInHand, int ownTrashCount, int oppTrashCount,
                               int oppLrigLevel, boolean oppLrigDowned,
                               int nextGrowEnerCost, Map<CardColor, Integer> nextGrowColorNeeds,
                               int ownRecollectCount, List<AiCardOption> ownHandCards) {
            this(turnCount, phase, ownTurn, guardStep,
                    ownLrigLevel, ownLrigLimit, ownSigniLimitUsed, ownLrigColor, ownLrigDowned,
                    ownLifeCloth, oppLifeCloth, ownHandCount, oppHandCount,
                    ownDeckCount, oppDeckCount, ownEnerTotal, oppEnerTotal,
                    ownEnerByColor, ownLanes, oppLanes,
                    ownServantsInHand, ownTrashCount, oppTrashCount, oppLrigLevel, oppLrigDowned,
                    nextGrowEnerCost, nextGrowColorNeeds, ownRecollectCount, ownHandCards, 0, 0);
        }

        public AiBoardSnapshot(int turnCount, GamePhase phase, boolean ownTurn, boolean guardStep,
                               int ownLrigLevel, double ownLrigLimit, int ownSigniLimitUsed,
                               String ownLrigColor, boolean ownLrigDowned,
                               int ownLifeCloth, int oppLifeCloth,
                               int ownHandCount, int oppHandCount,
                               int ownDeckCount, int oppDeckCount,
                               int ownEnerTotal, int oppEnerTotal,
                               Map<CardColor, Integer> ownEnerByColor,
                               List<LaneSnapshot> ownLanes, List<LaneSnapshot> oppLanes,
                               int ownServantsInHand, int ownTrashCount, int oppTrashCount,
                               int oppLrigLevel, boolean oppLrigDowned,
                               int nextGrowEnerCost, Map<CardColor, Integer> nextGrowColorNeeds,
                               int ownRecollectCount, List<AiCardOption> ownHandCards,
                               int activeDamageBlocksThisTurn, int defenseArtsUsedThisTurn) {
            this(turnCount, phase, ownTurn, guardStep,
                    ownLrigLevel, ownLrigLimit, ownSigniLimitUsed, ownLrigColor, ownLrigDowned,
                    ownLifeCloth, oppLifeCloth, ownHandCount, oppHandCount,
                    ownDeckCount, oppDeckCount, ownEnerTotal, oppEnerTotal,
                    ownEnerByColor, ownLanes, oppLanes,
                    ownServantsInHand, ownTrashCount, oppTrashCount, oppLrigLevel, oppLrigDowned,
                    nextGrowEnerCost, nextGrowColorNeeds, ownRecollectCount, ownHandCards,
                    activeDamageBlocksThisTurn, defenseArtsUsedThisTurn,
                    new ArrayList<>(), 0, 0, "");
        }

        public AiBoardSnapshot(int turnCount, GamePhase phase, boolean ownTurn, boolean guardStep,
                               int ownLrigLevel, double ownLrigLimit, int ownSigniLimitUsed,
                               String ownLrigColor, boolean ownLrigDowned,
                               int ownLifeCloth, int oppLifeCloth,
                               int ownHandCount, int oppHandCount,
                               int ownDeckCount, int oppDeckCount,
                               int ownEnerTotal, int oppEnerTotal,
                               Map<CardColor, Integer> ownEnerByColor,
                               List<LaneSnapshot> ownLanes, List<LaneSnapshot> oppLanes,
                               int ownServantsInHand, int ownTrashCount, int oppTrashCount,
                               int oppLrigLevel, boolean oppLrigDowned,
                               int nextGrowEnerCost, Map<CardColor, Integer> nextGrowColorNeeds,
                               int ownRecollectCount, List<AiCardOption> ownHandCards,
                               int activeDamageBlocksThisTurn, int defenseArtsUsedThisTurn,
                               List<LrigDeckArtsInfo> ownLrigDeckArts,
                               int ownDefenseArtsRemaining, int cheapestDefenseArtsCost,
                               String deckBlueprintSummary) {
            this(turnCount, phase, ownTurn, guardStep,
                    ownLrigLevel, ownLrigLimit, ownSigniLimitUsed, ownLrigColor, ownLrigDowned,
                    ownLifeCloth, oppLifeCloth, ownHandCount, oppHandCount,
                    ownDeckCount, oppDeckCount, ownEnerTotal, oppEnerTotal,
                    ownEnerByColor, ownLanes, oppLanes,
                    ownServantsInHand, ownTrashCount, oppTrashCount, oppLrigLevel, oppLrigDowned,
                    nextGrowEnerCost, nextGrowColorNeeds, ownRecollectCount, ownHandCards,
                    activeDamageBlocksThisTurn, defenseArtsUsedThisTurn,
                    ownLrigDeckArts, ownDefenseArtsRemaining, cheapestDefenseArtsCost,
                    deckBlueprintSummary, false);
        }

        public AiBoardSnapshot(int turnCount, GamePhase phase, boolean ownTurn, boolean guardStep,
                               int ownLrigLevel, double ownLrigLimit, int ownSigniLimitUsed,
                               String ownLrigColor, boolean ownLrigDowned,
                               int ownLifeCloth, int oppLifeCloth,
                               int ownHandCount, int oppHandCount,
                               int ownDeckCount, int oppDeckCount,
                               int ownEnerTotal, int oppEnerTotal,
                               Map<CardColor, Integer> ownEnerByColor,
                               List<LaneSnapshot> ownLanes, List<LaneSnapshot> oppLanes,
                               int ownServantsInHand, int ownTrashCount, int oppTrashCount,
                               int oppLrigLevel, boolean oppLrigDowned,
                               int nextGrowEnerCost, Map<CardColor, Integer> nextGrowColorNeeds,
                               int ownRecollectCount, List<AiCardOption> ownHandCards,
                               int activeDamageBlocksThisTurn, int defenseArtsUsedThisTurn,
                               List<LrigDeckArtsInfo> ownLrigDeckArts,
                               int ownDefenseArtsRemaining, int cheapestDefenseArtsCost,
                               String deckBlueprintSummary, boolean ownLrigDamageProtected) {
            this(turnCount, phase, ownTurn, guardStep,
                    ownLrigLevel, ownLrigLimit, ownSigniLimitUsed, ownLrigColor, ownLrigDowned,
                    ownLifeCloth, oppLifeCloth, ownHandCount, oppHandCount,
                    ownDeckCount, oppDeckCount, ownEnerTotal, oppEnerTotal,
                    ownEnerByColor, ownLanes, oppLanes,
                    ownServantsInHand, ownTrashCount, oppTrashCount, oppLrigLevel, oppLrigDowned,
                    nextGrowEnerCost, nextGrowColorNeeds, ownRecollectCount, ownHandCards,
                    activeDamageBlocksThisTurn, defenseArtsUsedThisTurn,
                    ownLrigDeckArts, ownDefenseArtsRemaining, cheapestDefenseArtsCost,
                    deckBlueprintSummary, ownLrigDamageProtected, null);
        }

        public AiBoardSnapshot(int turnCount, GamePhase phase, boolean ownTurn, boolean guardStep,
                               int ownLrigLevel, double ownLrigLimit, int ownSigniLimitUsed,
                               String ownLrigColor, boolean ownLrigDowned,
                               int ownLifeCloth, int oppLifeCloth,
                               int ownHandCount, int oppHandCount,
                               int ownDeckCount, int oppDeckCount,
                               int ownEnerTotal, int oppEnerTotal,
                               Map<CardColor, Integer> ownEnerByColor,
                               List<LaneSnapshot> ownLanes, List<LaneSnapshot> oppLanes,
                               int ownServantsInHand, int ownTrashCount, int oppTrashCount,
                               int oppLrigLevel, boolean oppLrigDowned,
                               int nextGrowEnerCost, Map<CardColor, Integer> nextGrowColorNeeds,
                               int ownRecollectCount, List<AiCardOption> ownHandCards,
                               int activeDamageBlocksThisTurn, int defenseArtsUsedThisTurn,
                               List<LrigDeckArtsInfo> ownLrigDeckArts,
                               int ownDefenseArtsRemaining, int cheapestDefenseArtsCost,
                               String deckBlueprintSummary, boolean ownLrigDamageProtected,
                               AiDeckPlaybook deckPlaybook) {
            this.turnCount = turnCount;
            this.phase = phase;
            this.ownTurn = ownTurn;
            this.guardStep = guardStep;
            this.ownLrigLevel = ownLrigLevel;
            this.ownLrigLimit = ownLrigLimit;
            this.ownSigniLimitUsed = ownSigniLimitUsed;
            this.ownLrigColor = ownLrigColor != null ? ownLrigColor : "COLORLESS";
            this.ownLrigDowned = ownLrigDowned;
            this.ownLifeCloth = ownLifeCloth;
            this.oppLifeCloth = oppLifeCloth;
            this.ownHandCount = ownHandCount;
            this.oppHandCount = oppHandCount;
            this.ownDeckCount = ownDeckCount;
            this.oppDeckCount = oppDeckCount;
            this.ownEnerTotal = ownEnerTotal;
            this.oppEnerTotal = oppEnerTotal;
            this.ownEnerByColor = ownEnerByColor != null ? ownEnerByColor : new EnumMap<>(CardColor.class);
            this.ownLanes = ownLanes != null ? ownLanes : new ArrayList<>();
            this.oppLanes = oppLanes != null ? oppLanes : new ArrayList<>();
            this.ownServantsInHand = Math.max(0, ownServantsInHand);
            this.ownTrashCount = Math.max(0, ownTrashCount);
            this.oppTrashCount = Math.max(0, oppTrashCount);
            this.oppLrigLevel = Math.max(0, oppLrigLevel);
            this.oppLrigDowned = oppLrigDowned;
            this.nextGrowEnerCost = Math.max(0, nextGrowEnerCost);
            this.nextGrowColorNeeds = nextGrowColorNeeds != null ? nextGrowColorNeeds : new EnumMap<>(CardColor.class);
            this.ownRecollectCount = Math.max(0, ownRecollectCount);
            this.ownHandCards = ownHandCards != null ? ownHandCards : new ArrayList<>();
            this.activeDamageBlocksThisTurn = Math.max(0, activeDamageBlocksThisTurn);
            this.defenseArtsUsedThisTurn = Math.max(0, defenseArtsUsedThisTurn);
            this.ownLrigDeckArts = ownLrigDeckArts != null ? ownLrigDeckArts : new ArrayList<>();
            this.ownDefenseArtsRemaining = Math.max(0, ownDefenseArtsRemaining);
            this.cheapestDefenseArtsCost = Math.max(0, cheapestDefenseArtsCost);
            this.deckBlueprintSummary = deckBlueprintSummary != null ? deckBlueprintSummary : "";
            this.ownLrigDamageProtected = ownLrigDamageProtected;
            this.deckPlaybook = deckPlaybook;
        }

        public LaneSnapshot getOwnLane(SIGNIZonePosition pos) {
            for (LaneSnapshot l : ownLanes) {
                if (l.pos == pos) return l;
            }
            return null;
        }

        public LaneSnapshot getOppLane(SIGNIZonePosition pos) {
            // Note: Opponent's facing lane is getOppositeSIGNIPosition(pos)
            SIGNIZonePosition oppPos = SIGNIZonePosition.getOppositeSIGNIPosition(pos);
            for (LaneSnapshot l : oppLanes) {
                if (l.pos == oppPos) return l;
            }
            return null;
        }

        public int countOwnSigni() {
            int c = 0;
            for (LaneSnapshot l : ownLanes) if (l.occupied) c++;
            return c;
        }

        public int countOppSigni() {
            int c = 0;
            for (LaneSnapshot l : oppLanes) if (l.occupied) c++;
            return c;
        }

        public int countOppUprightSigni() {
            int c = 0;
            for (LaneSnapshot l : oppLanes) if (l.occupied && !l.downed) c++;
            return c;
        }

        /**
         * Serializes this board state into compact JSON suitable for a future LLM prompt.
         */
        public String toCompactJson() {
            StringBuilder sb = new StringBuilder(512);
            sb.append("{");
            sb.append("\"turn\":").append(turnCount);
            sb.append(",\"phase\":\"").append(phase != null ? phase.name() : "UNKNOWN").append("\"");
            sb.append(",\"ownTurn\":").append(ownTurn);
            sb.append(",\"guardStep\":").append(guardStep);
            sb.append(",\"own\":{\"lrigLv\":").append(ownLrigLevel)
              .append(",\"limit\":").append((int) ownLrigLimit)
              .append(",\"limitUsed\":").append(ownSigniLimitUsed)
              .append(",\"color\":\"").append(ownLrigColor).append("\"")
              .append(",\"life\":").append(ownLifeCloth)
              .append(",\"hand\":").append(ownHandCount)
              .append(",\"servants\":").append(ownServantsInHand)
              .append(",\"ener\":").append(ownEnerTotal)
              .append(",\"nextGrowCost\":").append(nextGrowEnerCost)
              .append(",\"recollect\":").append(ownRecollectCount)
              .append(",\"deck\":").append(ownDeckCount)
              .append(",\"trash\":").append(ownTrashCount)
              .append(",\"defArts\":").append(ownDefenseArtsRemaining)
              .append(",\"minDefCost\":").append(cheapestDefenseArtsCost)
              .append(",\"lanes\":").append(lanesToJson(ownLanes));
            if (!ownHandCards.isEmpty()) {
                sb.append(",\"handCards\":[");
                int maxH = Math.min(8, ownHandCards.size());
                for (int i = 0; i < maxH; i++) {
                    if (i > 0) sb.append(",");
                    AiCardOption hc = ownHandCards.get(i);
                    String tag = hc.name + (hc.isServant ? "(Guard)" : (hc.level > 0 ? (" Lv" + hc.level) : ""));
                    sb.append("\"").append(JsonUtil.escape(tag)).append("\"");
                }
                sb.append("]");
            }
            if (!ownLrigDeckArts.isEmpty()) {
                sb.append(",\"lrigArts\":[");
                int maxA = Math.min(6, ownLrigDeckArts.size());
                for (int i = 0; i < maxA; i++) {
                    if (i > 0) sb.append(",");
                    sb.append("\"").append(JsonUtil.escape(ownLrigDeckArts.get(i).compactLabel)).append("\"");
                }
                sb.append("]");
            }
            sb.append("}");
            sb.append(",\"opp\":{\"lrigLv\":").append(oppLrigLevel)
              .append(",\"lrigDown\":").append(oppLrigDowned)
              .append(",\"life\":").append(oppLifeCloth)
              .append(",\"hand\":").append(oppHandCount)
              .append(",\"ener\":").append(oppEnerTotal)
              .append(",\"deck\":").append(oppDeckCount)
              .append(",\"lanes\":").append(lanesToJson(oppLanes))
              .append("}");
            sb.append("}");
            return sb.toString();
        }

        private static String lanesToJson(List<LaneSnapshot> lanes) {
            StringBuilder sb = new StringBuilder("[");
            for (int i = 0; i < lanes.size(); i++) {
                if (i > 0) sb.append(",");
                LaneSnapshot l = lanes.get(i);
                sb.append("{\"pos\":\"").append(l.pos.name()).append("\",\"occ\":").append(l.occupied);
                if (l.occupied) {
                    sb.append(",\"name\":\"").append(JsonUtil.escape(l.name)).append("\"")
                      .append(",\"lv\":").append(l.level)
                      .append(",\"pwr\":").append((int) l.power)
                      .append(",\"down\":").append(l.downed);
                    if (l.cantAttack) sb.append(",\"cantAtk\":true");
                    if (l.hasLancer) sb.append(",\"lancer\":true");
                    if (l.hasSLancer) sb.append(",\"sLancer\":true");
                    if (l.hasAssassin) sb.append(",\"assassin\":true");
                    if (l.hasOnAttackRemoval) sb.append(",\"atkRem\":true");
                    if (l.crushDamage > 1) sb.append(",\"crush\":").append(l.crushDamage);
                }
                sb.append("}");
            }
            sb.append("]");
            return sb.toString();
        }
    }

    public static AiBoardSnapshot captureLive() {
        try {
            Game game = Game.getCurrentGame();
            if (game == null || UI.getTabGame() == null
                    || UI.getTabGame().getFieldScene() == null
                    || UI.getTabGame().getFieldScene().getGameField() == null) {
                return emptySnapshot();
            }
            GameRules rules = game.getGameRules();
            GameField field = UI.getTabGame().getFieldScene().getGameField();
            PlayerField own = field.getBottomPlayerField();
            PlayerField opp = field.getTopPlayerField();

            int turn = rules != null ? rules.getTurnCount() : 0;
            syncDefenseTurn(turn);
            GamePhase phase = (rules != null && rules.getPhaseList() != null && rules.getPhaseList().getCurrentPhase() != null)
                    ? rules.getPhaseList().getCurrentPhase().getId() : GamePhase.MAIN;
            boolean ownTurn = rules != null && rules.isOwnTurn();
            boolean guardStep = rules != null && rules.isGuardStep();

            int ownLrigLv = 0;
            double ownLimit = 0;
            String ownColor = "COLORLESS";
            boolean ownLrigDown = false;
            CardIndex ownLrigCi = null;
            if (own.getLRIGZone() != null && own.getLRIGZone().getTopCard() != null) {
                ownLrigCi = own.getLRIGZone().getTopCard().getCardIndex();
                if (ownLrigCi != null && ownLrigCi.getIndexedInstance() != null) {
                    ownLrigLv = ownLrigCi.getIndexedInstance().getLevel().getValue();
                    ownLimit = ownLrigCi.getIndexedInstance().getLimit().getValue();
                    CardColor cc = ownLrigCi.getIndexedInstance().getColor().getPrimaryValue();
                    if (cc != null) ownColor = cc.name();
                    ownLrigDown = ownLrigCi.getIndexedInstance().isState(CardStateFlag.DOWNED);
                }
            }

            int oppLrigLv = 0;
            boolean oppLrigDown = false;
            if (opp.getLRIGZone() != null && opp.getLRIGZone().getTopCard() != null) {
                CardIndex oci = opp.getLRIGZone().getTopCard().getCardIndex();
                if (oci != null && oci.getIndexedInstance() != null) {
                    oppLrigLv = oci.getIndexedInstance().getLevel().getValue();
                    oppLrigDown = oci.getIndexedInstance().isState(CardStateFlag.DOWNED)
                            || isOppCardNeutralizedThisTurn(oci.getId());
                }
            }

            int nextGrowCost = 0;
            Map<CardColor, Integer> nextGrowColors = new EnumMap<>(CardColor.class);
            if (ownLrigCi != null) {
                try {
                    CardIndex nextLrig = ActionManualGrow.getNextGrowCandidateLRIG(ownLrigCi);
                    if (nextLrig != null && nextLrig.getIndexedInstance() != null) {
                        List<AbilityCostList> costs = nextLrig.getIndexedInstance().getCost();
                        if (costs != null && !costs.isEmpty() && costs.get(0) != null
                                && costs.get(0).getDataArray() != null) {
                            for (AbilityCost c : costs.get(0).getDataArray()) {
                                if (c instanceof EnerCost) {
                                    String cs = ((EnerCost) c).getCostString().getValue();
                                    nextGrowCost += AiAbilityClassifier.parseEnerCostString(cs, nextGrowColors);
                                }
                            }
                        }
                    }
                } catch (Exception ignored) {}
            }

            Map<CardColor, Integer> enerMap = new EnumMap<>(CardColor.class);
            int ownEner = 0;
            if (own.getEnerZone() != null) {
                List<Card3D> enerCards = own.getEnerZone().getZoneCardList();
                ownEner = enerCards.size();
                for (Card3D c3d : enerCards) {
                    CardIndex ci = c3d.getCardIndex();
                    if (ci != null && ci.getIndexedInstance() != null) {
                        CardColor cc = ci.getIndexedInstance().getColor().getPrimaryValue();
                        if (cc != null) enerMap.merge(cc, 1, Integer::sum);
                    }
                }
            }

            int oppEner = opp.getEnerZone() != null ? opp.getEnerZone().getTotalCards() : 0;
            int ownLife = own.getLifeClothZone() != null ? own.getLifeClothZone().getTotalCards() : 0;
            int oppLife = opp.getLifeClothZone() != null ? opp.getLifeClothZone().getTotalCards() : 0;
            int ownHand = own.getHand() != null ? own.getHand().getTotalCards() : 0;
            int oppHand = opp.getHand() != null ? opp.getHand().getTotalCards() : 0;
            int ownDeck = own.getDeckZone(DeckType.MAIN) != null ? own.getDeckZone(DeckType.MAIN).getTotalCards() : 0;
            int oppDeck = opp.getDeckZone(DeckType.MAIN) != null ? opp.getDeckZone(DeckType.MAIN).getTotalCards() : 0;
            int ownTrash = own.getTrashZone(DeckType.MAIN) != null ? own.getTrashZone(DeckType.MAIN).getTotalCards() : 0;
            int oppTrash = opp.getTrashZone(DeckType.MAIN) != null ? opp.getTrashZone(DeckType.MAIN).getTotalCards() : 0;
            int ownRecollect = own.getTrashZone(DeckType.LRIG) != null
                    ? own.getTrashZone(DeckType.LRIG).getTotalCards() : 0;

            List<AiCardOption> handCards = new ArrayList<>();
            int ownServants = 0;
            if (own.getHand() != null) {
                List<Card3D> hList = own.getHand().getZoneCardList();
                for (int i = 0; i < hList.size(); i++) {
                    AiCardOption opt = toCardOption(i, hList.get(i), hList.get(i).getCardIndex());
                    handCards.add(opt);
                    if (opt.isServant) ownServants++;
                }
            }
            int limitUsed = own.getSIGNILimitSum();

            List<LrigDeckArtsInfo> lrigDeckArts = new ArrayList<>();
            int defArtsRem = 0;
            int minDefCost = Integer.MAX_VALUE;
            if (own.getDeckZone(DeckType.LRIG) != null) {
                for (Card3D c3d : own.getDeckZone(DeckType.LRIG).getZoneCardList()) {
                    if (c3d == null || c3d.getCardIndex() == null) continue;
                    CardIndex ci = c3d.getCardIndex();
                    Card ref = ci.getCardReference();
                    if (ref == null) continue;
                    CardType ct = ref.getType();
                    if (ct != CardType.ARTS && ct != CardType.PIECE && ct != CardType.LRIG_ASSIST
                            && ct != CardType.KEY && ct != CardType.RESONA) continue;

                    Ability primaryAb = null;
                    if (ci.getIndexedInstance() != null && ci.getIndexedInstance().getAbilityList() != null) {
                        for (Ability ab : ci.getIndexedInstance().getAbilityList()) {
                            if (ab instanceof ARTSAbility) {
                                primaryAb = ab;
                                break;
                            }
                            if (primaryAb == null && ab != null) primaryAb = ab;
                        }
                    }
                    AbilityProfile prof = (primaryAb != null)
                            ? AiAbilityClassifier.classify(primaryAb)
                            : AiAbilityClassifier.classifyText(ref.getDescription(), 0, null, 0, 0, 0,
                                    false, false, ct == CardType.LRIG_ASSIST, ct == CardType.ARTS, false, false, true);
                    String descLow = ref.getDescription() != null ? ref.getDescription().toLowerCase() : "";
                    boolean isAttackTiming = descLow.contains("attack phase") || descLow.contains("アタックフェイズ") || descLow.contains("攻击阶段");
                    boolean isDef = prof.blocksDamageOrAttack || (isAttackTiming && (prof.removesOppSigni || prof.disruptsOppLrig));
                    if (isDef) {
                        defArtsRem++;
                        if (prof.enerCost < minDefCost) minDefCost = prof.enerCost;
                    }
                    String compact = AiAbilityClassifier.describeCompact(ref.getName(), prof);
                    lrigDeckArts.add(new LrigDeckArtsInfo(ref.getName(), ct.name(), prof.enerCost, isDef, compact));
                }
            }
            if (minDefCost == Integer.MAX_VALUE) minDefCost = 0;

            List<LaneSnapshot> ownLanes = readLanes(own, false);
            List<LaneSnapshot> oppLanes = readLanes(opp, true);
            boolean lrigProtected = (!ownTurn || guardStep)
                    && isOwnLrigDamageProtectedLive(game, rules, game.getPlayerRole(), opp);

            return new AiBoardSnapshot(turn, phase, ownTurn, guardStep,
                    ownLrigLv, ownLimit, limitUsed, ownColor, ownLrigDown,
                    ownLife, oppLife, ownHand, oppHand, ownDeck, oppDeck,
                    ownEner, oppEner, enerMap, ownLanes, oppLanes,
                    ownServants, ownTrash, oppTrash, oppLrigLv, oppLrigDown,
                    nextGrowCost, nextGrowColors, ownRecollect, handCards,
                    activeDamageBlocksThisTurn, defenseArtsUsedThisTurn,
                    lrigDeckArts, defArtsRem, minDefCost, getDeckBlueprintSummary(), lrigProtected,
                    getActiveDeckPlaybook());
        } catch (Exception e) {
            return emptySnapshot();
        }
    }

    private static List<LaneSnapshot> readLanes(PlayerField pf, boolean isOpponent) {
        List<LaneSnapshot> list = new ArrayList<>(3);
        for (SIGNIZonePosition pos : SIGNIZonePosition.values()) {
            ZoneSIGNI z = pf.getSIGNIZone(pos);
            if (z != null && z.getTopCard() != null && z.getTopCard().getCardIndex() != null) {
                CardIndex ci = z.getTopCard().getCardIndex();
                Card.IndexedInstance inst = ci.getIndexedInstance();
                String name = ci.getCardReference() != null ? ci.getCardReference().getName() : "";
                int lv = inst != null ? inst.getLevel().getValue() : 0;
                double pwr = inst != null ? inst.getPower().getValue() : 0;
                boolean down = inst != null && inst.isState(CardStateFlag.DOWNED);

                int atkFlags = (inst != null && inst.getAttackModifierFlags() != null)
                        ? inst.getAttackModifierFlags().getValue() : 0;
                boolean cantAttack = (atkFlags & AttackModifierFlag.CANT_ATTACK) != 0
                        || (isOpponent && isOppCardNeutralizedThisTurn(ci.getId()));
                boolean hasAssassin = (atkFlags & AttackModifierFlag.ASSASSIN) != 0;
                boolean hasLancer = false;
                boolean hasSLancer = false;
                boolean hasOnAttackRemoval = false;
                int crushDamage = 1;
                if ((atkFlags & AttackModifierFlag.TRIPLE_CRUSH) != 0) crushDamage = 3;
                else if ((atkFlags & AttackModifierFlag.DOUBLE_CRUSH) != 0) crushDamage = 2;

                if (inst != null && inst.getAbilityList() != null) {
                    for (Ability ab : inst.getAbilityList()) {
                        if (ab == null || ab.isDisabled()) continue;
                        StockAbility stock = ab.getSourceStockAbility();
                        if (stock instanceof StockAbilitySLancer) {
                            hasSLancer = true;
                        } else if (stock instanceof StockAbilityLancer) {
                            hasLancer = true;
                        } else if (stock instanceof StockAbilityAssassin) {
                            hasAssassin = true;
                        } else if (stock instanceof StockAbilityTripleCrush) {
                            crushDamage = Math.max(crushDamage, 3);
                        } else if (stock instanceof StockAbilityDoubleCrush) {
                            crushDamage = Math.max(crushDamage, 2);
                        }

                        if (!hasOnAttackRemoval && ab instanceof AutoAbility && ab.getActiveEvent() == GameEventId.ATTACK) {
                            if (looksLikeAttackRemovalOrDamage(ab)) {
                                hasOnAttackRemoval = true;
                            }
                        }
                    }
                }

                boolean isRise = looksLikeRiseCard(ci.getCardReference());
                list.add(new LaneSnapshot(pos, true, name, lv, pwr, down,
                        cantAttack, hasLancer, hasSLancer, hasAssassin, hasOnAttackRemoval, crushDamage, isRise));
            } else {
                list.add(new LaneSnapshot(pos, false, "", 0, 0, false));
            }
        }
        return list;
    }

    private static boolean looksLikeAttackRemovalOrDamage(Ability ab) {
        String desc = null;
        try {
            desc = ab.getCachedAbilityDescription();
        } catch (Exception ignored) {}
        if (desc == null || desc.trim().isEmpty()) {
            try {
                desc = DescriptionParser.getAbilityDescription(ab);
            } catch (Exception ignored) {}
        }
        if (desc == null || desc.isEmpty()) return false;
        String d = desc.toLowerCase();
        return d.contains("banish") || d.contains("trash") || d.contains("return")
                || d.contains("to their hand") || d.contains("to the hand")
                || d.contains("ener zone") || d.contains("bottom of") || d.contains("top of")
                || d.contains("power -") || d.contains("gets -") || d.contains("crush")
                || d.contains("バニッシュ") || d.contains("トラッシュ") || d.contains("手札に戻")
                || d.contains("エナゾーンに置") || d.contains("クラッシュ")
                || d.contains("破坏") || d.contains("废弃") || d.contains("击溃");
    }

    public static AiDecisionProvider.AiCardOption toCardOption(int idx, Card3D c3d, CardIndex ci) {
        if (ci == null && c3d != null) ci = c3d.getCardIndex();
        if (ci == null) {
            return new AiDecisionProvider.AiCardOption(idx, c3d, null, "", "", "", 0, 0, "COLORLESS",
                    true, null, false, false, false);
        }
        Card ref = ci.getCardReference();
        String name = ref != null ? ref.getName() : "";
        String img = ci.getImageSet() != null ? ci.getImageSet() : "";
        String type = ref != null && ref.getType() != null ? ref.getType().name() : "";
        int lv = ci.getIndexedInstance() != null ? ci.getIndexedInstance().getLevel().getValue()
                : (ref != null ? ref.getLevel() : 0);
        double pwr = ci.getIndexedInstance() != null ? ci.getIndexedInstance().getPower().getValue()
                : (ref != null ? ref.getPower() : 0);
        String color = "COLORLESS";
        if (ci.getIndexedInstance() != null && ci.getIndexedInstance().getColor() != null
                && ci.getIndexedInstance().getColor().getPrimaryValue() != null) {
            color = ci.getIndexedInstance().getColor().getPrimaryValue().name();
        } else if (ref != null && ref.getColor() != null && ref.getColor().getPrimaryValue() != null) {
            color = ref.getColor().getPrimaryValue().name();
        }
        boolean own = isOwnCardSafe(ci);
        CardLocation loc = ci.getLocation();
        boolean isServant = isServantCard(ci, ref, name);
        boolean hasLb = ref != null && ref.hasLifeBurst();
        boolean downed = ci.getIndexedInstance() != null && ci.getIndexedInstance().isState(CardStateFlag.DOWNED);

        boolean hasEnter = false;
        boolean hasOnAtk = false;
        boolean hasAct = false;
        boolean hasLancer = false;
        boolean hasAssassin = false;
        boolean hasDoubleCrush = false;
        if (ci.getIndexedInstance() != null && ci.getIndexedInstance().getAbilityList() != null) {
            for (Ability ab : ci.getIndexedInstance().getAbilityList()) {
                if (ab == null || ab.isDisabled()) continue;
                if (ab instanceof EnterAbility) hasEnter = true;
                else if (ab instanceof ActionAbility) hasAct = true;
                else if (ab instanceof AutoAbility && ab.getActiveEvent() == GameEventId.ATTACK) hasOnAtk = true;
                StockAbility st = ab.getSourceStockAbility();
                if (st instanceof StockAbilityLancer || st instanceof StockAbilitySLancer) hasLancer = true;
                if (st instanceof StockAbilityAssassin) hasAssassin = true;
                if (st instanceof StockAbilityDoubleCrush || st instanceof StockAbilityTripleCrush) hasDoubleCrush = true;
            }
        }
        String summary = "";
        if (ref != null && ref.getDescription() != null) {
            String raw = ref.getDescription().replace('\n', ' ').trim();
            summary = raw.length() > 140 ? raw.substring(0, 140) : raw;
        }

        boolean isRise = looksLikeRiseCard(ref);
        return new AiDecisionProvider.AiCardOption(idx, c3d, ci, name, img, type, lv, pwr, color,
                own, loc, isServant, hasLb, downed,
                hasEnter, hasOnAtk, hasAct, hasLancer, hasAssassin, hasDoubleCrush, isRise, summary);
    }

    public static boolean looksLikeRiseCard(Card ref) {
        if (ref == null || ref.getDescription() == null) return false;
        String d = ref.getDescription();
        if (!(d.contains("=R ") || d.startsWith("=R") || d.contains("【ライズ】")
                || d.toLowerCase().contains("[[rise]]"))) {
            return false;
        }
        // Exclude non-field Rise variants (e.g. WXDi-P06-034 Cu Chulainn: puts cards from trash underneath instead of Rising onto a field SIGNI)
        String firstLine = d.split("\\R", 2)[0].toLowerCase();
        boolean fromTrashOrDeck = firstLine.contains("from your trash") || firstLine.contains("from trash")
                || firstLine.contains("トラッシュから") || firstLine.contains("从你的废弃区") || firstLine.contains("从废弃区");
        boolean onFieldSigni = firstLine.contains("on top of") || firstLine.contains("put on 1 of your signi")
                || firstLine.contains("上に置") || firstLine.contains("のうえに");
        return !(fromTrashOrDeck && !onFieldSigni);
    }

    /**
     * Checks live Open!batoru rules to see if the AI player is currently protected from opponent LRIG damage
     * (e.g. Paul Bunyan LB blockNextDamage(ofLRIG), StockPlayerAbilityLRIGBarrier, Prayer for Divine Blessings,
     * CAN_BE_DAMAGED=BLOCK, or opp LRIG CAN_DEAL_DAMAGE=BLOCK) so AI NEVER wastes a Servant # Guard!
     */
    private static boolean isOwnLrigDamageProtectedLive(Game g, GameRules rules, GamePlayerRole myRole, PlayerField opp) {
        if (g == null || rules == null || myRole == null) return false;
        try {
            // 1. Check active StockPlayerAbilityLRIGBarrier on own player
            List<Ability> playerAbs = CardAbilities.getPlayerAbilities(myRole);
            if (playerAbs != null) {
                for (Ability ab : playerAbs) {
                    if (ab != null && !ab.isDisabled()
                            && ab.getSourceStockAbility() instanceof StockPlayerAbilityLRIGBarrier) {
                        return true;
                    }
                }
            }
        } catch (Exception ignored) {}

        CardIndex oppLrigCi = null;
        try {
            if (opp != null && opp.getLRIGZone() != null && opp.getLRIGZone().getTopCard() != null) {
                oppLrigCi = opp.getLRIGZone().getTopCard().getCardIndex();
            }
        } catch (Exception ignored) {}

        try {
            // 2. Check active ACTION_OVERRIDE for EventDamage from opponent's LRIG (catches blockNextDamage(ofLRIG)!)
            if (oppLrigCi != null) {
                EventDamage probe = new EventDamage(myRole, oppLrigCi, null);
                OverrideResult ov = OverrideAction.findActiveOverrideActions(myRole, null, probe);
                if (ov != null && !ov.isEmpty()) {
                    return true;
                }
            }
        } catch (Exception ignored) {}

        try {
            // 3. Check CAN_BE_DAMAGED player rule check
            Object dmgState = rules.getPlayerRuleChecks(myRole)
                    .getRuleCheck(PlayerRuleCheckType.CAN_BE_DAMAGED)
                    .check(myRole, oppLrigCi);
            if (dmgState == RuleCheckState.BLOCK) {
                return true;
            }
        } catch (Exception ignored) {}

        try {
            // 4. Check opponent LRIG's CAN_DEAL_DAMAGE card rule check
            if (oppLrigCi != null && oppLrigCi.getIndexedInstance() != null) {
                Object dealState = oppLrigCi.getIndexedInstance().getRCRegistry()
                        .getRuleCheck(CardRuleCheckType.CAN_DEAL_DAMAGE)
                        .check(oppLrigCi, (Ability) null);
                if (dealState == RuleCheckState.BLOCK) {
                    return true;
                }
            }
        } catch (Exception ignored) {}

        return false;
    }

    private static boolean isOwnCardSafe(CardIndex ci) {
        try {
            Game g = Game.getCurrentGame();
            if (g != null && g.getPlayerRole() != null) {
                GamePlayerRole owner = ci.getCurrentOwnerSafe();
                return owner == g.getPlayerRole();
            }
        } catch (Exception ignored) {}
        return true;
    }

    public static boolean isServantCard(CardIndex ci, Card ref, String name) {
        if (ci != null && ci.getIndexedInstance() != null && ci.getIndexedInstance().isState(CardStateFlag.CAN_GUARD)) {
            return true;
        }
        return name != null && name.toLowerCase().contains("servant");
    }

    public static AiBoardSnapshot emptySnapshot() {
        return new AiBoardSnapshot(0, GamePhase.MAIN, false, false,
                0, 0, 0, "COLORLESS", false,
                7, 7, 5, 5, 30, 30, 0, 0,
                new EnumMap<>(CardColor.class), new ArrayList<>(), new ArrayList<>());
    }

    private AiStateSerializer() {}
}
