import offline.ai.AiBoardEvaluator;
import offline.ai.AiDecisionProvider;
import offline.ai.AiDecisionProvider.AiCardOption;
import offline.ai.AiDecisionProvider.AiFreeAction;
import offline.ai.AiDecisionProvider.AiPromptContext;
import offline.ai.AiDecisionProvider.FreeActionKind;
import offline.ai.AiDecisionProvider.PromptKind;
import offline.ai.AiDifficulty;
import offline.ai.AiStateSerializer.AiBoardSnapshot;
import offline.ai.AiStateSerializer.LaneSnapshot;
import offline.ai.HeuristicDecisionProvider;
import open.batoru.core.gameplay.GameConst.CardLocation;
import open.batoru.core.gameplay.GameConst.GamePhase;
import open.batoru.core.gameplay.GameConst.SIGNIZonePosition;
import open.batoru.core.gameplay.pickers.TargetFilter.TargetHint;
import open.batoru.data.CardConst.CardColor;

import java.util.Arrays;
import java.util.Collections;
import java.util.EnumMap;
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

    public static void main(String[] args) {
        testMulliganAndEnerScoring();
        testSigniLanePlacement();
        testTargetHintScoring();
        testGuardAndDefenseAwareness();
        testHeuristicDecisionProvider();
        testAbilityUsefulnessAndRecollect();
        testCompactJsonSerialization();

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
}
