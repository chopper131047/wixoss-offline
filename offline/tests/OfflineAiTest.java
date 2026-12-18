import offline.ai.AiAbilityClassifier;
import offline.ai.AiAbilityClassifier.AbilityProfile;
import offline.ai.AiBoardEvaluator;
import offline.ai.AiDeckAnalyzer;
import offline.ai.AiDeckPlaybook;
import offline.ai.AiDeckPlaybook.ArtsTimingRole;
import offline.ai.AiDeckPlaybook.DeckMechanic;
import offline.ai.AiDeckPlaybook.PlaybookSource;
import offline.ai.AiDecisionProvider;
import offline.ai.AiDecisionProvider.AiCardOption;
import offline.ai.AiDecisionProvider.AiCatalogOption;
import offline.ai.AiDecisionProvider.AiFreeAction;
import offline.ai.AiDecisionProvider.AiPromptContext;
import offline.ai.AiDecisionProvider.AiZoneOption;
import offline.ai.AiDecisionProvider.FreeActionKind;
import offline.ai.AiDecisionProvider.PromptKind;
import offline.ai.AiDifficulty;
import offline.ai.AiMainPhasePlanner;
import offline.ai.AiMainPhasePlanner.LanePlan;
import offline.ai.AiStateSerializer;
import offline.ai.AiStateSerializer.AiBoardSnapshot;
import offline.ai.AiStateSerializer.LaneSnapshot;
import offline.ai.AiStateSerializer.LrigDeckArtsInfo;
import offline.ai.AiTurnLookahead;
import offline.ai.AiTurnLookahead.StrategicStance;
import offline.ai.AiTurnLookahead.TurnPlan;
import offline.ai.HeuristicDecisionProvider;
import offline.ai.LlmDecisionProvider;
import offline.ai.LlmDecisionProvider.LlmChoiceResult;
import offline.ai.LlmPromptAndProtocol;
import offline.common.JsonUtil;
import offline.server.DeckFileLoader;
import open.batoru.core.gameplay.GameConst.CardLocation;
import open.batoru.core.gameplay.GameConst.GamePhase;
import open.batoru.core.gameplay.GameConst.SIGNIZonePosition;
import open.batoru.core.gameplay.pickers.TargetFilter.TargetHint;
import open.batoru.data.CardConst.CardColor;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

/**
 * Unit tests for Phase 2 Tactical Heuristic AI (AiBoardEvaluator, HeuristicDecisionProvider, AiBoardSnapshot JSON).
 */
public final class OfflineAiTest {

    private static int assertions = 0;

    private static void assertTrue(boolean cond, String msg) {
        assertions++;
        if (!cond) throw new AssertionError("FAILED: " + msg);
    }

    private static void assertEquals(Object expected, Object actual, String msg) {
        assertions++;
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError("FAILED: " + msg + " | expected=" + expected + " actual=" + actual);
        }
    }

    public static void main(String[] args) throws Exception {
        testMulliganAndEnerScoring();
        testSigniLanePlacement();
        testTargetHintScoring();
        testGuardAndDefenseAwareness();
        testHeuristicDecisionProvider();
        testAbilityUsefulnessAndRecollect();
        testLookTopToHandAndCostReduction();
        testThreeLaneLimitOptimizer();
        testAbilityClassifierAndMainSequencing();
        testDefenseThreatAndSmartBuffTargeting();
        testDefenseAntiDoubleTargetAndArtsBudget();
        testCardRetentionPreGrowAndDuplicates();
        testNoWastefulOrRedundantActionAbilities();
        testEarlyArtsPatienceAndExchangeEnhance();
        testSmartAcceCatalogAndTargetSelection();
        testSmartAttackOrdering();
        testLlmResponseParserAndFallback();
        testTurnPlanAndTwoTurnLookahead();
        testExchangeEnhanceGiganticSalvoAndSesameOil();
        testRilTacticsAndLrigGuardProtection();
        testDeckAnalyzerStaticAndCacheRoundtrip();
        testUniversalMechanicsAndMainPhaseShield();
        testPlaybookGuidedMicroChoices();
        testCardTextPromptAndOverlayLlmSchemas();
        testEmblemArtsFirstPlayAndDefenseArtsAttackGuard();
        testCompactJsonSerialization();
        testJsonUtil();
        testRiseBaseSelectionAndLanePlanning();
        testOptionalMoveLoopGuard();

        System.out.println("============================================");
        System.out.println("ALL AI UNIT TESTS PASSED (" + assertions + " assertions)!");
        System.out.println("============================================");
    }

    private static AiBoardSnapshot makeBoard(int lrigLv, int ownLife, int oppLife, int ownEner,
                                             List<LaneSnapshot> ownLanes, List<LaneSnapshot> oppLanes) {
        Map<CardColor, Integer> enerByColor = new EnumMap<>(CardColor.class);
        enerByColor.put(CardColor.RED, 0);
        enerByColor.put(CardColor.BLUE, ownEner);
        return new AiBoardSnapshot(3, GamePhase.MAIN, true, false,
                lrigLv, 6.0, 2, "RED", false,
                ownLife, oppLife, 5, 5, 25, 25, ownEner, 3,
                enerByColor, ownLanes, oppLanes);
    }

    private static AiCardOption card(int idx, String name, String type, int lv, double pwr,
                                     String color, boolean own, boolean servant, boolean downed) {
        return new AiCardOption(idx, null, null, name, "TEST-" + idx, type, lv, pwr, color,
                own, CardLocation.HAND, servant, false, downed);
    }

    private static void testMulliganAndEnerScoring() {
        AiBoardSnapshot st = makeBoard(1, 7, 7, 1, Collections.emptyList(), Collections.emptyList());

        AiCardOption lv1 = card(0, "Lv1 SIGNI", "SIGNI", 1, 3000, "RED", true, false, false);
        AiCardOption lv3 = card(1, "Lv3 SIGNI", "SIGNI", 3, 12000, "RED", true, false, false);
        AiCardOption serv = card(2, "Servant #", "SIGNI", 1, 2000, "COLORLESS", true, true, false);

        assertTrue(AiBoardEvaluator.scoreMulliganReturn(st, lv3) > 0, "Mulligan returns Lv3 SIGNI");
        assertTrue(AiBoardEvaluator.scoreMulliganReturn(st, lv1) < 0, "Mulligan keeps Lv1 SIGNI");
        assertTrue(AiBoardEvaluator.scoreMulliganReturn(st, serv) < 0, "Mulligan keeps Servant");

        // Ener Charge: RED Lv3 should outscore Servant and playable RED Lv1
        double enerLv3 = AiBoardEvaluator.scoreEnerCharge(st, lv3);
        double enerServ = AiBoardEvaluator.scoreEnerCharge(st, serv);
        double enerLv1 = AiBoardEvaluator.scoreEnerCharge(st, lv1);
        assertTrue(enerLv3 > enerLv1, "Ener charge prefers unplayable Lv3 over playable Lv1");
        assertTrue(enerLv3 > enerServ, "Ener charge avoids Servant");
        System.out.println("[PASS] testMulliganAndEnerScoring");
    }

    private static void testSigniLanePlacement() {
        List<LaneSnapshot> ownLanes = Arrays.asList(
                new LaneSnapshot(SIGNIZonePosition.LEFT, true, "Existing", 2, 8000, false),
                new LaneSnapshot(SIGNIZonePosition.CENTER, false, "", 0, 0, false),
                new LaneSnapshot(SIGNIZonePosition.RIGHT, false, "", 0, 0, false)
        );
        // Remember getOppLane uses getOppositeSIGNIPosition:
        // Own CENTER faces Opp CENTER; Own RIGHT faces Opp LEFT; Own LEFT faces Opp RIGHT
        List<LaneSnapshot> oppLanes = Arrays.asList(
                new LaneSnapshot(SIGNIZonePosition.LEFT, true, "StrongOpp", 3, 12000, false), // faces own RIGHT
                new LaneSnapshot(SIGNIZonePosition.CENTER, false, "", 0, 0, false),            // faces own CENTER (OPEN!)
                new LaneSnapshot(SIGNIZonePosition.RIGHT, true, "WeakOpp", 1, 3000, false)     // faces own LEFT
        );
        AiBoardSnapshot st = makeBoard(2, 5, 2, 3, ownLanes, oppLanes);

        AiCardOption midSigni = card(0, "MidSIGNI", "SIGNI", 2, 8000, "RED", true, false, false);
        double scoreOpenCenter = AiBoardEvaluator.scoreSigniPlay(st, midSigni, SIGNIZonePosition.CENTER, AiDifficulty.HARD);
        double scoreBlockedRight = AiBoardEvaluator.scoreSigniPlay(st, midSigni, SIGNIZonePosition.RIGHT, AiDifficulty.HARD);
        double scoreReplaceLeft = AiBoardEvaluator.scoreSigniPlay(st, midSigni, SIGNIZonePosition.LEFT, AiDifficulty.HARD);

        assertTrue(scoreOpenCenter > scoreBlockedRight, "Prefers open lane (direct damage) over strong blocker");
        assertTrue(scoreOpenCenter > 0 && scoreReplaceLeft < 0, "Refuses pointless equal-power replacement");
        System.out.println("[PASS] testSigniLanePlacement");
    }

    private static void testTargetHintScoring() {
        AiBoardSnapshot st = makeBoard(3, 5, 5, 4, Collections.emptyList(), Collections.emptyList());
        AiCardOption oppWeak = card(0, "OppWeak", "SIGNI", 1, 3000, "BLUE", false, false, true);
        AiCardOption oppBoss = card(1, "OppBoss", "SIGNI", 3, 12000, "BLUE", false, false, false);
        AiCardOption ownWeak = card(2, "OwnWeak", "SIGNI", 1, 2000, "RED", true, false, false);
        AiCardOption ownBoss = card(3, "OwnBoss", "SIGNI", 3, 12000, "RED", true, false, false);

        assertTrue(AiBoardEvaluator.scoreTargetCard(st, oppBoss, TargetHint.BANISH)
                > AiBoardEvaluator.scoreTargetCard(st, oppWeak, TargetHint.BANISH),
                "BANISH targets strongest upright opponent SIGNI");
        assertTrue(AiBoardEvaluator.scoreTargetCard(st, ownBoss, TargetHint.ATTACH)
                > AiBoardEvaluator.scoreTargetCard(st, ownWeak, TargetHint.ATTACH),
                "ATTACH targets strongest own SIGNI");
        assertTrue(AiBoardEvaluator.scoreTargetCard(st, ownWeak, TargetHint.TRASH)
                > AiBoardEvaluator.scoreTargetCard(st, ownBoss, TargetHint.TRASH),
                "Forced own-TRASH sacrifices weakest own SIGNI");
        System.out.println("[PASS] testTargetHintScoring");
    }

    private static void testGuardAndDefenseAwareness() {
        List<LaneSnapshot> fullOwnWall = Arrays.asList(
                new LaneSnapshot(SIGNIZonePosition.LEFT, true, "W1", 2, 8000, false),
                new LaneSnapshot(SIGNIZonePosition.CENTER, true, "W2", 2, 8000, false),
                new LaneSnapshot(SIGNIZonePosition.RIGHT, true, "W3", 2, 8000, false)
        );
        List<LaneSnapshot> vanillaOppAttackers = Arrays.asList(
                new LaneSnapshot(SIGNIZonePosition.LEFT, true, "A1", 3, 12000, false),
                new LaneSnapshot(SIGNIZonePosition.CENTER, true, "A2", 3, 12000, false),
                new LaneSnapshot(SIGNIZonePosition.RIGHT, true, "A3", 3, 12000, false)
        );
        List<LaneSnapshot> lethalAbilityOppAttackers = Arrays.asList(
                new LaneSnapshot(SIGNIZonePosition.LEFT, true, "Lancer", 3, 12000, false, false, true, false, false, false, 1),
                new LaneSnapshot(SIGNIZonePosition.CENTER, true, "Assassin", 2, 5000, false, false, false, false, true, false, 1),
                new LaneSnapshot(SIGNIZonePosition.RIGHT, true, "OnAtkBanish", 3, 10000, false, false, false, false, false, true, 1)
        );
        List<LaneSnapshot> sLancerOpp = Arrays.asList(
                new LaneSnapshot(SIGNIZonePosition.LEFT, true, "SLancer", 3, 10000, false, false, false, true, false, false, 1),
                new LaneSnapshot(SIGNIZonePosition.CENTER, false, "", 0, 0, false),
                new LaneSnapshot(SIGNIZonePosition.RIGHT, false, "", 0, 0, false)
        );

        AiBoardSnapshot openLaneLowLife = makeBoard(3, 2, 5, 3, Collections.emptyList(), vanillaOppAttackers);
        AiBoardSnapshot blockedVanillaLowLife = makeBoard(3, 2, 5, 3, fullOwnWall, vanillaOppAttackers);
        AiBoardSnapshot blockedAbilitiesBoard = makeBoard(3, 4, 5, 3, fullOwnWall, lethalAbilityOppAttackers);
        AiBoardSnapshot blockedSLancerLowLife = makeBoard(3, 2, 5, 3, fullOwnWall, sLancerOpp);
        AiBoardSnapshot healthy = makeBoard(3, 7, 5, 3, Collections.emptyList(), vanillaOppAttackers);
        AiBoardSnapshot lethal = makeBoard(3, 5, 1, 3, Collections.emptyList(), Collections.emptyList());

        // Always Guard at any Life Cloth & difficulty
        assertTrue(AiBoardEvaluator.shouldGuard(openLaneLowLife, AiDifficulty.NORMAL), "Normal Guards at 2 Life");
        assertTrue(AiBoardEvaluator.shouldGuard(healthy, AiDifficulty.EASY), "Easy always Guards even at 7 Life");
        assertTrue(AiBoardEvaluator.shouldGuard(healthy, AiDifficulty.HARD), "Hard always Guards even at 7 Life");

        // Defense Cut-In checks real Life Cloth damage threats, not just upright SIGNI count
        assertEquals(0, AiBoardEvaluator.estimateIncomingSigniDamage(blockedVanillaLowLife),
                "Blocked vanilla SIGNI deal 0 Life Cloth damage");
        assertTrue(!AiBoardEvaluator.shouldUseDefensiveCutIn(blockedVanillaLowLife, AiDifficulty.HARD),
                "Does NOT waste Defense Cut-In when all opposing SIGNI are blocked with 0 damage-through");
        assertEquals(3, AiBoardEvaluator.estimateIncomingSigniDamage(blockedAbilitiesBoard),
                "Counts Lancer + Assassin + On-Attack Removal through blockers");
        assertTrue(AiBoardEvaluator.shouldUseDefensiveCutIn(blockedAbilitiesBoard, AiDifficulty.NORMAL),
                "Defends when Lancer/Assassin/On-Attack Removal threatens 3 damage");
        assertEquals(1, AiBoardEvaluator.estimateIncomingSigniDamage(blockedSLancerLowLife),
                "Counts S-Lancer when opp power >= own blocker power");
        assertTrue(AiBoardEvaluator.shouldUseDefensiveCutIn(blockedSLancerLowLife, AiDifficulty.NORMAL),
                "Defends against S-Lancer at 2 Life");
        assertTrue(AiBoardEvaluator.shouldUseDefensiveCutIn(openLaneLowLife, AiDifficulty.HARD),
                "Hard uses Defensive Cut-In against open-lane attackers");
        assertTrue(!AiBoardEvaluator.shouldUseDefensiveCutIn(openLaneLowLife, AiDifficulty.EASY),
                "Easy skips Defensive Cut-In");
        assertEquals(0, AiBoardEvaluator.calculateEnerReserve(lethal, AiDifficulty.HARD),
                "Hard drops Ener reserve during lethal window");
        assertTrue(AiBoardEvaluator.calculateEnerReserve(openLaneLowLife, AiDifficulty.HARD) >= 2,
                "Hard reserves Ener when defending at low life");
        System.out.println("[PASS] testGuardAndDefenseAwareness");
    }

    private static void testHeuristicDecisionProvider() {
        AiBoardSnapshot st = makeBoard(1, 5, 5, 2, Collections.emptyList(), Collections.emptyList());
        AiDecisionProvider ai = new HeuristicDecisionProvider(AiDifficulty.HARD, new Random(42L));

        AiFreeAction pass = AiFreeAction.pass("done");
        AiFreeAction play = new AiFreeAction(FreeActionKind.PLAY_SIGNI, "Play Lv1", null, null, null, SIGNIZonePosition.CENTER, 80.0);
        AiFreeAction chosen = ai.chooseFreeAction(st, Arrays.asList(pass, play));
        assertEquals(FreeActionKind.PLAY_SIGNI, chosen.kind, "Picks highest-scoring free action over PASS");

        List<AiCardOption> hand = Arrays.asList(
                card(0, "Lv1", "SIGNI", 1, 3000, "RED", true, false, false),
                card(1, "Lv3", "SIGNI", 3, 12000, "RED", true, false, false)
        );
        List<Integer> mullPicks = ai.chooseCardIndices(st, new AiPromptContext(PromptKind.MULLIGAN, "Mulligan", "", null, true), hand, 0, 2);
        assertEquals(Collections.singletonList(1), mullPicks, "Mulligan picks only Lv3 to return, keeping Lv1");

        List<Integer> modes = ai.chooseModeIndices(st, new AiPromptContext(PromptKind.CHOICE_MODE, "Mode", "", null, false),
                Arrays.asList("Mode A", "Mode B", "Mode C"), 1, 2);
        assertEquals(2, modes.size(), "Modal choice selects up to maxPicks");

        int costId = ai.chooseCostIndex(st, new AiPromptContext(PromptKind.CHOICE_COST, "Cost", "", null, false),
                Arrays.asList(0, 1), false);
        assertEquals(0, costId, "Picks first payable cost");
        System.out.println("[PASS] testHeuristicDecisionProvider");
    }

    private static void testAbilityUsefulnessAndRecollect() {
        List<LaneSnapshot> weakOppLanes = Arrays.asList(
                new LaneSnapshot(SIGNIZonePosition.LEFT, true, "WeakSIGNI", 1, 3000, false),
                new LaneSnapshot(SIGNIZonePosition.CENTER, false, "", 0, 0, false),
                new LaneSnapshot(SIGNIZonePosition.RIGHT, false, "", 0, 0, false)
        );
        List<LaneSnapshot> strongOppLanes = Arrays.asList(
                new LaneSnapshot(SIGNIZonePosition.LEFT, true, "BossSIGNI", 3, 12000, false),
                new LaneSnapshot(SIGNIZonePosition.CENTER, false, "", 0, 0, false),
                new LaneSnapshot(SIGNIZonePosition.RIGHT, false, "", 0, 0, false)
        );
        AiBoardSnapshot mainWeak = makeBoard(2, 5, 5, 4, Collections.emptyList(), weakOppLanes);
        AiBoardSnapshot mainStrong = makeBoard(2, 5, 5, 4, Collections.emptyList(), strongOppLanes);
        AiBoardSnapshot defBoard = new AiBoardSnapshot(4, GamePhase.ATTACK_DEF, false, false,
                2, 6.0, 2, "GREEN", false, 3, 5, 4, 4, 22, 22, 4, 3,
                new EnumMap<>(CardColor.class), Collections.emptyList(), strongOppLanes);
        AiBoardSnapshot turn1Board = new AiBoardSnapshot(1, GamePhase.MAIN, true, false,
                1, 2.0, 1, "GREEN", false, 7, 7, 4, 5, 30, 30, 1, 0,
                new EnumMap<>(CardColor.class), Collections.emptyList(), Collections.emptyList());

        // 1. WX26-P2-007 Gigantic Salvo (Recollect-only!) -> blocked when Recollect < 4, allowed when >= 4
        String giganticSalvo = "&E4 or more@0 Target your center LRIG, and until end of turn, it gains:@>@A @[Exceed 1]@: ...";
        assertTrue(!AiBoardEvaluator.isAbilityUsefulForBoard(mainWeak, giganticSalvo, true, false, false, false, 3),
                "WX26-P2-007 blocked when Recollect < 4");
        assertTrue(AiBoardEvaluator.isAbilityUsefulForBoard(mainWeak, giganticSalvo, true, true, false, false, 3),
                "WX26-P2-007 allowed when Recollect >= 4");

        // 2. WX26-P1-008 Veggie Barrier (has base modes before &E4) -> allowed even when Recollect < 4
        String veggieBarrier = "@[@|Choose 1 of the following:|@]@\n$$1 Target 1 of your opponent's LRIG or SIGNI, and this turn, the next time it attacks, disable that attack.\n$$2 Shuffle all cards from your trash into the deck, and [[Ener Charge 2]].\n&E4 or more@0 Additionally...";
        assertTrue(AiBoardEvaluator.isAbilityUsefulForBoard(defBoard, veggieBarrier, true, false, true, false, 3),
                "WX26-P1-008 allowed when Recollect < 4 because it has base modes");

        // 3. Modal choice scoring on WX26-P1-008 during ATTACK_DEF -> picks Mode 1 (disable attack) over Mode 2
        AiDecisionProvider ai = new HeuristicDecisionProvider(AiDifficulty.HARD, new Random(1L));
        List<String> veggieModes = Arrays.asList(
                "Target 1 of your opponent's LRIG or SIGNI, and this turn, the next time it attacks, disable that attack.",
                "Shuffle all cards from your trash into the deck, and Ener Charge 2."
        );
        List<Integer> pickedMode = ai.chooseModeIndices(defBoard,
                new AiPromptContext(PromptKind.CHOICE_MODE, "Choose Mode", "", null, false), veggieModes, 1, 1);
        assertEquals(Collections.singletonList(0), pickedMode, "Veggie Barrier picks Disable Attack in ATTACK_DEF");

        // 4. Learning from the Past (power 10000 or more, Recollect < 4) -> blocked vs 3000 SIGNI, allowed vs 12000 SIGNI
        String learningPast = "Target 1 of your opponent's SIGNI with power 10000 or more, and banish it.\n&E4 or more@0 Additionally, block damage.";
        assertTrue(!AiBoardEvaluator.isAbilityUsefulForBoard(mainWeak, learningPast, true, false, true, false, 0),
                "Power >= 10000 removal blocked when opp max power is 3000");
        assertTrue(AiBoardEvaluator.isAbilityUsefulForBoard(mainStrong, learningPast, true, false, true, false, 0),
                "Power >= 10000 removal allowed when opp has 12000 SIGNI");

        // 5. Prayer for Divine Blessings -> blocked on AI's own ATTACK_PRE, allowed on ATTACK_DEF
        String prayer = "While using this ARTS, you may put 1 green ARTS... This turn, the next time you would be damaged and the next time after that, instead you aren't damaged.";
        assertTrue(!AiBoardEvaluator.isAbilityUsefulForBoard(mainStrong, prayer, false, false, false, true, 0),
                "Pure damage-block ARTS blocked during AI's own ATTACK_PRE");
        assertTrue(AiBoardEvaluator.isAbilityUsefulForBoard(defBoard, prayer, false, false, true, false, 0),
                "Pure damage-block ARTS allowed during ATTACK_DEF");

        // 6. Optional Lancer Enter buff (WX26-P1-099) skipped on Turn 1 going first
        boolean turn1Lancer = ai.chooseYesNo(turn1Board, new AiPromptContext(
                PromptKind.CHOICE_YES_NO, "Activate effect?",
                "Put 1 Cooking SIGNI from your ener zone into the trash: Until end of turn, this SIGNI gains Lancer (SIGNI with power 3000 or less).",
                null, true));
        assertTrue(!turn1Lancer, "Declines paying Ener for Lancer on Turn 1 going first");

        System.out.println("[PASS] testAbilityUsefulnessAndRecollect");
    }

    private static void testCompactJsonSerialization() {
        List<LaneSnapshot> own = Arrays.asList(
                new LaneSnapshot(SIGNIZonePosition.LEFT, true, "Ril\"Test\"", 2, 8000, false),
                new LaneSnapshot(SIGNIZonePosition.CENTER, false, "", 0, 0, false),
                new LaneSnapshot(SIGNIZonePosition.RIGHT, false, "", 0, 0, false)
        );
        AiBoardSnapshot st = makeBoard(2, 6, 4, 3, own, Collections.emptyList());
        String json = st.toCompactJson();
        assertTrue(json.startsWith("{") && json.endsWith("}"), "JSON wrapped in braces");
        assertTrue(json.contains("\"turn\":3") && json.contains("\"phase\":\"MAIN\""), "JSON contains turn and phase");
        assertTrue(json.contains("\"lrigLv\":2") && json.contains("Ril\\\"Test\\\""), "JSON escapes card name quotes cleanly");
        System.out.println("[PASS] testCompactJsonSerialization");
    }

    private static void testLookTopToHandAndCostReduction() {
        AiBoardSnapshot st = new AiBoardSnapshot(3, GamePhase.MAIN, true, false,
                2, 5.0, 2, "RED", false, 5, 5, 4, 4, 24, 24, 5, 4,
                new EnumMap<>(CardColor.class), Collections.emptyList(), Collections.emptyList(),
                0, 3, 2, 2, false, 2, new EnumMap<>(CardColor.class), 2, Collections.emptyList());
        AiDecisionProvider ai = new HeuristicDecisionProvider(AiDifficulty.HARD, new Random(1L));

        // Bug 2.1: WX26-P1-069 Look top 5, add up to 1 to hand (minPicks=0, maxPicks=1, TargetHint.HAND, location=LOOKED)
        List<AiCardOption> looked = Arrays.asList(
                new AiCardOption(0, null, null, "Valor Lv1", "WX26-P1-075", "SIGNI", 1, 3000, "RED",
                        true, CardLocation.LOOKED, false, false, false, true, false, false, false, false, false, ""),
                new AiCardOption(1, null, null, "Servant #", "WXDi-P05-056", "SIGNI", 1, 3000, "COLORLESS",
                        true, CardLocation.LOOKED, true, true, false),
                new AiCardOption(2, null, null, "Valor Lv2", "WX26-P1-080", "SIGNI", 2, 8000, "RED",
                        true, CardLocation.LOOKED, false, false, false, true, false, false, false, false, false, "")
        );
        AiPromptContext lookCtx = new AiPromptContext(PromptKind.SEARCH_DECK, "Look at top 5",
                "Look at the top 5 cards of your deck, add up to 1 to your hand.", TargetHint.HAND, true);
        List<Integer> picked = ai.chooseCardIndices(st, lookCtx, looked, 0, 1);
        assertEquals(1, picked.size(), "Bug 2.1: MUST pick 1 card from Look-top-5 instead of picking 0!");
        assertEquals(Integer.valueOf(1), picked.get(0), "Bug 2.1: Picks Servant when holding 0 Servants in hand!");

        // Bug 2.2: WX26-P1-003 Heated Headlong Rush Bet 3 Coins to reduce 1 Colorless Ener when full cost is payable (canSkip=true)
        AiPromptContext betReduceCtx = new AiPromptContext(PromptKind.CHOICE_COST, "Use Bet?",
                "If you bet, the use cost of this ARTS is reduced by 1 Colorless.", null, true, true);
        int costSkip = ai.chooseCostIndex(st, betReduceCtx, Collections.singletonList(0), true);
        assertEquals(-1, costSkip, "Bug 2.2: Skips Bet cost-reduction when Ener is already abundant (canSkip=true)");

        // When canSkip == false (cannot afford without Bet), MUST pay cost 0!
        int costMust = ai.chooseCostIndex(st, betReduceCtx, Collections.singletonList(0), false);
        assertEquals(0, costMust, "Bug 2.2: Pays Bet cost-reduction when mandatory (canSkip=false)");

        // Yes/No Bet-to-reduce prompt should also return false when Ener is sufficient
        boolean betYesNo = ai.chooseYesNo(st, new AiPromptContext(PromptKind.CHOICE_YES_NO, "Pay reduction cost?",
                "Reduce cost by 1?", null, true, true));
        assertTrue(!betYesNo, "Bug 2.2: Declines optional Yes/No cost reduction when Ener is abundant");

        System.out.println("[PASS] testLookTopToHandAndCostReduction");
    }

    private static void testThreeLaneLimitOptimizer() {
        List<LaneSnapshot> oppLanes = Arrays.asList(
                new LaneSnapshot(SIGNIZonePosition.LEFT, true, "OppWall", 3, 15000, false),
                new LaneSnapshot(SIGNIZonePosition.CENTER, true, "OppMid", 2, 7000, false),
                new LaneSnapshot(SIGNIZonePosition.RIGHT, false, "", 0, 0, false)
        );
        AiBoardSnapshot st = new AiBoardSnapshot(5, GamePhase.MAIN, true, false,
                3, 6.0, 0, "RED", false, 5, 4, 4, 4, 20, 20, 4, 4,
                new EnumMap<>(CardColor.class), Collections.emptyList(), oppLanes,
                0, 5, 5, 3, false, 0, new EnumMap<>(CardColor.class), 3, Collections.emptyList());

        // Hand has Lv3 (12000), Lv2 Assassin (5000), Lv1 DoubleCrush (3000), Lv1 Vanilla (2000) -> Limit 6!
        // Note: opp LEFT faces own RIGHT; opp CENTER faces own CENTER; opp RIGHT (empty) faces own LEFT!
        List<AiCardOption> hand = Arrays.asList(
                new AiCardOption(0, null, null, "Boss Lv3", "C0", "SIGNI", 3, 12000, "RED",
                        true, CardLocation.HAND, false, false, false, true, false, false, true, false, false, ""),
                new AiCardOption(1, null, null, "Assassin Lv2", "C1", "SIGNI", 2, 5000, "RED",
                        true, CardLocation.HAND, false, false, false, false, false, false, false, true, false, ""),
                new AiCardOption(2, null, null, "DC Lv1", "C2", "SIGNI", 1, 3000, "RED",
                        true, CardLocation.HAND, false, false, false, false, false, false, false, false, true, ""),
                new AiCardOption(3, null, null, "Vanilla Lv1", "C3", "SIGNI", 1, 2000, "RED",
                        true, CardLocation.HAND, false, false, false)
        );

        LanePlan plan = AiMainPhasePlanner.computeOptimalLanePlan(st, hand, AiDifficulty.HARD);
        assertEquals(3, plan.plannedPlays.size(), "3-Lane optimizer fills all 3 lanes within Limit 6");
        assertTrue(plan.plannedPlays.containsKey(0) && plan.plannedPlays.containsKey(1) && plan.plannedPlays.containsKey(2),
                "Picks {Lv3, Lv2 Assassin, Lv1 DoubleCrush} (sum=6) instead of Vanilla Lv1");
        assertEquals(SIGNIZonePosition.LEFT, plan.plannedPlays.get(2),
                "Places Double Crush Lv1 into open lane (LEFT faces opp RIGHT empty)");
        assertEquals(SIGNIZonePosition.RIGHT, plan.plannedPlays.get(1),
                "Places Assassin Lv2 facing OppWall 12000 (RIGHT faces opp LEFT)");
        assertEquals(SIGNIZonePosition.CENTER, plan.plannedPlays.get(0),
                "Places Lancer Lv3 facing OppMid 7000 (CENTER faces opp CENTER)");
        System.out.println("[PASS] testThreeLaneLimitOptimizer");
    }

    private static void testAbilityClassifierAndMainSequencing() {
        Map<CardColor, Integer> growNeed = new EnumMap<>(CardColor.class);
        growNeed.put(CardColor.RED, 2);
        Map<CardColor, Integer> ownEner = new EnumMap<>(CardColor.class);
        ownEner.put(CardColor.RED, 2);

        // Lv2 LRIG with exactly 2 Red Ener (needed for Lv3 Grow next turn!) and 5 Life
        AiBoardSnapshot stTightGrow = new AiBoardSnapshot(3, GamePhase.MAIN, true, false,
                2, 5.0, 0, "RED", false, 5, 5, 4, 4, 24, 24, 2, 2,
                ownEner, Collections.emptyList(), Collections.emptyList(),
                1, 2, 2, 2, false, 2, growNeed, 1, Collections.emptyList());

        assertEquals(2, AiBoardEvaluator.calculateEnerReserve(stTightGrow, AiDifficulty.HARD),
                "HARD reserves exact nextGrowEnerCost (2) when LRIG < Lv3");

        Map<CardColor, Integer> red1 = new EnumMap<>(CardColor.class);
        red1.put(CardColor.RED, 1);
        AbilityProfile minorBuff = AiAbilityClassifier.classifyText("Target 1 of your SIGNI, power +2000.",
                1, red1, 0, 0, 0, false, false, false, false, true, false, false);
        double buffScore = AiMainPhasePlanner.scoreMainPhaseAbility(stTightGrow, minorBuff, false, AiDifficulty.HARD);
        assertTrue(buffScore < 0.0, "Blocks spending critical Red Grow Ener on minor Spell before Lv3 Grow");

        // With plenty of Ener (5 Red), Draw 2 + Limit Upper should outscore playing a vanilla SIGNI
        Map<CardColor, Integer> richEner = new EnumMap<>(CardColor.class);
        richEner.put(CardColor.RED, 5);
        AiBoardSnapshot stRich = new AiBoardSnapshot(4, GamePhase.MAIN, true, false,
                2, 5.0, 0, "RED", false, 5, 5, 4, 4, 24, 24, 5, 3,
                richEner, Collections.emptyList(), Collections.emptyList(),
                1, 2, 2, 2, false, 2, growNeed, 1, Collections.emptyList());

        AbilityProfile drawEnhance = AiAbilityClassifier.classifyText("Draw 2 cards. Put 1 Limit Upper onto your LRIG zone.",
                0, null, 0, 0, 0, false, false, false, true, false, false, false);
        double drawScore = AiMainPhasePlanner.scoreMainPhaseAbility(stRich, drawEnhance, true, AiDifficulty.HARD);
        assertTrue(drawScore > 120.0, "0-cost Draw 2 + Limit Upper scores > 120 so AI sequences it BEFORE dumping SIGNI");
        System.out.println("[PASS] testAbilityClassifierAndMainSequencing");
    }

    private static void testDefenseThreatAndSmartBuffTargeting() {
        // Own CENTER blocks Opp CENTER (12000 vanilla -> 0 dmg); Opp LEFT (3000) faces Own RIGHT (empty -> 1 dmg)!
        List<LaneSnapshot> ownLanes = Arrays.asList(
                new LaneSnapshot(SIGNIZonePosition.LEFT, true, "OwnLeft", 2, 5000, false),
                new LaneSnapshot(SIGNIZonePosition.CENTER, true, "OwnMid", 2, 8000, false),
                new LaneSnapshot(SIGNIZonePosition.RIGHT, false, "", 0, 0, false)
        );
        List<LaneSnapshot> oppLanes = Arrays.asList(
                new LaneSnapshot(SIGNIZonePosition.LEFT, true, "OppOpen", 1, 3000, false),
                new LaneSnapshot(SIGNIZonePosition.CENTER, true, "OppBlocked", 3, 12000, false),
                new LaneSnapshot(SIGNIZonePosition.RIGHT, true, "OppBig", 3, 8000, false)
        );
        AiBoardSnapshot defState = new AiBoardSnapshot(5, GamePhase.ATTACK_DEF, false, false,
                3, 6.0, 4, "RED", false, 3, 4, 4, 4, 20, 20, 4, 4,
                new EnumMap<>(CardColor.class), ownLanes, oppLanes);

        AiCardOption oppOpenCard = new AiCardOption(0, null, null, "OppOpen", "O1", "SIGNI", 1, 3000, "GREEN",
                false, CardLocation.SIGNI_LEFT, false, false, false);
        AiCardOption oppBlockedCard = new AiCardOption(1, null, null, "OppBlocked", "O2", "SIGNI", 3, 12000, "GREEN",
                false, CardLocation.SIGNI_CENTER, false, false, false);

        double sOpen = AiBoardEvaluator.scoreTargetCard(defState, null, oppOpenCard, TargetHint.BANISH);
        double sBlocked = AiBoardEvaluator.scoreTargetCard(defState, null, oppBlockedCard, TargetHint.BANISH);
        assertTrue(sOpen > sBlocked, "Defense Step targets open-lane 3000 SIGNI (1 dmg) over blocked 12000 SIGNI (0 dmg)");

        // Smart +3000 buff in Main Phase: OwnLeft (5000 vs OppBig 8000 -> flips to 8000 == 8000 WIN!) beats OwnMid (8000 vs 12000)
        AiBoardSnapshot mainState = new AiBoardSnapshot(5, GamePhase.MAIN, true, false,
                3, 6.0, 4, "RED", false, 4, 4, 4, 4, 20, 20, 4, 4,
                new EnumMap<>(CardColor.class), ownLanes, oppLanes);
        AiCardOption ownLeftCard = new AiCardOption(0, null, null, "OwnLeft", "A1", "SIGNI", 2, 5000, "RED",
                true, CardLocation.SIGNI_LEFT, false, false, false);
        AiCardOption ownMidCard = new AiCardOption(1, null, null, "OwnMid", "A2", "SIGNI", 2, 8000, "RED",
                true, CardLocation.SIGNI_CENTER, false, false, false);
        AiPromptContext plus3k = new AiPromptContext(PromptKind.TARGET_CARD, "Buff", "Target 1 of your SIGNI, power +3000.", TargetHint.PLUS, false);
        double sFlip = AiBoardEvaluator.scoreTargetCard(mainState, plus3k, ownLeftCard, TargetHint.PLUS);
        double sNoFlip = AiBoardEvaluator.scoreTargetCard(mainState, plus3k, ownMidCard, TargetHint.PLUS);
        assertTrue(sFlip > sNoFlip, "+3000 buff prioritizes lane where power flips losing battle into winning banish");
        System.out.println("[PASS] testDefenseThreatAndSmartBuffTargeting");
    }

    private static void testDefenseAntiDoubleTargetAndArtsBudget() {
        // Reproduces exact user log scenario (Order 405-435):
        // Opp LEFT (Card48, open lane, 1 dmg) ALREADY disabled by Veggie Barrier (cantAttack=true)!
        // Opp CENTER (Card11, blocked lane, 0 dmg)
        // Opp RIGHT (Card14, open lane, 1 dmg) -> ONLY active threat remaining!
        List<LaneSnapshot> ownLanes = Arrays.asList(
                new LaneSnapshot(SIGNIZonePosition.LEFT, false, "", 0, 0, false),
                new LaneSnapshot(SIGNIZonePosition.CENTER, true, "MelBlocker", 2, 5000, false),
                new LaneSnapshot(SIGNIZonePosition.RIGHT, false, "", 0, 0, false)
        );
        List<LaneSnapshot> oppLanesAfterVeggie = Arrays.asList(
                new LaneSnapshot(SIGNIZonePosition.LEFT, true, "Card48Disabled", 3, 12000, false, true, false, false, false, false, 1),
                new LaneSnapshot(SIGNIZonePosition.CENTER, true, "Card11Blocked", 2, 8000, false),
                new LaneSnapshot(SIGNIZonePosition.RIGHT, true, "Card14Active", 2, 8000, false)
        );
        AiBoardSnapshot afterVeggie = new AiBoardSnapshot(5, GamePhase.ATTACK_DEF, false, false,
                3, 6.0, 2, "GREEN", false, 5, 5, 4, 4, 20, 20, 4, 4,
                new EnumMap<>(CardColor.class), ownLanes, oppLanesAfterVeggie,
                1, 4, 4, 3, false, 0, new EnumMap<>(CardColor.class), 2, Collections.emptyList(),
                0, 1); // defenseArtsUsedThisTurn = 1

        // 1. Incoming SIGNI damage after disabling Card48 is ONLY 1 (Card14)!
        assertEquals(1, AiBoardEvaluator.estimateIncomingSigniDamage(afterVeggie),
                "Already-disabled Card48 contributes 0 damage (only Card14 = 1 dmg left)");

        // 2. Targeting in ATTACK_DEF MUST pick Card14 (active 1 dmg) over disabled Card48 (-200) and blocked Card11 (-40)!
        AiCardOption c48 = new AiCardOption(0, null, null, "Card48Disabled", "C48", "SIGNI", 3, 12000, "RED",
                false, CardLocation.SIGNI_LEFT, false, false, false);
        AiCardOption c11 = new AiCardOption(1, null, null, "Card11Blocked", "C11", "SIGNI", 2, 8000, "RED",
                false, CardLocation.SIGNI_CENTER, false, false, false);
        AiCardOption c14 = new AiCardOption(2, null, null, "Card14Active", "C14", "SIGNI", 2, 8000, "RED",
                false, CardLocation.SIGNI_RIGHT, false, false, false);
        double s48 = AiBoardEvaluator.scoreTargetCard(afterVeggie, null, c48, TargetHint.ABILITY);
        double s11 = AiBoardEvaluator.scoreTargetCard(afterVeggie, null, c11, TargetHint.ABILITY);
        double s14 = AiBoardEvaluator.scoreTargetCard(afterVeggie, null, c14, TargetHint.ABILITY);
        assertTrue(s14 > 100.0 && s48 <= -150.0 && s11 < 0.0,
                "Defense targeting picks active Card14 over disabled Card48 and blocked 0-dmg Card11!");

        // 3. Defense ARTS budget: at 5 Life with only 1 non-lethal damage left after Veggie Barrier, DO NOT fire 2nd/3rd ARTS!
        AbilityProfile highSpeed = AiAbilityClassifier.classifyText(
                "Target 1 of your opponent's SIGNI, and this turn, the next time it attacks, disable that attack.",
                1, null, 0, 0, 0, false, false, false, true, false, false, false);
        AbilityProfile prayer = AiAbilityClassifier.classifyText(
                "This turn, the next time you would be damaged and the next time after that, instead you aren't damaged.",
                3, null, 0, 0, 0, false, true, false, true, false, false, false);
        assertEquals(2, AiMainPhasePlanner.estimateGrantedDamageBlocks(prayer), "Prayer grants 2 damage blocks");
        assertTrue(AiMainPhasePlanner.scoreDefenseAbility(afterVeggie, highSpeed, AiDifficulty.HARD) < 0.0,
                "Conserves High-Speed Takeoff after already playing Veggie Barrier on non-lethal 5-Life board");
        assertTrue(AiMainPhasePlanner.scoreDefenseAbility(afterVeggie, prayer, AiDifficulty.HARD) < 0.0,
                "Conserves Prayer for Divine Blessings instead of dumping 3 ARTS in 1 non-lethal turn");

        // 4. When facing LETHAL (1 Life, 1 dmg left -> lethal!), DOES allow playing 2nd defensive ARTS to survive!
        AiBoardSnapshot lethalAfterVeggie = new AiBoardSnapshot(7, GamePhase.ATTACK_DEF, false, false,
                3, 6.0, 2, "GREEN", false, 1, 3, 4, 4, 15, 15, 3, 4,
                new EnumMap<>(CardColor.class), ownLanes, oppLanesAfterVeggie,
                0, 8, 8, 3, false, 0, new EnumMap<>(CardColor.class), 3, Collections.emptyList(),
                0, 1);
        assertTrue(AiMainPhasePlanner.scoreDefenseAbility(lethalAfterVeggie, highSpeed, AiDifficulty.HARD) > 0.0,
                "Plays 2nd defensive ARTS when facing actual LETHAL (1 Life left)!");
        System.out.println("[PASS] testDefenseAntiDoubleTargetAndArtsBudget");
    }

    private static void testCardRetentionPreGrowAndDuplicates() {
        // Turn 3 Ener Phase (LRIG is Lv2, about to Grow to Lv3 right after Ener Phase!)
        AiCardOption bossWedding = new AiCardOption(0, null, null, "Code Happy Wedding", "WX26-P1-061", "SIGNI",
                3, 10000, "GREEN", true, CardLocation.HAND, false, false, false,
                false, false, true, false, false, false,
                "At the beginning of your attack phase, Ener Charge 1 and target 2 SIGNI get +5000 power.");
        AiCardOption lv1A = new AiCardOption(1, null, null, "Choco Muffin", "WX26-P1-099", "SIGNI",
                1, 3000, "GREEN", true, CardLocation.HAND, false, false, false);
        AiCardOption lv1B = new AiCardOption(2, null, null, "Choco Muffin", "WX26-P1-099", "SIGNI",
                1, 3000, "GREEN", true, CardLocation.HAND, false, false, false);
        AiCardOption servant = new AiCardOption(3, null, null, "Servant #", "WX26-P1-122", "SIGNI",
                1, 3000, "COLORLESS", true, CardLocation.HAND, true, true, false);

        List<AiCardOption> hand = Arrays.asList(bossWedding, lv1A, lv1B, servant);
        Map<CardColor, Integer> ownEner = new EnumMap<>(CardColor.class);
        ownEner.put(CardColor.GREEN, 2);
        Map<CardColor, Integer> growNeed = new EnumMap<>(CardColor.class);
        growNeed.put(CardColor.GREEN, 2);

        AiBoardSnapshot turn3Ener = new AiBoardSnapshot(5, GamePhase.ENER, true, false,
                2, 5.0, 2, "GREEN", false, 5, 5, 4, 4, 22, 22, 2, 2,
                ownEner, Collections.emptyList(), Collections.emptyList(),
                1, 3, 2, 2, false, 2, growNeed, 2, hand);

        assertEquals(3, AiBoardEvaluator.getEffectiveTurnLevel(turn3Ener),
                "Effective turn level during Turn 3 Ener Phase (before Lv3 Grow) is 3!");

        double chgBoss = AiBoardEvaluator.scoreEnerCharge(turn3Ener, bossWedding);
        double chgDupLv1 = AiBoardEvaluator.scoreEnerCharge(turn3Ener, lv1A);
        double chgServant = AiBoardEvaluator.scoreEnerCharge(turn3Ener, servant);
        assertTrue(chgDupLv1 > chgBoss && chgBoss < 0.0,
                "Turn 3 Ener Phase charges duplicate Lv1 instead of Ace Lv3 Boss Code Happy Wedding!");
        assertTrue(chgDupLv1 > chgServant && chgServant < 0.0,
                "Turn 3 Ener Phase protects single Servant Guard from being charged!");

        // Discard scoring: discards duplicate Lv1 (positive), protects Boss & Servant (strongly negative)
        double discBoss = AiBoardEvaluator.scoreDiscard(turn3Ener, bossWedding);
        double discDupLv1 = AiBoardEvaluator.scoreDiscard(turn3Ener, lv1A);
        double discServant = AiBoardEvaluator.scoreDiscard(turn3Ener, servant);
        assertTrue(discDupLv1 > 10.0 && discBoss < -15.0 && discServant < -20.0,
                "Discard prioritizes duplicate obsolete Lv1 and protects Ace Boss & Servant!");

        // Optional loot discard (min=0, max=3): only discards the duplicate weak Lv1s, NEVER Boss or Servant!
        AiDecisionProvider ai = new HeuristicDecisionProvider(AiDifficulty.HARD, new Random(1L));
        List<Integer> lootDiscards = ai.chooseCardIndices(turn3Ener,
                new AiPromptContext(PromptKind.DISCARD, "Discard up to 3", "Discard up to 3 cards, draw equal.", null, true),
                hand, 0, 3);
        assertTrue(!lootDiscards.contains(0) && !lootDiscards.contains(3),
                "Optional loot discard never throws away Ace Lv3 Boss or Servant!");

        // Look-top-5 pickup at Lv3: prefers Boss with Attack-Phase-Start over vanilla Lv3
        AiCardOption vanillaLv3 = new AiCardOption(1, null, null, "Vanilla Lv3", "X1", "SIGNI",
                3, 10000, "GREEN", true, CardLocation.LOOKED, false, false, false);
        AiCardOption lookedBoss = new AiCardOption(0, null, null, "Code Happy Wedding", "WX26-P1-061", "SIGNI",
                3, 10000, "GREEN", true, CardLocation.LOOKED, false, false, false,
                false, false, true, false, false, false,
                "At the beginning of your attack phase, Ener Charge 1 and target 2 SIGNI get +5000 power.");
        double pickBoss = AiBoardEvaluator.scoreTargetCard(turn3Ener, null, lookedBoss, TargetHint.HAND);
        double pickVanilla = AiBoardEvaluator.scoreTargetCard(turn3Ener, null, vanillaLv3, TargetHint.HAND);
        assertTrue(pickBoss > pickVanilla + 15.0,
                "Search/Look-top-5 picks Boss with Attack-Phase-Start ability over vanilla same-power SIGNI!");

        System.out.println("[PASS] testCardRetentionPreGrowAndDuplicates");
    }

    private static void testNoWastefulOrRedundantActionAbilities() {
        // Reproduces mirror match issues:
        // 1. Code Eat Tacos @A #C: "this SIGNI gains Lancer (SIGNI with power 2000 or less)"
        //    -> blocked when facing empty lane OR 3000+ opp SIGNI OR already has Lancer!
        //    -> allowed ONLY when facing opp SIGNI with power <= 2000!
        LaneSnapshot tacosLeft = new LaneSnapshot(SIGNIZonePosition.LEFT, true, "Code Eat Tacos", 1, 3000, false);
        LaneSnapshot tacosAlreadyLancer = new LaneSnapshot(SIGNIZonePosition.LEFT, true, "Code Eat Tacos", 1, 3000, false,
                false, true, false, false, false, 1);
        LaneSnapshot montBlancCenter = new LaneSnapshot(SIGNIZonePosition.CENTER, true, "Code Eat Mont Blanc", 2, 8000, false);
        LaneSnapshot rightSigni = new LaneSnapshot(SIGNIZonePosition.RIGHT, true, "Cream Puff", 2, 5000, false);
        List<LaneSnapshot> fullOwn = Arrays.asList(tacosLeft, montBlancCenter, rightSigni);

        // Opp RIGHT faces Own LEFT!
        List<LaneSnapshot> oppTooStrong = Arrays.asList(
                new LaneSnapshot(SIGNIZonePosition.LEFT, false, "", 0, 0, false),
                new LaneSnapshot(SIGNIZonePosition.CENTER, true, "OppMid", 2, 8000, false),
                new LaneSnapshot(SIGNIZonePosition.RIGHT, true, "Opp3k", 1, 3000, false)
        );
        List<LaneSnapshot> oppWeak2k = Arrays.asList(
                new LaneSnapshot(SIGNIZonePosition.LEFT, false, "", 0, 0, false),
                new LaneSnapshot(SIGNIZonePosition.CENTER, true, "OppMid", 2, 8000, false),
                new LaneSnapshot(SIGNIZonePosition.RIGHT, true, "Opp2k", 1, 2000, false)
        );
        AiBoardSnapshot fullBoardOpp3k = new AiBoardSnapshot(4, GamePhase.MAIN, true, false,
                2, 5.0, 5, "GREEN", false, 5, 5, 5, 4, 22, 22, 4, 3,
                new EnumMap<>(CardColor.class), fullOwn, oppTooStrong);
        AiBoardSnapshot fullBoardOpp2k = new AiBoardSnapshot(4, GamePhase.MAIN, true, false,
                2, 5.0, 5, "GREEN", false, 5, 5, 5, 4, 22, 22, 4, 3,
                new EnumMap<>(CardColor.class), fullOwn, oppWeak2k);

        AbilityProfile tacosLancer = AiAbilityClassifier.classifyText(
                "@A #C: Until end of turn, this SIGNI gains [[Lancer (SIGNI with power 2000 or less)]].",
                0, null, 1, 0, 0, false, false, false, false, false, false, false);
        assertEquals(2000.0, tacosLancer.lancerPowerCap, "Parses Lancer power cap 2000");
        assertTrue(tacosLancer.isNonStackableKeywordGrant(), "Lancer grant marked non-stackable (max 1 use/turn)");
        assertTrue(AiMainPhasePlanner.scoreMainPhaseAbility(fullBoardOpp3k, tacosLancer, false, tacosLeft, AiDifficulty.HARD) < 0.0,
                "Blocks Tacos Lancer (2000 or less) when facing 3000 SIGNI!");
        assertTrue(AiMainPhasePlanner.scoreMainPhaseAbility(fullBoardOpp2k, tacosLancer, false, tacosAlreadyLancer, AiDifficulty.HARD) < 0.0,
                "Blocks repeating Tacos Lancer on a SIGNI that ALREADY has Lancer!");
        assertTrue(AiMainPhasePlanner.scoreMainPhaseAbility(fullBoardOpp2k, tacosLancer, false, tacosLeft, AiDifficulty.HARD) > 0.0,
                "Allows Tacos Lancer (2000 or less) when facing a 2000 SIGNI!");

        // 2. Code Eat Mont Blanc @A #D: Put 1 SIGNI from under onto field -> BLOCKED when all 3 lanes are full!
        AbilityProfile montBlancDeploy = AiAbilityClassifier.classifyText(
                "@A #D: Put 1 SIGNI from under this SIGNI onto the field.",
                0, null, 0, 0, 0, true, false, false, false, false, false, false);
        assertTrue(AiMainPhasePlanner.scoreMainPhaseAbility(fullBoardOpp3k, montBlancDeploy, false, montBlancCenter, AiDifficulty.HARD) < 0.0,
                "Blocks downing Mont Blanc to deploy from under when all 3 lanes are already full!");

        // 3. Code Eat Sesame Oil @A #C #C: Target 1 SIGNI from your ener zone, and add it to your hand
        //    -> blocked when hand already has 5 cards (no net resource gain), allowed when hand <= 3 & Ener >= 4!
        AbilityProfile sesameEnerToHand = AiAbilityClassifier.classifyText(
                "@A $T1 #C #C: Target 1 SIGNI from your ener zone, and add it to your hand.",
                0, null, 2, 0, 0, false, false, false, false, false, false, false);
        assertTrue(AiMainPhasePlanner.scoreMainPhaseAbility(fullBoardOpp3k, sesameEnerToHand, false, null, AiDifficulty.HARD) < 0.0,
                "Blocks Sesame Oil Ener-to-Hand when hand already has 5 cards!");

        // 4. Optional Choco Banana Muffin Enter Lancer (power 3000 or less) declined when opp only has 8000 SIGNI!
        List<LaneSnapshot> oppOnly8k = Collections.singletonList(
                new LaneSnapshot(SIGNIZonePosition.CENTER, true, "Opp8k", 2, 8000, false));
        AiBoardSnapshot boardOpp8k = makeBoard(3, 5, 5, 4, fullOwn, oppOnly8k);
        AiDecisionProvider ai = new HeuristicDecisionProvider(AiDifficulty.HARD, new Random(1L));
        boolean payForUselessLancer = ai.chooseYesNo(boardOpp8k, new AiPromptContext(PromptKind.CHOICE_YES_NO,
                "Activate effect?", "Until end of turn, this SIGNI gains Lancer (SIGNI with power 3000 or less).", null, true));
        assertTrue(!payForUselessLancer, "Declines paying Ener for Lancer (3000 or less) when opp only has 8000 SIGNI!");

        System.out.println("[PASS] testNoWastefulOrRedundantActionAbilities");
    }

    private static void testEarlyArtsPatienceAndExchangeEnhance() {
        AiCardOption lv1A = new AiCardOption(0, null, null, "Tacos", "WX26-P1-098", "SIGNI",
                1, 3000, "GREEN", true, CardLocation.HAND, false, false, false, true, true, false, false, false, false, "");
        AiCardOption lv1B = new AiCardOption(1, null, null, "Muffin", "WX26-P1-099", "SIGNI",
                1, 3000, "GREEN", true, CardLocation.HAND, false, false, false);
        AiCardOption lv3Dead = new AiCardOption(2, null, null, "Omurice", "WX26-P2-064", "SIGNI",
                3, 10000, "GREEN", true, CardLocation.HAND, false, false, false);
        AiCardOption lv3Dead2 = new AiCardOption(3, null, null, "Wedding", "WX26-P1-061", "SIGNI",
                3, 10000, "GREEN", true, CardLocation.HAND, false, false, false);
        AiCardOption servant = new AiCardOption(4, null, null, "Servant #", "WX26-P1-122", "SIGNI",
                1, 3000, "COLORLESS", true, CardLocation.HAND, true, true, false);

        List<AiCardOption> goodTurn1Hand = Arrays.asList(lv1A, lv1B, lv3Dead, servant);
        List<AiCardOption> brickTurn1Hand = Arrays.asList(lv3Dead, lv3Dead2, servant);

        AiBoardSnapshot lv1GoodBoard = new AiBoardSnapshot(2, GamePhase.MAIN, true, false,
                1, 2.0, 0, "GREEN", false, 7, 7, 4, 5, 30, 30, 1, 1,
                new EnumMap<>(CardColor.class), Collections.emptyList(), Collections.emptyList(),
                1, 0, 0, 1, false, 1, new EnumMap<>(CardColor.class), 0, goodTurn1Hand);
        AiBoardSnapshot lv1BrickBoard = new AiBoardSnapshot(2, GamePhase.MAIN, true, false,
                1, 2.0, 0, "GREEN", false, 7, 7, 3, 5, 30, 30, 1, 1,
                new EnumMap<>(CardColor.class), Collections.emptyList(), Collections.emptyList(),
                1, 0, 0, 1, false, 1, new EnumMap<>(CardColor.class), 0, brickTurn1Hand);
        AiBoardSnapshot lv2Board = new AiBoardSnapshot(4, GamePhase.MAIN, true, false,
                2, 5.0, 0, "GREEN", false, 6, 6, 4, 4, 24, 24, 3, 2,
                new EnumMap<>(CardColor.class), Collections.emptyList(), Collections.emptyList(),
                1, 2, 2, 2, false, 2, new EnumMap<>(CardColor.class), 1, goodTurn1Hand);

        AbilityProfile exchangeEnhance = AiAbilityClassifier.classifyText(
                "Put up to 5 cards from your hand on the bottom of your deck in any order. Draw a number of cards equal to the number of cards put into the deck this way plus 1. Put 1 [[Limit Upper]] on your LRIG zone.",
                0, null, 0, 0, 0, false, false, false, true, false, false, false);
        AbilityProfile spiralWhip = AiAbilityClassifier.classifyText(
                "Look at the top 5 cards of your deck. Reveal 1 Cooking SIGNI from among them, and add it to your hand, put 1 Cooking SIGNI from among them onto the field... Whenever this SIGNI attacks, banish it.",
                0, null, 0, 0, 0, false, false, false, true, false, false, false);

        // 1. At Lv1 with playable Lv1 SIGNIs in hand -> HOLD Exchange Enhance and Spiral Whip!
        assertTrue(AiMainPhasePlanner.scoreMainPhaseAbility(lv1GoodBoard, exchangeEnhance, true, null, AiDifficulty.HARD) < 0.0,
                "Holds WX25-P1-046 Exchange Enhance at Lv1 when hand already has playable Lv1 SIGNIs");
        assertTrue(AiMainPhasePlanner.scoreMainPhaseAbility(lv1GoodBoard, spiralWhip, true, null, AiDifficulty.HARD) < 0.0,
                "Holds WX26-P1-042 Spiral Whip at Lv1 when hand already has playable Lv1 SIGNIs");

        // 2. At Lv1 with a BRICKED hand (0 playable Lv1 SIGNIs) -> DOES use Exchange Enhance!
        assertTrue(AiMainPhasePlanner.scoreMainPhaseAbility(lv1BrickBoard, exchangeEnhance, true, null, AiDifficulty.HARD) > 50.0,
                "Uses Exchange Enhance at Lv1 when hand is bricked (0 playable Lv1 SIGNIs)");

        // 3. At Lv2+ -> DOES use Exchange Enhance & Spiral Whip!
        assertTrue(AiMainPhasePlanner.scoreMainPhaseAbility(lv2Board, exchangeEnhance, true, null, AiDifficulty.HARD) > 100.0,
                "Uses Exchange Enhance at Lv2+ when Limit Upper is valuable");
        assertTrue(AiMainPhasePlanner.scoreMainPhaseAbility(lv2Board, spiralWhip, true, null, AiDifficulty.HARD) > 100.0,
                "Uses Spiral Whip at Lv2+ to cheat out stronger SIGNI with on-attack banish");

        // 4. When Exchange Enhance returns hand cards to bottom -> returns dead Lv3, KEEPS playable Lv1 & Servant!
        AiDecisionProvider ai = new HeuristicDecisionProvider(AiDifficulty.HARD, new Random(1L));
        List<Integer> bottomPicks = ai.chooseCardIndices(lv1GoodBoard,
                new AiPromptContext(PromptKind.TARGET_CARD, "Choose cards", "Put up to 5 cards from your hand on the bottom of your deck.", TargetHint.BOTTOM, true),
                goodTurn1Hand, 0, 5);
        assertTrue(bottomPicks.contains(2) && !bottomPicks.contains(0) && !bottomPicks.contains(3),
                "Exchange Enhance bottom-decks dead Lv3 and keeps playable Tacos Lv1 & Servant!");

        System.out.println("[PASS] testEarlyArtsPatienceAndExchangeEnhance");
    }

    private static void testSmartAcceCatalogAndTargetSelection() {
        AiDecisionProvider ai = new HeuristicDecisionProvider(AiDifficulty.HARD, new Random(1L));
        AiCatalogOption mayo = new AiCatalogOption(0, "WX26-P1-TK01A", "Code Eat Mayonnaise",
                "~|@C: The SIGNI with this attached to it as an [[Acce]] gets +3000 power.", 1, 5000);
        AiCatalogOption steak = new AiCatalogOption(1, "WX26-P1-TK02A", "Code Eat Steak Sauce",
                "~|@C: The SIGNI with this attached to it as an [[Acce]] gains: @U: Whenever this SIGNI banishes 1 of your opponent's SIGNI in battle, [[Ener Charge 1]].", 2, 10000);
        AiCatalogOption choco = new AiCatalogOption(2, "WX26-P1-TK03A", "Code Eat Choco Spray",
                "~|@C: The SIGNI with this attached to it as an [[Acce]] gains: @U: Whenever this SIGNI attacks, target 1 of your opponent's SIGNI with power equal to or less than this SIGNI's power, and you may pay %G %G %X. If you do, banish it.", 3, 13000);
        List<AiCatalogOption> melCatalog = Arrays.asList(mayo, steak, choco);
        AiPromptContext acceCtx = new AiPromptContext(PromptKind.CATALOG_CRAFT, "Craft Acce",
                "Attach 1 craft to it as an [[Acce]].", TargetHint.ATTACH, false);

        // Scenario 1: Own CENTER Lv3 12000 vs Opp CENTER 10000, 5 Green Ener -> pick Choco Spray (idx 2) to banish & deal Life dmg!
        Map<CardColor, Integer> richGreen = new EnumMap<>(CardColor.class);
        richGreen.put(CardColor.GREEN, 5);
        List<LaneSnapshot> own1 = Collections.singletonList(new LaneSnapshot(SIGNIZonePosition.CENTER, true, "Code Eat Boss", 3, 12000, false));
        List<LaneSnapshot> opp1 = Collections.singletonList(new LaneSnapshot(SIGNIZonePosition.CENTER, true, "Opp Wall", 3, 10000, false));
        AiBoardSnapshot boardRich = new AiBoardSnapshot(6, GamePhase.MAIN, true, false,
                3, 6.0, 3, "GREEN", false, 5, 4, 4, 4, 20, 20, 5, 3, richGreen, own1, opp1);
        AiStateSerializer.recordPendingAttachTarget(6, SIGNIZonePosition.CENTER, "Code Eat Boss", 3, 12000, false, "");
        List<Integer> pickRich = ai.chooseCatalogOptions(boardRich, acceCtx, melCatalog, 1);
        assertEquals(Collections.singletonList(2), pickRich,
                "With 5 Green Ener and 12k vs 10k blocker, chooses Choco Spray (On-Attack Banish) over Mayonnaise!");

        // Scenario 2: Own CENTER 10000 vs Opp CENTER 8000, only 2 Green Ener (cannot afford Choco Spray) -> pick Steak Sauce (idx 1)!
        Map<CardColor, Integer> lowGreen = new EnumMap<>(CardColor.class);
        lowGreen.put(CardColor.GREEN, 2);
        List<LaneSnapshot> own2 = Collections.singletonList(new LaneSnapshot(SIGNIZonePosition.CENTER, true, "Code Eat Mid", 3, 10000, false));
        List<LaneSnapshot> opp2 = Collections.singletonList(new LaneSnapshot(SIGNIZonePosition.CENTER, true, "Opp Mid", 2, 8000, false));
        AiBoardSnapshot boardLowEner = new AiBoardSnapshot(6, GamePhase.MAIN, true, false,
                3, 6.0, 3, "GREEN", false, 5, 5, 4, 4, 20, 20, 2, 3, lowGreen, own2, opp2);
        AiStateSerializer.recordPendingAttachTarget(6, SIGNIZonePosition.CENTER, "Code Eat Mid", 3, 10000, false, "");
        List<Integer> pickLowEner = ai.chooseCatalogOptions(boardLowEner, acceCtx, melCatalog, 1);
        assertEquals(Collections.singletonList(1), pickLowEner,
                "When already winning battle (10k vs 8k) with low Ener, chooses Steak Sauce (Ener Charge 1) over Mayonnaise!");

        // Scenario 3: Own CENTER 8000 vs Opp CENTER 10000 (losing by 2000!) with 2 Ener -> pick Mayonnaise (idx 0) to flip lane!
        List<LaneSnapshot> own3 = Collections.singletonList(new LaneSnapshot(SIGNIZonePosition.CENTER, true, "Code Eat Lv2", 2, 8000, false));
        List<LaneSnapshot> opp3 = Collections.singletonList(new LaneSnapshot(SIGNIZonePosition.CENTER, true, "Opp 10k", 3, 10000, false));
        AiBoardSnapshot boardLosing = new AiBoardSnapshot(6, GamePhase.MAIN, true, false,
                3, 6.0, 2, "GREEN", false, 5, 5, 4, 4, 20, 20, 2, 3, lowGreen, own3, opp3);
        AiStateSerializer.recordPendingAttachTarget(6, SIGNIZonePosition.CENTER, "Code Eat Lv2", 2, 8000, false, "");
        List<Integer> pickFlip = ai.chooseCatalogOptions(boardLosing, acceCtx, melCatalog, 1);
        assertEquals(Collections.singletonList(0), pickFlip,
                "When losing battle by 2000 (8k vs 10k), chooses Mayonnaise (+3000) to flip the lane into a winning banish!");

        // Scenario 4: Mel-Cheers LRIG Deck Acce search (Ketchacha +10k vs Back Fat Mashimashi Lancer vs Soft-Boiled Egg)
        AiCardOption ketchacha = new AiCardOption(0, null, null, "Ketchacha, Code: Eat", "WXDi-P09-TK01A", "SIGNI", 1, 5000, "GREEN",
                true, CardLocation.DECK_LRIG, false, false, false, false, false, false, false, false, false,
                "@C: The SIGNI with this attached to it as an [[Acce]] gets +10000 power.");
        AiCardOption mashimashi = new AiCardOption(1, null, null, "Back Fat Mashimashi, Code: Eat", "WXDi-P09-TK02A", "SIGNI", 2, 10000, "GREEN",
                true, CardLocation.DECK_LRIG, false, false, false, false, false, false, false, false, false,
                "@C: The SIGNI with this attached to it as an [[Acce]] gains [[Lancer]].");
        AiCardOption softEgg = new AiCardOption(2, null, null, "Soft-Boiled Egg, Code: Eat", "WXDi-P09-TK03A", "SIGNI", 3, 13000, "GREEN",
                true, CardLocation.DECK_LRIG, false, false, false, false, false, false, false, false, false,
                "@C: If the SIGNI with this attached to it as an [[Acce]] would leave the field, you may instead remove this from the game.");
        List<AiCardOption> cheersDeck = Arrays.asList(ketchacha, mashimashi, softEgg);
        AiPromptContext cheersCtx = new AiPromptContext(PromptKind.TARGET_CARD, "Attach", "Attach a Craft SIGNI from your LRIG Deck", TargetHint.ATTACH, false);

        // Winning battle (10k vs 8k) -> picks Lancer (Mashimashi, idx 1)
        AiStateSerializer.recordPendingAttachTarget(6, SIGNIZonePosition.CENTER, "Code Eat Mid", 3, 10000, false, "");
        List<Integer> cheersWin = ai.chooseCardIndices(boardLowEner, cheersCtx, cheersDeck, 1, 1);
        assertEquals(Collections.singletonList(1), cheersWin,
                "Mel-Cheers picks Back Fat Mashimashi (Lancer) when facing a banishable blocker!");

        // Losing battle (5k vs 12k) -> picks Ketchacha (+10000, idx 0) to flip battle!
        List<LaneSnapshot> own5k = Collections.singletonList(new LaneSnapshot(SIGNIZonePosition.CENTER, true, "Small", 1, 5000, false));
        List<LaneSnapshot> opp12k = Collections.singletonList(new LaneSnapshot(SIGNIZonePosition.CENTER, true, "Big", 3, 12000, false));
        AiBoardSnapshot board5vs12 = new AiBoardSnapshot(6, GamePhase.MAIN, true, false,
                3, 6.0, 1, "GREEN", false, 5, 5, 4, 4, 20, 20, 3, 3, lowGreen, own5k, opp12k);
        AiStateSerializer.recordPendingAttachTarget(6, SIGNIZonePosition.CENTER, "Small", 1, 5000, false, "");
        List<Integer> cheersFlip = ai.chooseCardIndices(board5vs12, cheersCtx, cheersDeck, 1, 1);
        assertEquals(Collections.singletonList(0), cheersFlip,
                "Mel-Cheers picks Ketchacha (+10000) when +10k flips a 5k vs 12k losing lane!");

        // Scenario 5: Step 1 choosing WHICH own SIGNI receives Acce -> prefers upright Happy Wedding over downed vanilla!
        List<LaneSnapshot> ownAttachLanes = Arrays.asList(
                new LaneSnapshot(SIGNIZonePosition.LEFT, true, "Vanilla Downed", 2, 8000, true),
                new LaneSnapshot(SIGNIZonePosition.CENTER, true, "Code Happy Wedding", 3, 10000, false)
        );
        AiBoardSnapshot attachTargetBoard = new AiBoardSnapshot(6, GamePhase.MAIN, true, false,
                3, 6.0, 5, "GREEN", false, 5, 5, 4, 4, 20, 20, 5, 3, richGreen, ownAttachLanes, opp1);
        AiCardOption optDowned = new AiCardOption(0, null, null, "Vanilla Downed", "X1", "SIGNI", 2, 8000, "GREEN",
                true, CardLocation.SIGNI_LEFT, false, false, true);
        AiCardOption optWedding = new AiCardOption(1, null, null, "Code Happy Wedding", "WX26-P1-061", "SIGNI", 3, 10000, "GREEN",
                true, CardLocation.SIGNI_CENTER, false, false, false, false, false, true, false, false, false,
                "@U: Target up to 2 of your SIGNI with an [[Accessory]] attached to them, they get +5000 power.");
        List<Integer> targetPick = ai.chooseCardIndices(attachTargetBoard,
                new AiPromptContext(PromptKind.TARGET_CARD, "Attach", "Target 1 of your Cooking SIGNI to attach an Acce", TargetHint.ATTACH, false),
                Arrays.asList(optDowned, optWedding), 1, 1);
        assertEquals(Collections.singletonList(1), targetPick,
                "Step 1 Attach targeting chooses upright Code Happy Wedding over downed SIGNI!");

        AiStateSerializer.clearPendingAttachTarget();
        System.out.println("[PASS] testSmartAcceCatalogAndTargetSelection");
    }

    private static void testSmartAttackOrdering() {
        List<LaneSnapshot> ownLanes = Arrays.asList(
                new LaneSnapshot(SIGNIZonePosition.LEFT, true, "OnAtkRem", 2, 5000, false, false, false, false, false, true, 1),
                new LaneSnapshot(SIGNIZonePosition.CENTER, true, "NormalOpen", 2, 8000, false),
                new LaneSnapshot(SIGNIZonePosition.RIGHT, true, "DCOpen", 3, 12000, false, false, false, false, false, false, 2)
        );
        AiBoardSnapshot st = makeBoard(3, 5, 4, 4, ownLanes, Collections.emptyList());
        double sRem = AiMainPhasePlanner.scoreSigniAttackOrder(st, ownLanes.get(0), AiDifficulty.HARD);
        double sNorm = AiMainPhasePlanner.scoreSigniAttackOrder(st, ownLanes.get(1), AiDifficulty.HARD);
        double sDC = AiMainPhasePlanner.scoreSigniAttackOrder(st, ownLanes.get(2), AiDifficulty.HARD);
        assertTrue(sDC > sRem && sRem > sNorm, "Attack order: Double Crush > On-Attack Removal > Normal Open");

        LaneSnapshot lancerLane = new LaneSnapshot(SIGNIZonePosition.LEFT, true, "Lancer", 2, 8000, false, false, true, false, false, false, 1);
        LaneSnapshot assassinLane = new LaneSnapshot(SIGNIZonePosition.CENTER, true, "Assassin", 2, 3000, false, false, false, false, true, false, 1);
        LaneSnapshot winLane = new LaneSnapshot(SIGNIZonePosition.RIGHT, true, "WinLane", 2, 8000, false);
        LaneSnapshot loseLane = new LaneSnapshot(SIGNIZonePosition.RIGHT, true, "LoseLane", 1, 3000, false);
        List<LaneSnapshot> oppLanes = Arrays.asList(
                new LaneSnapshot(SIGNIZonePosition.LEFT, true, "OppL", 2, 5000, false),
                new LaneSnapshot(SIGNIZonePosition.CENTER, true, "OppC", 2, 8000, false),
                new LaneSnapshot(SIGNIZonePosition.RIGHT, true, "OppR", 2, 5000, false)
        );
        AiBoardSnapshot st2 = makeBoard(3, 5, 4, 4, Arrays.asList(lancerLane, assassinLane, winLane), oppLanes);
        double sLan = AiMainPhasePlanner.scoreSigniAttackOrder(st2, lancerLane, AiDifficulty.HARD);
        double sAsn = AiMainPhasePlanner.scoreSigniAttackOrder(st2, assassinLane, AiDifficulty.HARD);
        double sWin = AiMainPhasePlanner.scoreSigniAttackOrder(st2, winLane, AiDifficulty.HARD);
        double sLose = AiMainPhasePlanner.scoreSigniAttackOrder(st2, loseLane, AiDifficulty.HARD);
        assertTrue(Math.abs(sLan - sAsn) < 1.0 && Math.abs(sRem - sAsn) < 1.0,
                "Lancer, Assassin, and On-Attack Removal share the same tactical tier");
        assertTrue(sLan > sWin && sAsn > sWin && sWin > sLose,
                "Attack order: (Lancer=Assassin=OnAtkRem) > Winning Lane > Losing Lane (last)");
        System.out.println("[PASS] testSmartAttackOrdering");
    }

    private static void testLlmResponseParserAndFallback() {
        assertEquals(2, LlmDecisionProvider.parseSingleChoiceIndex("{\"choice\": 2}", 5), "Parses clean JSON choice");
        assertEquals(3, LlmDecisionProvider.parseSingleChoiceIndex("{\"choice\": \"3\", \"stance\": \"CONSERVE_DEFENSE\"}", 5),
                "Parses stringified JSON choice index from Cloud APIs");
        assertEquals(1, LlmDecisionProvider.parseSingleChoiceIndex("<think>Let's analyze lanes...</think>\n```json\n{\"choice\": 1}\n```", 4),
                "Strips <think> reasoning block and markdown fences cleanly");
        assertEquals(-1, LlmDecisionProvider.parseSingleChoiceIndex("{\"choice\": 99}", 3), "Rejects out-of-range index to trigger Heuristic fallback");
        assertEquals(-1, LlmDecisionProvider.parseSingleChoiceIndex("not valid json at all", 3), "Rejects malformed response safely");

        String openaiResp = "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"{\\\"choice\\\": 0}\"}}]}";
        String extracted = LlmDecisionProvider.extractAssistantContent(openaiResp);
        assertEquals(0, LlmDecisionProvider.parseSingleChoiceIndex(extracted, 3), "Extracts assistant content from OpenAI-compatible JSON");

        List<Integer> multi = LlmDecisionProvider.parseMultiChoiceIndices("{\"choices\": [2, 0]}", 3, 1, 2);
        assertEquals(Arrays.asList(2, 0), multi, "Parses multi-choice JSON array");

        // Verify Ollama payload disables thinking (for qwen3:4b), sets keep_alive=15m, and enforces strict json_schema
        String ollamaBody = LlmDecisionProvider.buildChatCompletionRequestJson(
                "http://localhost:11434/v1/chat/completions", "qwen3:4b", "sys", "usr");
        assertTrue(ollamaBody.contains("\"think\":false"), "Ollama request disables thinking mode in-game by default");
        assertTrue(ollamaBody.contains("\"reasoning_effort\":\"none\""), "Ollama 0.40+ request sets reasoning_effort=none for qwen3:4b");
        assertTrue(ollamaBody.contains("\"keep_alive\":\"15m\""), "Ollama request keeps model hot in VRAM for 15m");
        assertTrue(ollamaBody.contains("\"type\":\"json_schema\""), "Ollama request enforces strict json_schema response_format");
        assertTrue(ollamaBody.contains("\"reason\":{\"type\":\"string\"}"), "Ollama move schema includes required reason field");

        String thinkMoveBody = LlmPromptAndProtocol.buildChatCompletionRequestJson(
                "http://localhost:11434/v1/chat/completions", "qwen3:4b", "sys", "usr", true);
        assertTrue(thinkMoveBody.contains("\"think\":true") && thinkMoveBody.contains("\"max_tokens\":512"),
                "Think-enabled request sets think=true and scales max_tokens >= 512");

        String analysisBody = AiDeckAnalyzer.buildAnalysisRequestJson(
                "http://localhost:11434/v1/chat/completions", "qwen3:4b", "sys", "usr");
        assertTrue(analysisBody.contains("\"think\":true") && analysisBody.contains("\"max_tokens\":768"),
                "Pre-game Deck Analysis enables think=true with 768 max_tokens by default (analysis mode)");

        assertEquals("Save Guard for lethal turn",
                LlmPromptAndProtocol.parseReason("<think>hmm</think>{\"choices\":[1],\"reason\":\"Save Guard for lethal turn\"}"),
                "parseReason extracts reason cleanly after stripping <think> block");

        // Verify Cloud OpenAI/Gemini payload omits Ollama-only keys and uses json_object
        String cloudBody = LlmDecisionProvider.buildChatCompletionRequestJson(
                "https://api.openai.com/v1/chat/completions", "gpt-4o-mini", "sys", "usr");
        assertTrue(!cloudBody.contains("\"think\""), "Cloud OpenAI request omits Ollama-only think flag");
        assertTrue(!cloudBody.contains("\"keep_alive\""), "Cloud OpenAI request omits Ollama-only keep_alive flag");
        assertTrue(cloudBody.contains("\"type\":\"json_object\""), "Cloud OpenAI request enforces json_object");

        // Verify /api/tags derivation & model list parsing
        assertEquals("http://localhost:11434/api/tags",
                LlmDecisionProvider.deriveOllamaTagsUrl("http://localhost:11434/v1/chat/completions"),
                "Derives Ollama /api/tags URL cleanly");
        List<String> tags = LlmDecisionProvider.parseOllamaTagsModels(
                "{\"models\":[{\"name\":\"qwen3:4b\",\"size\":2600},{\"name\":\"qwen2.5:3b\",\"size\":1900}]}");
        assertEquals(Arrays.asList("qwen3:4b", "qwen2.5:3b"), tags, "Parses installed Ollama models from /api/tags JSON");

        // Verify tactical summary header in prompt
        AiBoardSnapshot snap = makeBoard(3, 5, 4, 3, Collections.emptyList(), Collections.emptyList());
        String prompt = LlmDecisionProvider.buildFreeActionPrompt(snap,
                Collections.singletonList(AiFreeAction.pass("pass")));
        assertTrue(prompt.contains("SUMMARY:") && prompt.contains("nextGrow="), "Prompt includes compact tactical summary header");
        System.out.println("[PASS] testLlmResponseParserAndFallback");
    }

    private static void testTurnPlanAndTwoTurnLookahead() {
        AiTurnLookahead.reset();

        // 1. ALL_IN_LETHAL: Opp Life = 2, Own 3 upright attackers facing open lanes + 4 Ener -> picks ALL_IN_LETHAL (reserve = 0)
        List<LaneSnapshot> threeAttackers = Arrays.asList(
                new LaneSnapshot(SIGNIZonePosition.LEFT, true, "Atk1", 3, 12000, false),
                new LaneSnapshot(SIGNIZonePosition.CENTER, true, "Atk2", 3, 10000, false),
                new LaneSnapshot(SIGNIZonePosition.RIGHT, true, "Atk3", 2, 8000, false)
        );
        AiBoardSnapshot lethalBoard = new AiBoardSnapshot(8, GamePhase.MAIN, true, false,
                3, 6.0, 6, "GREEN", false, 4, 2, 4, 2, 16, 16, 4, 3,
                new EnumMap<>(CardColor.class), threeAttackers, Collections.emptyList());
        TurnPlan lethalPlan = AiTurnLookahead.computeBestPlan(lethalBoard, AiDifficulty.HARD);
        assertEquals(StrategicStance.ALL_IN_LETHAL, lethalPlan.stance,
                "Low opp life (2) with 3 open attackers selects ALL_IN_LETHAL");
        assertEquals(0, lethalPlan.targetEnerReserve, "ALL_IN_LETHAL relaxes Ener reserve to 0");

        // 2. CONSERVE_DEFENSE: Own Life = 2, 0 Servants, Opp Lv3 with 3 attackers, We hold Veggie Barrier (2E)
        List<LaneSnapshot> oppFull = Arrays.asList(
                new LaneSnapshot(SIGNIZonePosition.LEFT, true, "OppA", 3, 12000, false, false, true, false, false, false, 1),
                new LaneSnapshot(SIGNIZonePosition.CENTER, true, "OppB", 3, 12000, false, false, false, false, true, false, 1),
                new LaneSnapshot(SIGNIZonePosition.RIGHT, true, "OppC", 3, 10000, false)
        );
        List<LrigDeckArtsInfo> defArtsList = Collections.singletonList(
                new LrigDeckArtsInfo("Veggie Barrier", "ARTS", 2, true, "Veggie Barrier [ARTS, 2E: BlockDmg]"));
        AiBoardSnapshot dangerBoard = new AiBoardSnapshot(8, GamePhase.MAIN, true, false,
                3, 6.0, 3, "GREEN", false, 2, 5, 3, 4, 15, 15, 2, 4,
                new EnumMap<>(CardColor.class),
                Collections.singletonList(new LaneSnapshot(SIGNIZonePosition.CENTER, true, "OwnBlock", 3, 10000, false)),
                oppFull, 0, 5, 5, 3, false, 0, new EnumMap<>(CardColor.class), 2, Collections.emptyList(),
                0, 0, defArtsList, 1, 2, "LRIG=Mel-Angel's Kiss (5 ARTS/Piece); Guards=4; KeyMain: Code Order Omurice x4 Lv3(Rem)");
        TurnPlan defPlan = AiTurnLookahead.computeBestPlan(dangerBoard, AiDifficulty.HARD);
        assertEquals(StrategicStance.CONSERVE_DEFENSE, defPlan.stance,
                "Low own life (2) vs heavy opp Lv3 threat with 2E Defense ARTS selects CONSERVE_DEFENSE");
        assertTrue(defPlan.targetEnerReserve >= 2,
                "CONSERVE_DEFENSE enforces >= 2E reserve to afford Veggie Barrier on T+1");

        // 3. GROW_RAMP: Turn 3, Own Lv2 needing 2E for Lv3 Grow with exactly 2E and safe life (6)
        AiBoardSnapshot growBoard = new AiBoardSnapshot(3, GamePhase.MAIN, true, false,
                2, 5.0, 2, "GREEN", false, 6, 6, 3, 4, 24, 24, 2, 2,
                new EnumMap<>(CardColor.class),
                Collections.singletonList(new LaneSnapshot(SIGNIZonePosition.CENTER, true, "Mid", 2, 8000, false)),
                Collections.singletonList(new LaneSnapshot(SIGNIZonePosition.CENTER, true, "OppMid", 2, 8000, false)),
                1, 1, 1, 2, false, 2, new EnumMap<>(CardColor.class), 0, Collections.emptyList());
        TurnPlan growPlan = AiTurnLookahead.computeBestPlan(growBoard, AiDifficulty.HARD);
        assertEquals(StrategicStance.GROW_RAMP, growPlan.stance,
                "Pre-Lv3 with exact Grow Ener (2E) and safe Life selects GROW_RAMP");
        assertTrue(growPlan.targetEnerReserve >= 2, "GROW_RAMP protects exact 2E needed for Lv3 Grow");

        // 4. Compact action labels via AiAbilityClassifier.describeCompact
        AbilityProfile artsProf = AiAbilityClassifier.classifyText(
                "Draw 2 cards. Put 1 [[Limit Upper]] on your LRIG zone.",
                0, null, 0, 0, 0, false, false, false, true, false, false, true);
        String label = AiAbilityClassifier.describeCompact("Exchange Enhance", artsProf);
        assertTrue(label.contains("Exchange Enhance") && label.contains("ARTS") && label.contains("0E")
                && label.contains("Draw") && label.contains("LimitUp"),
                "describeCompact builds clear card+cost+effect label: " + label);

        // 5. LLM structured JSON parsing + Turn Plan Memory + Cross-Click Prompt continuity + Deck Blueprint
        LlmChoiceResult parsed = LlmDecisionProvider.parseChoiceWithPlan(
                "{\"choice\": 1, \"stance\": \"CONSERVE_DEFENSE\", \"plan\": \"save 2E for Veggie Barrier\", \"reason\": \"Opponent has 2 attackers\"}", 3);
        assertTrue(parsed != null && parsed.choiceIndex == 1
                && parsed.stance == StrategicStance.CONSERVE_DEFENSE
                && parsed.plan.contains("Veggie Barrier")
                && parsed.reason.contains("2 attackers"),
                "Parses structured {choice, stance, plan, reason} JSON cleanly");

        AiTurnLookahead.overrideActiveStance(dangerBoard, parsed.stance, parsed.plan, AiDifficulty.HARD, true);
        AiTurnLookahead.recordActionTaken(dangerBoard.turnCount, dangerBoard.ownTurn, "Mel-Angel's Kiss [Act, 0E: Acce]");
        assertEquals(2, AiBoardEvaluator.calculateEnerReserve(dangerBoard, AiDifficulty.HARD),
                "AiBoardEvaluator.calculateEnerReserve respects active LLM TurnPlan reserve");

        String nextPrompt = LlmDecisionProvider.buildFreeActionPrompt(dangerBoard,
                Collections.singletonList(AiFreeAction.pass("pass")), AiDifficulty.HARD);
        assertTrue(nextPrompt.contains("DECK_BLUEPRINT:") && nextPrompt.contains("Code Order Omurice"),
                "LLM prompt includes fair DECK_BLUEPRINT summary");
        assertTrue(nextPrompt.contains("2-TURN LOOKAHEAD:"), "LLM prompt includes 2-TURN LOOKAHEAD rollouts");
        assertTrue(nextPrompt.contains("ACTIVE_PLAN: [CONSERVE_DEFENSE"), "LLM prompt includes ACTIVE_PLAN");
        assertTrue(nextPrompt.contains("DONE_SO_FAR: Mel-Angel's Kiss"), "LLM prompt includes DONE_SO_FAR history");
        assertTrue(nextPrompt.contains("LRIG_ARTS:") && nextPrompt.contains("Veggie Barrier"),
                "Compact LLM prompt includes remaining LRIG Deck ARTS");
        assertTrue(dangerBoard.toCompactJson().contains("\"lrigArts\":"), "Compact JSON includes remaining LRIG Deck ARTS");

        AiTurnLookahead.reset();
        System.out.println("[PASS] testTurnPlanAndTwoTurnLookahead");
    }

    private static void testExchangeEnhanceGiganticSalvoAndSesameOil() {
        AiStateSerializer.resetDefenseTracking();
        HeuristicDecisionProvider hard = new HeuristicDecisionProvider(AiDifficulty.HARD);

        // 1. WX25-P1-046 Exchange Enhance: actively cycles dead/duplicate/off-curve cards while keeping Servant & playable curve!
        AiCardOption servant1 = new AiCardOption(0, null, null, "Servant #", "WX26-P1-122", "SIGNI",
                1, 3000, "COLORLESS", true, CardLocation.HAND, true, false, false);
        AiCardOption playableLv2 = new AiCardOption(1, null, null, "Code Eat Peach Tart", "WX26-P1-099", "SIGNI",
                2, 8000, "GREEN", true, CardLocation.HAND, false, false, false, true, false, false, false, false, false, "@E: Search + Acce");
        AiCardOption deadLv3Copy1 = new AiCardOption(2, null, null, "Code Order Omurice", "WX26-P1-061", "SIGNI",
                3, 12000, "GREEN", true, CardLocation.HAND, false, false, false, true, true, false, false, false, false, "@E: Acce");
        AiCardOption deadLv3Copy2 = new AiCardOption(3, null, null, "Code Order Omurice", "WX26-P1-061", "SIGNI",
                3, 12000, "GREEN", true, CardLocation.HAND, false, false, false, true, true, false, false, false, false, "@E: Acce");
        AiCardOption vanillaLv1 = new AiCardOption(4, null, null, "Vanilla Lv1", "WX26-P1-100", "SIGNI",
                1, 3000, "GREEN", true, CardLocation.HAND, false, false, false);
        List<AiCardOption> hand = Arrays.asList(servant1, playableLv2, deadLv3Copy1, deadLv3Copy2, vanillaLv1);
        AiBoardSnapshot lv2Board = new AiBoardSnapshot(
                4, GamePhase.MAIN, true, false, 2, 5.0, 0, "GREEN", false,
                5, 5, hand.size(), 5, 25, 25, 3, 3,
                new EnumMap<>(CardColor.class),
                Collections.singletonList(new LaneSnapshot(SIGNIZonePosition.LEFT, true, "Lv2 SIGNI", 2, 8000, false)),
                Collections.emptyList(),
                1, 4, 4, 2, false, 2, new EnumMap<>(CardColor.class), 1, hand);
        AiPromptContext exCtx = new AiPromptContext(PromptKind.TARGET_CARD, "Return to deck",
                "Put up to 5 cards from your hand on the bottom of your deck in any order", TargetHint.BOTTOM, true);
        double keepServantScore = AiBoardEvaluator.scoreHandCycleReturn(lv2Board, servant1);
        double keepLv2Score = AiBoardEvaluator.scoreHandCycleReturn(lv2Board, playableLv2);
        double cycleDupLv3Score = AiBoardEvaluator.scoreHandCycleReturn(lv2Board, deadLv3Copy2);
        double cycleVanillaScore = AiBoardEvaluator.scoreHandCycleReturn(lv2Board, vanillaLv1);
        assertTrue(keepServantScore < -20.0, "Exchange Enhance keeps sole Servant #: " + keepServantScore);
        assertTrue(keepLv2Score < -10.0, "Exchange Enhance keeps playable Enter Lv2: " + keepLv2Score);
        assertTrue(cycleDupLv3Score > 15.0, "Exchange Enhance actively cycles duplicate unplayable Lv3: " + cycleDupLv3Score);
        assertTrue(cycleVanillaScore > 15.0, "Exchange Enhance actively cycles weak vanilla Lv1: " + cycleVanillaScore);
        List<Integer> exPicks = hard.chooseCardIndices(lv2Board, exCtx, hand, 0, 1);
        assertTrue(exPicks.size() == 1 && (exPicks.get(0) == 2 || exPicks.get(0) == 3 || exPicks.get(0) == 4),
                "Exchange Enhance loop picks a dead/duplicate card instead of skipping with 0: " + exPicks);

        // 2. WX26-P2-007 Gigantic Salvo #2: never locks the same opponent SIGNI zone twice in the same turn!
        AiBoardSnapshot salvoBoard = makeBoard(3, 4, 4, 5,
                Collections.singletonList(new LaneSnapshot(SIGNIZonePosition.CENTER, true, "Omurice", 3, 12000, false)),
                Arrays.asList(
                        new LaneSnapshot(SIGNIZonePosition.LEFT, true, "Opp Left", 2, 8000, false),
                        new LaneSnapshot(SIGNIZonePosition.CENTER, true, "Opp Center", 3, 12000, false),
                        new LaneSnapshot(SIGNIZonePosition.RIGHT, true, "Opp Right", 1, 3000, false)));
        List<AiZoneOption> oppZones = Arrays.asList(
                new AiZoneOption(0, null, SIGNIZonePosition.LEFT, false, true, 8000, false, 0),
                new AiZoneOption(1, null, SIGNIZonePosition.CENTER, false, true, 12000, true, 12000),
                new AiZoneOption(2, null, SIGNIZonePosition.RIGHT, false, true, 3000, false, 0));
        AiPromptContext zoneCtx = new AiPromptContext(PromptKind.TARGET_ZONE, "Zone", "", null, false);
        List<Integer> zPick1 = hard.chooseZoneIndices(salvoBoard, zoneCtx, oppZones, 1, 1);
        assertEquals(1, zPick1.size(), "Gigantic Salvo 1st lock picks 1 zone");
        SIGNIZonePosition firstLocked = oppZones.get(zPick1.get(0)).position;
        AiStateSerializer.recordLockedOppSigniZone(salvoBoard.turnCount, firstLocked);

        List<Integer> zPick2 = hard.chooseZoneIndices(salvoBoard, zoneCtx, oppZones, 1, 1);
        assertEquals(1, zPick2.size(), "Gigantic Salvo 2nd lock picks 1 zone");
        SIGNIZonePosition secondLocked = oppZones.get(zPick2.get(0)).position;
        assertTrue(secondLocked != firstLocked,
                "Gigantic Salvo 2nd lock MUST choose a DIFFERENT opponent SIGNI zone! first=" + firstLocked + ", second=" + secondLocked);
        AiStateSerializer.recordLockedOppSigniZone(salvoBoard.turnCount, secondLocked);

        List<Integer> zPick3 = hard.chooseZoneIndices(salvoBoard, zoneCtx, oppZones, 1, 1);
        SIGNIZonePosition thirdLocked = oppZones.get(zPick3.get(0)).position;
        assertTrue(thirdLocked != firstLocked && thirdLocked != secondLocked,
                "3rd lock picks the remaining 3rd zone: " + thirdLocked);
        AiStateSerializer.recordLockedOppSigniZone(salvoBoard.turnCount, thirdLocked);
        assertEquals(3, AiStateSerializer.countLockedOppSigniZonesThisTurn(salvoBoard.turnCount),
                "All 3 opponent SIGNI zones tracked as locked");

        // 3. WX26-P1-105 Code Eat Sesame Oil: picks Trash Green SIGNI matching facing opponent power + 2nd distinct opp power!
        AiBoardSnapshot sesameBoard = makeBoard(3, 5, 4, 4,
                Collections.singletonList(new LaneSnapshot(SIGNIZonePosition.CENTER, true, "Code Eat Sesame Oil", 3, 12000, false)),
                Arrays.asList(
                        new LaneSnapshot(SIGNIZonePosition.LEFT, true, "Opp Boss", 3, 12000, false),
                        new LaneSnapshot(SIGNIZonePosition.CENTER, true, "Opp Blocker", 2, 8000, false),
                        new LaneSnapshot(SIGNIZonePosition.RIGHT, true, "Opp Small", 1, 3000, false)));
        AiStateSerializer.recordLastEnteredOwnSigni(sesameBoard.turnCount, SIGNIZonePosition.CENTER, "Code Eat Sesame Oil");
        List<AiCardOption> trashGreen = Arrays.asList(
                new AiCardOption(0, null, null, "Small 3k", "WX26-P1-101", "SIGNI", 1, 3000, "GREEN", true, CardLocation.TRASH, false, false, false),
                new AiCardOption(1, null, null, "Mid 5k", "WX26-P1-102", "SIGNI", 2, 5000, "GREEN", true, CardLocation.TRASH, false, false, false),
                new AiCardOption(2, null, null, "BlockerMatch 8k #1", "WX26-P1-099", "SIGNI", 2, 8000, "GREEN", true, CardLocation.TRASH, false, false, false),
                new AiCardOption(3, null, null, "BlockerMatch 8k #2", "WX26-P1-099", "SIGNI", 2, 8000, "GREEN", true, CardLocation.TRASH, false, false, false),
                new AiCardOption(4, null, null, "BossMatch 12k", "WX26-P1-061", "SIGNI", 3, 12000, "GREEN", true, CardLocation.TRASH, false, false, false));
        AiPromptContext underCtx = new AiPromptContext(PromptKind.SEARCH_DECK, "Trash",
                "Target up to 2 green SIGNI from your trash, and put them under this SIGNI.", TargetHint.UNDER, true);
        List<Integer> sesamePicks = hard.chooseCardIndices(sesameBoard, underCtx, trashGreen, 0, 2);
        assertEquals(2, sesamePicks.size(), "Sesame Oil picks 2 distinct-power green SIGNI from trash");
        int p1 = (int) trashGreen.get(sesamePicks.get(0)).power;
        int p2 = (int) trashGreen.get(sesamePicks.get(1)).power;
        assertEquals(8000, p1, "Sesame Oil Pick #1 MUST match facing opponent SIGNI power (8000), got " + p1);
        assertTrue(p2 != 8000 && (p2 == 12000 || p2 == 3000),
                "Sesame Oil Pick #2 MUST be a distinct opponent SIGNI power (12000/3000, not duplicate 8000), got " + p2);

        AiStateSerializer.resetDefenseTracking();
        System.out.println("[PASS] testExchangeEnhanceGiganticSalvoAndSesameOil");
    }

    private static void testRilTacticsAndLrigGuardProtection() {
        HeuristicDecisionProvider hard = new HeuristicDecisionProvider(AiDifficulty.HARD);

        // 1. WX26-P1-037 Blazing Sword Heirloom: hold when opponent has 0 matching <=10000 SIGNI & hand has playable cards!
        AbilityProfile heirloom = AiAbilityClassifier.classifyText(
                "Target 1 of your opponent's SIGNI with power 10000 or less, and banish it. Look at the top 5 cards of your deck. Reveal up to 2 <<Valor>> SIGNI from among them, add them to your hand.",
                0, null, 0, 0, 0, false, false, false, true, false, false, true);
        AiCardOption handLv1a = new AiCardOption(0, null, null, "Billy the Kid", "WX26-P1-075", "SIGNI",
                1, 2000, "RED", true, CardLocation.HAND, false, false, false);
        AiCardOption handLv1b = new AiCardOption(1, null, null, "Li Mu", "WX26-P1-081", "SIGNI",
                1, 3000, "RED", true, CardLocation.HAND, false, false, false);
        AiCardOption handServ = new AiCardOption(2, null, null, "Servant #", "WX26-P1-122", "SIGNI",
                1, 3000, "COLORLESS", true, CardLocation.HAND, true, false, false);
        List<AiCardOption> goodHand = Arrays.asList(handLv1a, handLv1b, handServ);
        AiBoardSnapshot oppEmptyBoard = new AiBoardSnapshot(
                3, GamePhase.MAIN, true, false, 2, 5.0, 0, "RED", false,
                6, 6, 3, 5, 28, 28, 2, 2, new EnumMap<>(CardColor.class),
                Collections.emptyList(), Collections.emptyList(),
                1, 2, 2, 1, false, 2, new EnumMap<>(CardColor.class), 1, goodHand);
        double heirloomEmpty = AiMainPhasePlanner.scoreMainPhaseAbility(oppEmptyBoard, heirloom, true, AiDifficulty.HARD);
        assertTrue(heirloomEmpty < 0.0, "WX26-P1-037 Blazing Sword Heirloom held when opp has 0 SIGNI: " + heirloomEmpty);

        AiBoardSnapshot oppHasTargetBoard = new AiBoardSnapshot(
                3, GamePhase.MAIN, true, false, 2, 5.0, 0, "RED", false,
                6, 6, 3, 5, 28, 28, 2, 2, new EnumMap<>(CardColor.class),
                Collections.emptyList(),
                Collections.singletonList(new LaneSnapshot(SIGNIZonePosition.CENTER, true, "Opp 8k", 2, 8000, false)),
                1, 2, 2, 1, false, 2, new EnumMap<>(CardColor.class), 1, goodHand);
        double heirloomWithTarget = AiMainPhasePlanner.scoreMainPhaseAbility(oppHasTargetBoard, heirloom, true, AiDifficulty.HARD);
        assertTrue(heirloomWithTarget > 80.0, "WX26-P1-037 fires when opp has <=10000 SIGNI: " + heirloomWithTarget);

        // 2. WX24-D2-08 Flaming Shield from Both Ends: NEVER fires in own ATTACK_PRE, still fires in opp ATTACK_DEF!
        AbilityProfile flamingShield = AiAbilityClassifier.classifyText(
                "Target up to 2 of your opponent's SIGNI with power 20000 or less, and until end of turn, they gain: Can't attack.",
                3, null, 0, 0, 0, false, false, false, true, false, false, true);
        assertTrue(!flamingShield.removesOppSigni, "WX24-D2-08 can't-attack is NOT classified as removesOppSigni");
        assertTrue(flamingShield.blocksDamageOrAttack, "WX24-D2-08 IS classified as blocksDamageOrAttack");
        AiBoardSnapshot ownAtkPre = makeBoard(3, 5, 3, 5,
                Collections.singletonList(new LaneSnapshot(SIGNIZonePosition.CENTER, true, "Sanayuki", 3, 13000, false)),
                Collections.singletonList(new LaneSnapshot(SIGNIZonePosition.CENTER, true, "Opp 12k", 3, 12000, false)));
        double shieldAtkPre = AiMainPhasePlanner.scoreAttackPreAbility(ownAtkPre, flamingShield, AiDifficulty.HARD);
        assertTrue(shieldAtkPre < 0.0, "WX24-D2-08 NEVER fires during own ATTACK_PRE: " + shieldAtkPre);

        AiBoardSnapshot oppAtkDef = new AiBoardSnapshot(
                6, GamePhase.ATTACK_DEF, false, false, 3, 6.0, 0, "RED", false,
                3, 4, 3, 4, 22, 22, 5, 4, new EnumMap<>(CardColor.class),
                Collections.emptyList(),
                Arrays.asList(
                        new LaneSnapshot(SIGNIZonePosition.LEFT, true, "Opp1", 3, 12000, false),
                        new LaneSnapshot(SIGNIZonePosition.CENTER, true, "Opp2", 3, 12000, false)));
        double shieldDef = AiMainPhasePlanner.scoreDefenseAbility(oppAtkDef, flamingShield, AiDifficulty.HARD);
        assertTrue(shieldDef > 20.0, "WX24-D2-08 still strongly fires during opp ATTACK_DEF against 2 open attackers: " + shieldDef);

        // 3. Rise SIGNI NEVER Rises onto an already-Risen upright SIGNI!
        AiBoardSnapshot riseBoard = makeBoard(3, 5, 5, 4,
                Arrays.asList(
                        new LaneSnapshot(SIGNIZonePosition.LEFT, true, "Sanayuki", 3, 13000, false, false, false, false, false, true, 1, true),
                        new LaneSnapshot(SIGNIZonePosition.CENTER, true, "Arash", 2, 8000, false, false, false, false, false, false, 1, false)),
                Collections.singletonList(new LaneSnapshot(SIGNIZonePosition.CENTER, true, "Opp", 2, 8000, false)));
        AiCardOption secondRise = new AiCardOption(0, null, null, "Arthur", "WX26-P1-055", "SIGNI",
                3, 12000, "RED", true, CardLocation.HAND, false, false, false,
                false, false, false, false, false, false, true, "=R Put on 1 of your SIGNI");
        double riseOnRiseScore = AiBoardEvaluator.scoreSigniPlay(riseBoard, secondRise, SIGNIZonePosition.LEFT, AiDifficulty.HARD);
        double riseOnBaseScore = AiBoardEvaluator.scoreSigniPlay(riseBoard, secondRise, SIGNIZonePosition.CENTER, AiDifficulty.HARD);
        assertTrue(riseOnRiseScore < 0.0, "Rise SIGNI refuses to Rise onto already-Risen upright Sanayuki: " + riseOnRiseScore);
        assertTrue(riseOnBaseScore > 0.0, "Rise SIGNI happily Rises onto non-Rise base SIGNI Arash: " + riseOnBaseScore);

        // 4. WX26-P1-075 Billy the Kid:
        //    (a) @E [Discard 1 Valor]: Banish <=5000 -> skip YES/NO when opp has 0 SIGNI or only 12000 SIGNI!
        AiPromptContext billyEnterCtx = new AiPromptContext(PromptKind.CHOICE_YES_NO, "Activate?",
                "@E [Discard 1 <<Valor>> SIGNI]: Target 1 of your opponent's SIGNI with power 5000 or less, and banish it.", null, true);
        assertTrue(!hard.chooseYesNo(oppEmptyBoard, billyEnterCtx), "Billy @E declines discard when opp has 0 SIGNI");
        assertTrue(!hard.chooseYesNo(oppHasTargetBoard, billyEnterCtx), "Billy @E declines discard when opp only has 8000 SIGNI (>5000)");
        AiBoardSnapshot opp3kBoard = makeBoard(1, 7, 7, 1, Collections.emptyList(),
                Collections.singletonList(new LaneSnapshot(SIGNIZonePosition.LEFT, true, "Opp 3k", 1, 3000, false)));
        assertTrue(hard.chooseYesNo(opp3kBoard, billyEnterCtx), "Billy @E accepts discard when opp has <=5000 SIGNI");

        //    (b) @A $T1 #C: Discard up to 3, draw equal -> don't burn Coin when hand is already playable!
        AbilityProfile billyAct = AiAbilityClassifier.classifyText(
                "@A $T1 #C: Discard up to 3 cards from your hand. Draw cards equal to the number of cards discarded this way.",
                0, null, 1, 0, 0, false, false, false, false, false, false, true);
        assertTrue(billyAct.isHandCycleLoot && !billyAct.drawsOrSearches, "Billy @A classified as isHandCycleLoot (0-net cycle)");
        double billyGoodHandScore = AiMainPhasePlanner.scoreMainPhaseAbility(oppEmptyBoard, billyAct, false, AiDifficulty.HARD);
        assertTrue(billyGoodHandScore < 0.0, "Billy @A skips spending 1 Coin when hand already has playable cards: " + billyGoodHandScore);

        // 5. Skip Guard when already protected from LRIG damage (e.g. Paul Bunyan LB / LRIG Barrier / active damage block)!
        AiBoardSnapshot protectedGuardBoard = new AiBoardSnapshot(
                5, GamePhase.ATTACK_LRIG, false, true, 3, 6.0, 0, "RED", false,
                3, 4, 4, 4, 24, 24, 3, 3, new EnumMap<>(CardColor.class),
                Collections.emptyList(), Collections.emptyList(),
                1, 4, 4, 3, false, 0, new EnumMap<>(CardColor.class), 2, goodHand,
                0, 0, Collections.emptyList(), 0, 0, "", true);
        assertTrue(!AiBoardEvaluator.shouldGuard(protectedGuardBoard, AiDifficulty.HARD),
                "shouldGuard returns FALSE when ownLrigDamageProtected=true (Paul Bunyan LB / LRIG Barrier)");
        assertTrue(!hard.chooseYesNo(protectedGuardBoard, new AiPromptContext(PromptKind.GUARD_YES_NO, "Guard?", "", null, true)),
                "GUARD_YES_NO declines Guard when LRIG damage is already prevented");
        assertEquals(-1, hard.chooseCostIndex(protectedGuardBoard, new AiPromptContext(PromptKind.GUARD_COST, "Guard", "", null, true),
                Collections.singletonList(0), true), "GUARD_COST skips Guard when LRIG damage is already prevented");
        assertEquals(0, hard.chooseCardIndices(protectedGuardBoard, new AiPromptContext(PromptKind.GUARD_YES_NO, "Guard", "", null, true),
                Collections.singletonList(handServ), 0, 1).size(), "CardPicker Guard skips picking Servant when LRIG protected");

        System.out.println("[PASS] testRilTacticsAndLrigGuardProtection");
    }

    private static void testDeckAnalyzerStaticAndCacheRoundtrip() throws Exception {
        DeckFileLoader.ensureCardsLoaded();

        // 1. Princess Ripple deck -> detects SONG_FRAGMENT + #F Ener priority!
        Path ripplePath = Path.of("decks", "wixoss diva 2026 autumn", "top16", "01_1st_Ripple_Yamada.deck");
        if (Files.exists(ripplePath)) {
            DeckFileLoader.ParsedDeck d = DeckFileLoader.loadDeck(ripplePath);
            AiDeckPlaybook pb = AiDeckAnalyzer.analyzeStatic(d.mainDeck, d.lrigDeck);
            assertTrue(!pb.deckHash.isEmpty(), "Ripple deck hash is non-empty");
            assertTrue(pb.lrigName.toLowerCase().contains("ripple"), "Ripple boss LRIG detected: " + pb.lrigName);
            assertTrue(pb.hasMechanic(DeckMechanic.SONG_FRAGMENT), "Ripple deck detects SONG_FRAGMENT mechanic");
            assertTrue(!pb.enerPriorityNames.isEmpty(), "Ripple deck detects #F Song Fragment cards for enerPriority");
            String prompt = AiDeckAnalyzer.buildDeckAnalysisPrompt(d.mainDeck, d.lrigDeck, pb);
            assertTrue(prompt.contains("LRIG_DECK:") && prompt.contains("MAIN_DECK:"), "Deck analysis prompt has LRIG & MAIN sections");
        }

        // 2. Tawil/Liwat deck -> detects ANGEL dominant tribal class & Liwat/Tawil LRIG!
        Path tawilPath = Path.of("decks", "wixoss diva 2026 autumn", "top16", "03_TOP4_Tawil_Urushiha.deck");
        if (Files.exists(tawilPath)) {
            DeckFileLoader.ParsedDeck d = DeckFileLoader.loadDeck(tawilPath);
            AiDeckPlaybook pb = AiDeckAnalyzer.analyzeStatic(d.mainDeck, d.lrigDeck);
            assertTrue(pb.dominantClasses.contains("ANGEL"), "Tawil/Liwat deck detects ANGEL dominant class: " + pb.dominantClasses);
            assertTrue(pb.lrigName.toLowerCase().contains("liwat") || pb.lrigName.toLowerCase().contains("tawil"),
                    "Tawil/Liwat boss LRIG detected: " + pb.lrigName);
        }

        // 2b. Piruluk deck -> detects HAND_DISRUPTION!
        Path pirulukPath = Path.of("decks", "wixoss diva 2026 autumn", "top16", "16_TOP16_Piruluk_Wakku.deck");
        if (Files.exists(pirulukPath)) {
            DeckFileLoader.ParsedDeck d = DeckFileLoader.loadDeck(pirulukPath);
            AiDeckPlaybook pb = AiDeckAnalyzer.analyzeStatic(d.mainDeck, d.lrigDeck);
            assertTrue(pb.hasMechanic(DeckMechanic.HAND_DISRUPTION) || pb.hasMechanic(DeckMechanic.FREEZE_CONTROL),
                    "Piruluk deck detects HAND_DISRUPTION or FREEZE_CONTROL: " + pb.detectedMechanics);
        }

        // 3. Mel deck -> detects ACCE_CRAFT
        Path melPath = Path.of("decks", "WX26_P1_Mel.deck");
        if (Files.exists(melPath)) {
            DeckFileLoader.ParsedDeck d = DeckFileLoader.loadDeck(melPath);
            AiDeckPlaybook pb = AiDeckAnalyzer.analyzeStatic(d.mainDeck, d.lrigDeck);
            assertTrue(pb.hasMechanic(DeckMechanic.ACCE_CRAFT), "Mel deck detects ACCE_CRAFT mechanic");
        }

        // 4. Playbook JSON roundtrip + LLM merge preserves static detections
        Map<String, ArtsTimingRole> arts = new LinkedHashMap<>();
        arts.put("Test Defense ARTS", ArtsTimingRole.DEFENSE_SAVE);
        AiDeckPlaybook staticPb = new AiDeckPlaybook(
                "abcdef1234567890", "Princess Ripple, Level 3", "Song Fragment",
                "Charge #F cards into Ener.", Collections.singletonList("Charge #F early"),
                EnumSet.of(DeckMechanic.SONG_FRAGMENT), Collections.singleton("WATER_BEAST"),
                Collections.singleton("Ripple Lv1"), Collections.singleton("Song Card A"),
                Collections.singleton("Boss Card"), arts, PlaybookSource.STATIC, "");

        String llmJson = "{\"archetype\":\"Blue Song Control\",\"gameplan\":\"Grow to Lv3 and loop Song Fragments.\",\"combos\":[\"Put Song Card A in Ener\",\"Draw 4 with Exceed 3\"],\"mulliganKeep\":[\"Starter SIGNI\"],\"enerPriority\":[\"Song Card B\"],\"keyCards\":[\"Finisher Lv3\"],\"artsTiming\":{\"Big Finisher\":\"ATTACK_FINISHER\"}}";
        AiDeckPlaybook llmPart = AiDeckPlaybook.fromLlmJson(llmJson, staticPb.deckHash, staticPb.lrigName, "qwen3:4b");
        assertTrue(llmPart != null, "fromLlmJson parses valid LLM playbook");
        AiDeckPlaybook merged = staticPb.mergeWithLlm(llmPart);
        assertEquals(PlaybookSource.LLM_SYNTHESIZED, merged.source, "Merged playbook is LLM_SYNTHESIZED");
        assertTrue(merged.hasMechanic(DeckMechanic.SONG_FRAGMENT), "Merged preserves static SONG_FRAGMENT");
        assertTrue(merged.isEnerPriority("Song Card A") && merged.isEnerPriority("Song Card B"), "Merged unions enerPriority");
        assertEquals(ArtsTimingRole.ATTACK_FINISHER, merged.getArtsTiming("Big Finisher"), "Merged includes LLM artsTiming");

        String serialized = merged.toJson();
        AiDeckPlaybook restored = AiDeckPlaybook.fromJson(serialized);
        assertTrue(restored != null, "Playbook JSON roundtrip succeeds");
        assertEquals("Blue Song Control", restored.archetype, "Roundtrip preserves archetype");
        assertEquals(PlaybookSource.LLM_SYNTHESIZED, restored.source, "Roundtrip preserves source");
        assertTrue(restored.hasMechanic(DeckMechanic.SONG_FRAGMENT), "Roundtrip preserves mechanics");
        assertTrue(restored.toCompactPromptBlock().contains("PLAYBOOK:"), "Compact prompt block has PLAYBOOK header");

        System.out.println("[PASS] testDeckAnalyzerStaticAndCacheRoundtrip");
    }

    private static void testUniversalMechanicsAndMainPhaseShield() {
        // 1. Princess Ripple Lv3 #F Song Fragment ability (was previously -10.0 and hidden!)
        AbilityProfile rippleFrag = AiAbilityClassifier.classifyText(
                "@A $T1 @[Put 1 card with #F from your ener zone into the trash]@: This LRIG uses the #F @[Song Fragment]@ ability of that card.",
                0, null, 0, 0, 0, false, true, false, false, false, false, true);
        assertTrue(rippleFrag.usesSpecialGimmick, "Ripple #F classified as usesSpecialGimmick");
        AiBoardSnapshot lv3Board = makeBoard(3, 5, 5, 4, Collections.emptyList(),
                Collections.singletonList(new LaneSnapshot(SIGNIZonePosition.CENTER, true, "Opp", 3, 12000, false)));
        double rippleScore = AiMainPhasePlanner.scoreMainPhaseAbility(lv3Board, rippleFrag, false, AiDifficulty.HARD);
        assertTrue(rippleScore > 0.0, "Ripple #F scores positive in Main Phase: " + rippleScore);

        // 2. Tawil-Tre Primal shield in Main Phase (was previously -60.0 and blocked!)
        AbilityProfile tawilPrimal = AiAbilityClassifier.classifyText(
                "@A $G1 @[@|Primal|@]@ %W0: Until the end of your opponent's next turn, this LRIG gains: @C: If you would be damaged, you may discard 1 card instead.",
                0, null, 0, 0, 0, false, false, false, false, false, false, true);
        assertTrue(tawilPrimal.isMainPhaseShield, "Tawil Primal classified as isMainPhaseShield");
        double tawilScore = AiMainPhasePlanner.scoreMainPhaseAbility(lv3Board, tawilPrimal, false, AiDifficulty.HARD);
        assertTrue(tawilScore > 20.0, "Tawil Primal scores strongly positive in Main Phase: " + tawilScore);

        // 3. Blue/Black opponent discard, Self-Mill, Direct Life Crush
        AbilityProfile oppDisc = AiAbilityClassifier.classifyText(
                "Your opponent discards 2 cards from their hand.", 1, null, 0, 0, 0, false, false, false, false, true, false, true);
        assertTrue(oppDisc.oppDiscards, "Opponent discard classified as oppDiscards");
        assertTrue(AiMainPhasePlanner.scoreMainPhaseAbility(lv3Board, oppDisc, false, AiDifficulty.HARD) > 0.0,
                "Opponent discard scores positive when opponent has cards in hand");

        AbilityProfile selfMill = AiAbilityClassifier.classifyText(
                "Put the top 4 cards of your deck into the trash.", 0, null, 0, 0, 0, false, false, false, false, false, false, true);
        assertTrue(selfMill.millsSelf, "Self-mill classified as millsSelf");

        AbilityProfile lifeCrush = AiAbilityClassifier.classifyText(
                "Crush 1 of your opponent's life cloth.", 2, null, 0, 0, 0, false, false, false, true, false, false, true);
        assertTrue(lifeCrush.crushesLife && !lifeCrush.healsOrAddsLife, "Direct Life Crush classified as crushesLife (not heal)");
        assertTrue(AiMainPhasePlanner.scoreMainPhaseAbility(lv3Board, lifeCrush, true, AiDifficulty.HARD) > 30.0,
                "Direct Life Crush scores high");

        // 4. Clean markup stripper for LLM prompts
        String cleaned = AiAbilityClassifier.cleanCardTextForPrompt("@A $T1 %B @[Trash 1 #F]@: Draw 2 cards.", 100);
        assertTrue(cleaned.contains("[Act]") && cleaned.contains("[B]") && cleaned.contains("[SongFrag]") && !cleaned.contains("@["),
                "cleanCardTextForPrompt strips Open!batoru markup cleanly: " + cleaned);

        // 5. Life Burst marker is "~#" (NOT "@B") in Open!batoru card text
        String lbCleaned = AiAbilityClassifier.cleanCardTextForPrompt("@A #D: Look at the top card.~#Choose one -- $$1 Draw a card.", 120);
        assertTrue(lbCleaned.contains("[LB]") && !lbCleaned.contains("~#"),
                "cleanCardTextForPrompt maps Life Burst marker ~# to [LB]: " + lbCleaned);

        System.out.println("[PASS] testUniversalMechanicsAndMainPhaseShield");
    }

    private static void testPlaybookGuidedMicroChoices() {
        AiDeckPlaybook ripplePb = new AiDeckPlaybook(
                "hash1", "Princess Ripple, Level 3", "Song Fragment Control",
                "Charge #F cards into Ener.", Collections.singletonList("Charge #F early"),
                EnumSet.of(DeckMechanic.SONG_FRAGMENT, DeckMechanic.HAND_DISRUPTION), Collections.emptySet(),
                Collections.singleton("Ripple Engine Lv1"), Collections.singleton("Melody Song #F"),
                Collections.singleton("Poseidona Boss"), Collections.emptyMap(), PlaybookSource.LLM_SYNTHESIZED, "qwen3:4b");

        Map<CardColor, Integer> enerByColor = new EnumMap<>(CardColor.class);
        enerByColor.put(CardColor.BLUE, 1);
        AiBoardSnapshot pbBoard = new AiBoardSnapshot(
                2, GamePhase.ENER, true, false, 1, 2.0, 0, "BLUE", false,
                6, 6, 5, 5, 28, 28, 1, 1, enerByColor,
                Collections.emptyList(), Collections.emptyList(),
                1, 0, 0, 1, false, 1, new EnumMap<>(CardColor.class), 0, Collections.emptyList(),
                0, 0, Collections.emptyList(), 0, 0, "", false, ripplePb);

        AiCardOption songCard = new AiCardOption(0, null, null, "Melody Song #F", "TEST-F", "SIGNI",
                2, 5000, "BLUE", true, CardLocation.HAND, false, false, false,
                false, false, false, false, false, false, false, "#F Draw 1");
        AiCardOption normalLv2 = new AiCardOption(1, null, null, "Poseidona Boss", "TEST-B", "SIGNI",
                2, 5000, "BLUE", true, CardLocation.HAND, false, false, false,
                false, false, false, false, false, false, false, "Normal Lv2");

        double songEnerScore = AiBoardEvaluator.scoreEnerCharge(pbBoard, songCard);
        double bossEnerScore = AiBoardEvaluator.scoreEnerCharge(pbBoard, normalLv2);
        assertTrue(songEnerScore > bossEnerScore + 30.0,
                "Playbook prioritizes charging #F Song Fragment card over Key Card: song=" + songEnerScore + " vs boss=" + bossEnerScore);

        AiCardOption engineLv1 = card(2, "Ripple Engine Lv1", "SIGNI", 2, 5000, "BLUE", true, false, false);
        AiCardOption randomLv2 = card(3, "Random Lv2", "SIGNI", 2, 5000, "BLUE", true, false, false);
        assertTrue(AiBoardEvaluator.scoreMulliganReturn(pbBoard, engineLv1) < AiBoardEvaluator.scoreMulliganReturn(pbBoard, randomLv2),
                "Playbook keeps mulliganKeep card over identical generic card");

        double discModeScore = AiBoardEvaluator.scoreModeChoice(pbBoard, "Your opponent discards 1 card from their hand.");
        double vanillaModeScore = AiBoardEvaluator.scoreModeChoice(pbBoard, "Target 1 SIGNI.");
        assertTrue(discModeScore > vanillaModeScore, "Playbook HAND_DISRUPTION boosts discard mode choice");

        System.out.println("[PASS] testPlaybookGuidedMicroChoices");
    }

    private static void testCardTextPromptAndOverlayLlmSchemas() {
        AiDeckPlaybook pb = new AiDeckPlaybook(
                "hash2", "Princess Ripple, Level 3", "Song Fragment Control",
                "Charge #F cards and trigger Song Fragments.", Collections.singletonList("Charge #F early"),
                EnumSet.of(DeckMechanic.SONG_FRAGMENT), Collections.emptySet(),
                Collections.emptySet(), Collections.singleton("Song Card"), Collections.emptySet(),
                Collections.emptyMap(), PlaybookSource.LLM_SYNTHESIZED, "qwen3:4b");

        Map<CardColor, Integer> ener = new EnumMap<>(CardColor.class);
        ener.put(CardColor.BLUE, 3);
        AiBoardSnapshot st = new AiBoardSnapshot(
                3, GamePhase.MAIN, true, false, 3, 6.0, 0, "BLUE", false,
                5, 5, 5, 4, 24, 24, 3, 2, ener,
                Collections.emptyList(), Collections.emptyList(),
                1, 4, 2, 3, false, 0, new EnumMap<>(CardColor.class), 2, Collections.emptyList(),
                0, 0, Collections.emptyList(), 2, 1, "", false, pb);

        List<AiFreeAction> opts = Arrays.asList(
                AiFreeAction.pass("end main phase"),
                new AiFreeAction(FreeActionKind.ACTIVATE_FIELD_ABILITY, "Princess Ripple [Act, 0E: Special] @0",
                        null, null, null, null, 26.0, "Trash 1 [SongFrag] from Ener: use its ability.")
        );
        String freePrompt = LlmDecisionProvider.buildFreeActionPrompt(st, opts, AiDifficulty.HARD, true);
        assertTrue(freePrompt.contains("PLAYBOOK:") && freePrompt.contains("Song Fragment Control"),
                "FreeAction prompt injects PLAYBOOK header");
        assertTrue(freePrompt.contains("EnerColors=B3") && freePrompt.contains("Trash 4/2"),
                "FreeAction prompt shows EnerColors and Trash counts");
        assertTrue(freePrompt.contains(":: Trash 1 [SongFrag]"),
                "FreeAction prompt includes real card effectSnippet after ::");

        // Multi-choice overlay prompt & schema (including valid empty Mulligan [] when minPicks==0)
        String cardPrompt = LlmDecisionProvider.buildCardChoicePrompt(st,
                new AiPromptContext(PromptKind.MULLIGAN, "Mulligan", "Return cards", null, true),
                Arrays.asList(card(0, "Card A", "SIGNI", 1, 3000, "BLUE", true, false, false),
                        card(1, "Card B", "SIGNI", 3, 12000, "BLUE", true, false, false)),
                0, 2, true);
        assertTrue(cardPrompt.contains("PROMPT: MULLIGAN") && cardPrompt.contains("RETURN/REDRAW"),
                "Mulligan prompt explains return semantics");
        assertTrue(cardPrompt.contains("(heuristic="),
                "Overlay card prompt attaches heuristic score guidance");

        String enerPrompt = LlmDecisionProvider.buildCardChoicePrompt(st,
                new AiPromptContext(PromptKind.ENER_CHARGE, "Ener Charge", "Select 0 or 1", null, true),
                Arrays.asList(card(0, "Servant #", "SIGNI", 1, 1000, "COLORLESS", true, true, false),
                        card(1, "Lv3 Ace", "SIGNI", 3, 12000, "BLUE", true, false, false)),
                0, 1, true);
        assertTrue(enerPrompt.contains("(heuristic="),
                "ENER_CHARGE prompt attaches heuristic score guidance");

        String multiReq = LlmDecisionProvider.buildMultiChoiceRequestJson(
                "http://localhost:11434/v1/chat/completions", "qwen3:4b", "sys", cardPrompt);
        assertTrue(multiReq.contains("\"json_schema\"") && multiReq.contains("\"choices\"")
                        && multiReq.contains("\"reasoning_effort\":\"none\"")
                        && multiReq.contains("\"max_tokens\":320"),
                "Multi-choice Ollama request uses strict json_schema + reasoning_effort=none + max_tokens=320");

        List<Integer> emptyMulligan = LlmDecisionProvider.parseMultiChoiceIndicesAllowEmpty("{\"choices\": []}", 5, 0, 5);
        assertTrue(emptyMulligan != null && emptyMulligan.isEmpty(), "Empty [] is valid when minPicks==0 (keep all)");
        List<Integer> invalidEmpty = LlmDecisionProvider.parseMultiChoiceIndicesAllowEmpty("{\"choices\": []}", 5, 1, 2);
        assertTrue(invalidEmpty == null, "Empty [] returns null (triggers fallback) when minPicks>=1");

        // Yes/No schema & parser
        String ynReq = LlmDecisionProvider.buildYesNoRequestJson(
                "http://localhost:11434/v1/chat/completions", "qwen3:4b", "sys", "prompt");
        assertTrue(ynReq.contains("\"yes\"") && ynReq.contains("\"boolean\"") && ynReq.contains("\"max_tokens\":192"),
                "Yes/No schema enforces boolean yes + max_tokens=192");
        assertEquals(20000, offline.common.OfflineConfig.DEFAULT_LLM_TIMEOUT_MS,
                "Default LLM timeout is 20000ms (20s)");
        assertEquals("470+45tok",
                LlmPromptAndProtocol.parseTokenUsage("{\"usage\":{\"prompt_tokens\":470,\"completion_tokens\":45,\"total_tokens\":515}}"),
                "parseTokenUsage extracts prompt+completion tokens cleanly");
        assertEquals("https://integrate.api.nvidia.com/v1/models",
                LlmPromptAndProtocol.deriveModelsUrl("https://integrate.api.nvidia.com/v1/chat/completions"),
                "deriveModelsUrl derives /v1/models cleanly for NVIDIA NIM");
        assertEquals(Arrays.asList("meta/llama-3.3-70b-instruct", "qwen/qwen2.5-72b-instruct"),
                LlmPromptAndProtocol.parseOpenAiModelsList("{\"data\":[{\"id\":\"qwen/qwen2.5-72b-instruct\"},{\"id\":\"meta/llama-3.3-70b-instruct\"}]}"),
                "parseOpenAiModelsList parses and sorts OpenAI/NVIDIA model IDs");

        // Verify "content": null does not grab "refusal" and NVIDIA NIM payload disables thinking in-game
        String nullContentResp = "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":null,\"refusal\":null}}]}";
        assertEquals("", LlmDecisionProvider.extractAssistantContent(nullContentResp),
                "extractAssistantContent returns empty string when content is null (never grabs refusal)");
        String nvidiaBody = LlmDecisionProvider.buildChatCompletionRequestJson(
                "https://integrate.api.nvidia.com/v1/chat/completions", "qwen/qwen4-35b-a3b", "sys", "usr");
        assertTrue(nvidiaBody.contains("\"chat_template_kwargs\":{\"enable_thinking\":false}"),
                "NVIDIA NIM request disables thinking in-game via chat_template_kwargs");
        assertEquals(Boolean.TRUE, LlmDecisionProvider.parseYesNoChoice("{\"yes\": true}"), "parseYesNoChoice true");
        assertEquals(Boolean.FALSE, LlmDecisionProvider.parseYesNoChoice("<think>no</think>{\"yes\":false}"), "parseYesNoChoice false");
        assertTrue(LlmDecisionProvider.parseYesNoChoice("garbage") == null, "parseYesNoChoice invalid -> null");

        System.out.println("[PASS] testCardTextPromptAndOverlayLlmSchemas");
    }

    private static void testEmblemArtsFirstPlayAndDefenseArtsAttackGuard() {
        // 1. All 5 permanent game-long Emblem ARTS MUST play FIRST on Turn 1 (even with 0 opp SIGNI & full Lv1 hand!)
        List<AiCardOption> t1GoodHand = Arrays.asList(
                card(0, "Lv1 A", "SIGNI", 1, 3000, "BLUE", true, false, false),
                card(1, "Lv1 B", "SIGNI", 1, 3000, "BLUE", true, false, false),
                card(2, "Lv1 C", "SIGNI", 1, 3000, "BLUE", true, false, false),
                card(3, "Servant #", "SIGNI", 1, 2000, "COLORLESS", true, true, false),
                card(4, "Lv2 A", "SIGNI", 2, 5000, "BLUE", true, false, false));
        AiBoardSnapshot turn1EmptyOpp = new AiBoardSnapshot(
                1, GamePhase.MAIN, true, false, 1, 2.0, 0, "BLUE", false,
                7, 7, 5, 5, 30, 30, 1, 0, new EnumMap<>(CardColor.class),
                Collections.emptyList(), Collections.emptyList(),
                1, 0, 0, 0, false, 1, new EnumMap<>(CardColor.class), 0, t1GoodHand);

        String[] emblemDescs = new String[]{
                "During this game, you gain the following abilities: @C: Your maximum hand size is increased by 2. @U: At the beginning of your ener phase, draw 1 card.",
                "During this game, you gain the following abilities: @C: Your opponent can't [[Guard]] unless they pay %X. @A $T1: Gain 1 [[LRIG Barrier]].",
                "During this game, you gain the following abilities: @U: Whenever your opponent's Life Burst activates, trash 1 opp ener. @A $T1: Target 1 of your opponent's SIGNI, and banish it.",
                "During this game, you gain the following abilities: @C: Guard from ener. @U: At the beginning of your ener phase, [[Ener Charge 1]].",
                "During this game, you gain the following abilities: @U $G1: Opponent refresh penalty. @U $T1: Target 1 of your opponent's SIGNI, power -5000."
        };
        String[] emblemNames = new String[]{
                "Blizzard Wing", "Star Dust", "Riding Through the Flames", "One Form Divided into Many", "Scissor Hands"
        };
        for (int i = 0; i < emblemDescs.length; i++) {
            AbilityProfile p = AiAbilityClassifier.classifyText(emblemDescs[i], 0, null, 0, 0, 0,
                    false, false, false, true, false, false, true);
            assertTrue(p.isGameLongEmblem, emblemNames[i] + " classified as isGameLongEmblem");
            assertTrue(AiBoardEvaluator.isAbilityUsefulForBoard(turn1EmptyOpp, emblemDescs[i], false, true, false, false, 0),
                    emblemNames[i] + " is ALWAYS useful on Turn 1 even with 0 opp SIGNI");
            double sc = AiMainPhasePlanner.scoreMainPhaseAbility(turn1EmptyOpp, p, true, AiDifficulty.HARD);
            assertTrue(sc >= 150.0, emblemNames[i] + " plays FIRST on Turn 1 (score >= 150): " + sc);
            assertTrue(AiAbilityClassifier.describeCompact(emblemNames[i], p).contains("Emblem"),
                    emblemNames[i] + " compact label includes Emblem tag");
        }

        // 2. Saint Veil (opponent-turn defense ARTS) NEVER fires during AI's own ATTACK_PRE!
        AbilityProfile saintVeil = AiAbilityClassifier.classifyText(
                "Choose 1 of the following: $$1 Look at top 5, put up to 2 into ener. $$2 If it is your opponent's turn, you may pay %W %X. All opponent LRIG and SIGNI lose abilities.",
                0, null, 0, 0, 0, false, false, false, true, false, false, true);
        assertTrue(saintVeil.hasOpponentTurnClause, "Saint Veil classified with hasOpponentTurnClause");
        AiBoardSnapshot nonLethalAtkPre = new AiBoardSnapshot(
                2, GamePhase.ATTACK_PRE, true, false, 1, 2.0, 2, "WHITE", false,
                7, 7, 4, 4, 28, 28, 3, 2, new EnumMap<>(CardColor.class),
                Collections.singletonList(new LaneSnapshot(SIGNIZonePosition.CENTER, true, "Own Lv1", 1, 3000, false)),
                Collections.singletonList(new LaneSnapshot(SIGNIZonePosition.CENTER, true, "Opp Lv1", 1, 3000, false)));
        assertTrue(AiMainPhasePlanner.scoreAttackPreAbility(nonLethalAtkPre, saintVeil, "Saint Veil", AiDifficulty.HARD) < 0.0,
                "Saint Veil NEVER fires during own ATTACK_PRE");

        // 3. Gothically Boundary (Defense-role Attack removal ARTS):
        //    HOLD during own non-lethal ATTACK_PRE (Turn 2, oppLife=7), FIRE on LETHAL ATTACK_PRE, and FIRE on opp ATTACK_DEF!
        AbilityProfile gothically = AiAbilityClassifier.classifyText(
                "Target 1 of your opponent's SIGNI with power 8000 or less, and return it to their hand. &E4 or more@0 Instead, target 1 of your opponent's SIGNI, and return it to their hand.",
                1, null, 0, 0, 0, false, false, false, true, false, true, false);
        double gothNonLethal = AiMainPhasePlanner.scoreAttackPreAbility(nonLethalAtkPre, gothically, "Gothically Boundary", AiDifficulty.HARD);
        assertTrue(gothNonLethal < 0.0, "Gothically Boundary HELD during own non-lethal Turn 2 ATTACK_PRE: " + gothNonLethal);

        AiBoardSnapshot lethalAtkPre = new AiBoardSnapshot(
                7, GamePhase.ATTACK_PRE, true, false, 3, 6.0, 6, "WHITE", false,
                4, 1, 4, 2, 18, 18, 4, 2, new EnumMap<>(CardColor.class),
                Arrays.asList(
                        new LaneSnapshot(SIGNIZonePosition.LEFT, true, "Own A", 3, 12000, false),
                        new LaneSnapshot(SIGNIZonePosition.CENTER, true, "Own B", 2, 8000, false)),
                Collections.singletonList(new LaneSnapshot(SIGNIZonePosition.CENTER, true, "Opp Blocker", 2, 8000, false)));
        double gothLethal = AiMainPhasePlanner.scoreAttackPreAbility(lethalAtkPre, gothically, "Gothically Boundary", AiDifficulty.HARD);
        assertTrue(gothLethal > 40.0, "Gothically Boundary FIRES when closing out LETHAL ATTACK_PRE: " + gothLethal);

        AiBoardSnapshot oppDefBoard = new AiBoardSnapshot(
                5, GamePhase.ATTACK_DEF, false, false, 2, 4.0, 2, "WHITE", false,
                3, 5, 3, 4, 22, 22, 3, 3, new EnumMap<>(CardColor.class),
                Collections.emptyList(),
                Arrays.asList(
                        new LaneSnapshot(SIGNIZonePosition.LEFT, true, "Opp Attacker 1", 2, 8000, false),
                        new LaneSnapshot(SIGNIZonePosition.RIGHT, true, "Opp Attacker 2", 2, 8000, false)));
        double gothDef = AiMainPhasePlanner.scoreDefenseAbility(oppDefBoard, gothically, AiDifficulty.HARD);
        assertTrue(gothDef > 30.0, "Gothically Boundary FIRES during opponent ATTACK_DEF: " + gothDef);

        // 4. Trash-targeting ARTS (e.g. WX24-P4-032 Invitation to Beauty's Exhibition) MUST be held when Trash is empty or < 2!
        AbilityProfile beautyExhib = AiAbilityClassifier.classifyText(
                "Target up to 2 cards without #G [Guard] from your trash, and put them into the ener zone. If you placed one green card and another white, red, blue, or black card, draw 2 cards.",
                0, null, 0, 0, 0, false, false, false, true, false, false, true);
        assertTrue(beautyExhib.recoversTrash, "Invitation to Beauty's Exhibition classified with recoversTrash");
        AiBoardSnapshot emptyTrashT1 = new AiBoardSnapshot(
                1, GamePhase.MAIN, true, false, 1, 2.0, 0, "GREEN", false,
                7, 7, 5, 5, 30, 30, 1, 0, new EnumMap<>(CardColor.class),
                Collections.emptyList(), Collections.emptyList(),
                1, 0, 0, 0, false, 1, new EnumMap<>(CardColor.class), 0, t1GoodHand);
        assertTrue(AiMainPhasePlanner.scoreMainPhaseAbility(emptyTrashT1, beautyExhib, true, AiDifficulty.HARD) < -50.0,
                "Invitation to Beauty's Exhibition HELD when ownTrashCount == 0");

        AiBoardSnapshot oneTrashT2 = new AiBoardSnapshot(
                3, GamePhase.MAIN, true, false, 2, 5.0, 0, "GREEN", false,
                7, 7, 4, 4, 28, 28, 2, 1, new EnumMap<>(CardColor.class),
                Collections.emptyList(), Collections.emptyList(),
                2, 1, 0, 0, false, 2, new EnumMap<>(CardColor.class), 0, t1GoodHand);
        assertTrue(AiMainPhasePlanner.scoreMainPhaseAbility(oneTrashT2, beautyExhib, true, AiDifficulty.HARD) < 0.0,
                "Invitation to Beauty's Exhibition HELD when ownTrashCount == 1 (< 2 targets)");

        AiBoardSnapshot fullTrashT3 = new AiBoardSnapshot(
                5, GamePhase.MAIN, true, false, 3, 6.0, 0, "GREEN", false,
                6, 6, 4, 4, 24, 24, 2, 2, new EnumMap<>(CardColor.class),
                Collections.emptyList(), Collections.emptyList(),
                3, 4, 0, 0, false, 0, new EnumMap<>(CardColor.class), 0, t1GoodHand);
        assertTrue(AiMainPhasePlanner.scoreMainPhaseAbility(fullTrashT3, beautyExhib, true, AiDifficulty.HARD) > 40.0,
                "Invitation to Beauty's Exhibition PLAYED when ownTrashCount >= 2");

        System.out.println("[PASS] testEmblemArtsFirstPlayAndDefenseArtsAttackGuard");
    }

    private static void testJsonUtil() {
        assertEquals("", JsonUtil.escape(null), "JsonUtil.escape(null)");
        assertEquals("a\\\"b\\\\c\\nd\\re\\tf", JsonUtil.escape("a\"b\\c\nd\re\tf\u0001"),
                "JsonUtil.escape handles quotes, backslashes, whitespace, and control chars");
        System.out.println("[PASS] testJsonUtil");
    }

    private static void testRiseBaseSelectionAndLanePlanning() {
        // Reproduce Dona SUNNY Turn 5: CENTER = Kokkuri-san (Lv2 5000), RIGHT = Snow Queen (Lv3 12000 Ace), LEFT = empty
        AiBoardSnapshot board = new AiBoardSnapshot(
                5, GamePhase.MAIN, true, false, 3, 6.0, 2, "WHITE", false,
                5, 5, 4, 4, 24, 24, 2, 1, new EnumMap<>(CardColor.class),
                Arrays.asList(
                        new LaneSnapshot(SIGNIZonePosition.CENTER, true, "Kokkuri-san, Phantom Spirit", 2, 5000, false),
                        new LaneSnapshot(SIGNIZonePosition.RIGHT, true, "Snow Queen, Phantom War Apparition Princess", 3, 12000, false)),
                Collections.emptyList());

        AiCardOption kokkuriOpt = new AiCardOption(
                0, null, null, "Kokkuri-san, Phantom Spirit", "WX-KOK", "SIGNI", 2, 5000, "WHITE",
                true, CardLocation.SIGNI_CENTER, false, false, false, true, false, false, false, false, false, false, "");
        AiCardOption snowQueenOpt = new AiCardOption(
                1, null, null, "Snow Queen, Phantom War Apparition Princess", "WX-SNQ", "SIGNI", 3, 12000, "WHITE",
                true, CardLocation.SIGNI_RIGHT, false, false, false, true, true, false, false, false, false, false, "");

        AiPromptContext riseHintCtx = new AiPromptContext(
                AiDecisionProvider.PromptKind.TARGET_CARD, "Rise", "Choose a SIGNI on your field", TargetHint.RISE, true);
        double kokkuriRiseScore = AiBoardEvaluator.scoreTargetCard(board, riseHintCtx, kokkuriOpt, TargetHint.RISE);
        double snowQueenRiseScore = AiBoardEvaluator.scoreTargetCard(board, riseHintCtx, snowQueenOpt, TargetHint.RISE);
        assertTrue(kokkuriRiseScore > snowQueenRiseScore,
                "Rise target MUST prefer Lv2 Kokkuri-san (" + kokkuriRiseScore + ") over Lv3 Ace Snow Queen (" + snowQueenRiseScore + ")");

        // Even when TargetHint is null and only title/desc mentions Rise:
        AiPromptContext riseDescCtx = new AiPromptContext(
                AiDecisionProvider.PromptKind.TARGET_CARD, "Rise", "Select a SIGNI to Rise on", null, true);
        assertTrue(AiBoardEvaluator.scoreTargetCard(board, riseDescCtx, kokkuriOpt, null)
                        > AiBoardEvaluator.scoreTargetCard(board, riseDescCtx, snowQueenOpt, null),
                "Rise target via description fallback MUST prefer Lv2 Kokkuri-san over Lv3 Ace Snow Queen");

        // Rise SIGNI must NEVER be scored positively on an empty lane
        AiCardOption tamamozenRise = new AiCardOption(
                0, null, null, "Tamamozen, Phantom Spirit Queen", "WX-TAM", "SIGNI", 3, 12000, "WHITE",
                true, CardLocation.HAND, false, false, false, false, true, false, false, false, false, true, "[Rise]");
        assertTrue(AiBoardEvaluator.scoreSigniPlay(board, tamamozenRise, SIGNIZonePosition.LEFT, AiDifficulty.HARD) < 0.0,
                "Rise SIGNI cannot be played onto empty LEFT lane");

        // 3-lane planner must NEVER plan a Rise SIGNI onto an empty lane
        AiBoardSnapshot centerOnly = new AiBoardSnapshot(
                5, GamePhase.MAIN, true, false, 3, 6.0, 2, "WHITE", false,
                5, 5, 4, 4, 24, 24, 2, 1, new EnumMap<>(CardColor.class),
                Collections.singletonList(
                        new LaneSnapshot(SIGNIZonePosition.CENTER, true, "Kokkuri-san, Phantom Spirit", 2, 5000, false)),
                Collections.emptyList());
        AiCardOption snowQueenHand = new AiCardOption(
                0, null, null, "Snow Queen, Phantom War Apparition Princess", "WX-SNQ", "SIGNI", 3, 12000, "WHITE",
                true, CardLocation.HAND, false, false, false, true, false, false, false, false, false, false, "");
        AiCardOption tamamoHand = new AiCardOption(
                1, null, null, "Tamamozen, Phantom Spirit Queen", "WX-TAM", "SIGNI", 3, 12000, "WHITE",
                true, CardLocation.HAND, false, false, false, false, true, false, false, false, false, true, "[Rise]");
        AiCardOption foxHand = new AiCardOption(
                2, null, null, "Nine-Tailed Fox, Phantom Apparition Princess", "WX-FOX", "SIGNI", 3, 12000, "WHITE",
                true, CardLocation.HAND, false, false, false, true, false, false, false, false, false, false, "");
        AiMainPhasePlanner.LanePlan plan = AiMainPhasePlanner.computeOptimalLanePlan(
                centerOnly, Arrays.asList(snowQueenHand, tamamoHand, foxHand), AiDifficulty.HARD);
        SIGNIZonePosition tamamoPlanned = plan.plannedPlays.get(tamamoHand.index);
        assertTrue(tamamoPlanned == null || tamamoPlanned == SIGNIZonePosition.CENTER,
                "3-lane planner must only place Rise Tamamozen on occupied CENTER (or hold), got: " + tamamoPlanned);

        // Trash-Rise (e.g. WXDi-P06-034 Cu Chulainn) puts cards from trash underneath rather than Rising onto a field SIGNI,
        // so looksLikeRiseCard must return false (allowing empty-lane placement!) while Tamamozen returns true.
        open.batoru.data.Card cuChulainnCard = open.batoru.data.CardLoader.getCardByImageSet("WXDi-P06-034");
        open.batoru.data.Card tamamozenCard = open.batoru.data.CardLoader.getCardByImageSet("WXDi-P05-033");
        assertTrue(cuChulainnCard != null && !AiStateSerializer.looksLikeRiseCard(cuChulainnCard),
                "WXDi-P06-034 Cu Chulainn (Trash-Rise) must NOT be treated as field-base Rise");
        assertTrue(tamamozenCard != null && AiStateSerializer.looksLikeRiseCard(tamamozenCard),
                "WXDi-P05-033 Tamamozen MUST be treated as field-base Rise");

        // isRiseBasePicker must detect Rise over own field SIGNI even when liveHint was TRASH/FIELD
        assertTrue(offline.ai.AiOverlayUiHelper.isRiseBasePicker("Rise", "Select target", Arrays.asList(kokkuriOpt, snowQueenOpt)),
                "isRiseBasePicker MUST detect Rise over own field SIGNI");
        assertTrue(!offline.ai.AiOverlayUiHelper.isRiseBasePicker("Rise", "Select target", Collections.singletonList(tamamoHand)),
                "isRiseBasePicker MUST NOT trigger for HAND candidates");

        // Launcher LLM availability preflight checks
        offline.launcher.OfflineLauncherApp.LlmCheckResult closedEndpoint =
                offline.launcher.OfflineLauncherApp.checkLlmAvailability("http://127.0.0.1:1/v1/chat/completions", "qwen3:4b", "dummy-key", false);
        assertEquals(offline.launcher.OfflineLauncherApp.LlmStatus.UNREACHABLE, closedEndpoint.status,
                "Closed LLM port MUST report UNREACHABLE");
        offline.launcher.OfflineLauncherApp.LlmCheckResult missingKey =
                offline.launcher.OfflineLauncherApp.checkLlmAvailability("https://api.openai.com/v1/chat/completions", "gpt-4o-mini", "", true);
        assertEquals(offline.launcher.OfflineLauncherApp.LlmStatus.MISSING_API_KEY, missingKey.status,
                "Cloud LLM without API key MUST report MISSING_API_KEY");

        System.out.println("[PASS] testRiseBaseSelectionAndLanePlanning");
    }

    private static void testOptionalMoveLoopGuard() {
        AiStateSerializer.resetDefenseTracking();
        HeuristicDecisionProvider hd = new HeuristicDecisionProvider(AiDifficulty.HARD);
        AiBoardSnapshot board = makeBoard(2, 4, 4, 3, Collections.emptyList(),
                Arrays.asList(
                        new LaneSnapshot(SIGNIZonePosition.LEFT, true, "OppL", 2, 5000, false),
                        new LaneSnapshot(SIGNIZonePosition.CENTER, true, "OppC", 2, 8000, false),
                        new LaneSnapshot(SIGNIZonePosition.RIGHT, true, "OppR", 2, 5000, false)
                ));
        AiPromptContext moveCtx = new AiPromptContext(PromptKind.TARGET_CARD, "Exchange", "Move opp SIGNI",
                open.batoru.core.gameplay.pickers.TargetFilter.TargetHint.MOVE, false);
        List<AiCardOption> moveCands = Arrays.asList(
                new AiCardOption(0, null, null, "OppC", "set", "SIGNI", 2, 8000, "RED", false,
                        open.batoru.core.gameplay.GameConst.CardLocation.SIGNI_CENTER, false, false, false, false, false, false, false, false, false, false, ""),
                new AiCardOption(1, null, null, "OppL", "set", "SIGNI", 2, 5000, "RED", false,
                        open.batoru.core.gameplay.GameConst.CardLocation.SIGNI_LEFT, false, false, false, false, false, false, false, false, false, false, "")
        );

        List<Integer> p1 = hd.chooseCardIndices(board, moveCtx, moveCands, 0, 1);
        List<Integer> z1 = hd.chooseZoneIndices(board,
                new AiPromptContext(PromptKind.TARGET_ZONE, "Zone", "Pick zone", null, false),
                Arrays.asList(
                        new AiZoneOption(0, null, SIGNIZonePosition.LEFT, false, true, 5000, false, 2),
                        new AiZoneOption(1, null, SIGNIZonePosition.RIGHT, false, true, 5000, false, 2)
                ), 0, 1);
        List<Integer> p2 = hd.chooseCardIndices(board, moveCtx, moveCands, 0, 1);
        List<Integer> p3 = hd.chooseCardIndices(board, moveCtx, moveCands, 0, 1);

        assertEquals(1, p1.size(), "1st optional MOVE pick selects 1 card");
        assertEquals(1, z1.size(), "Opponent zone picker during MOVE selects 1 zone even when occupied");
        assertEquals(1, p2.size(), "2nd optional MOVE pick selects 1 card");
        assertEquals(0, p3.size(), "3rd optional MOVE pick in same turn returns [] to stop infinite ActionExchange loop");

        // Verify LlmDecisionProvider also fast-paths optional MOVE (min=0) through the loop guard
        AiStateSerializer.resetDefenseTracking();
        LlmDecisionProvider llm = new LlmDecisionProvider(AiDifficulty.HARD);
        assertEquals(1, llm.chooseCardIndices(board, moveCtx, moveCands, 0, 1).size(),
                "LLM 1st optional MOVE pick delegates cleanly");
        assertEquals(1, llm.chooseCardIndices(board, moveCtx, moveCands, 0, 1).size(),
                "LLM 2nd optional MOVE pick delegates cleanly");
        assertEquals(0, llm.chooseCardIndices(board, moveCtx, moveCands, 0, 1).size(),
                "LLM 3rd optional MOVE pick returns [] to stop infinite ActionExchange loop");
        AiStateSerializer.resetDefenseTracking();
        System.out.println("[PASS] testOptionalMoveLoopGuard");
    }
}
