import jdk.internal.org.objectweb.asm.ClassReader;
import offline.agent.ClassPatcher;
import offline.common.OfflineConfig;
import offline.common.PacketUtil;
import offline.server.AuthoritativeGameState;
import offline.server.DeckFileLoader;
import offline.server.GameSession;
import open.batoru.networking.PacketParser;
import open.batoru.networking.UtilHash;

import java.io.InputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

public final class OfflineProtocolTest {

    private static int passed = 0;

    private static void assertTrue(boolean cond, String msg) {
        if (!cond) throw new AssertionError("ASSERT FAILED: " + msg);
        passed++;
    }

    private static void assertEquals(Object expected, Object actual, String msg) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError("ASSERT FAILED: " + msg + " | expected=" + expected + ", actual=" + actual);
        }
        passed++;
    }

    public static void main(String[] args) throws Exception {
        System.setProperty(OfflineConfig.PROP_ENABLED, "true");
        System.setProperty(OfflineConfig.PROP_HOST, "127.0.0.1");
        System.setProperty(OfflineConfig.PROP_LOG_FILE, "offline/logs/test.log");
        System.setProperty(OfflineConfig.PROP_WIN_W, "900");

        testPacketAndChecksum();
        testDeckLoading();
        testAuthoritativeGameState();
        testBytecodePatcher();
        testLiveUdpGameSession();

        System.out.println("============================================");
        System.out.println("ALL AUTOMATED TESTS PASSED (" + passed + " assertions)!");
        System.out.println("============================================");
    }

    private static void testPacketAndChecksum() {
        String data = "1|10|-11~x26-P1/27|0|0|1";
        assertEquals(UtilHash.generateChecksum(data), PacketUtil.md5Upper(data), "MD5 matches UtilHash");

        String wire = PacketUtil.buildPacket("RQX", data);
        PacketParser pp = new PacketParser(wire);
        assertTrue(pp.isChecksumCorrect(), "OpenBatoru PacketParser accepts checksum");
        assertEquals("RQX", pp.getPacketDataToken(), "Packet token matches");
        assertEquals(6, pp.getDataArgsNum(), "Packet arg count matches");
        assertEquals("-11~x26-P1/27", pp.getDataArgument(2), "Packet arg[2] matches");
        System.out.println("[PASS] testPacketAndChecksum");
    }

    private static Path resolveDeckPath(String preferredName, String fallbackName) {
        for (String name : new String[]{preferredName, fallbackName}) {
            Path direct = Path.of("decks", name);
            if (Files.exists(direct)) return direct;
            try (java.util.stream.Stream<Path> s = Files.walk(Path.of("decks"))) {
                Path found = s.filter(Files::isRegularFile)
                        .filter(p -> p.getFileName().toString().equalsIgnoreCase(name))
                        .findFirst().orElse(null);
                if (found != null) return found;
            } catch (Exception ignored) {}
        }
        return Path.of("decks", preferredName);
    }

    private static void testDeckLoading() throws Exception {
        DeckFileLoader.ensureCardsLoaded();
        DeckFileLoader.ParsedDeck d1 = DeckFileLoader.loadDeck(resolveDeckPath("WDK01_RedDoping.deck", "WX26_P1_Ril.deck"));
        assertEquals(40, d1.mainDeck.size(), "Primary test deck main deck size = 40");
        assertEquals(10, d1.lrigDeck.size(), "Primary test deck lrig deck size = 10");
        assertTrue(!d1.hasAssistLRIG, "Primary test deck has no assist LRIGs");

        // Also test a Diva deck with Assist LRIGs
        Path assistPath = Path.of("decks", "WXDi001_AncientSurprise.deck");
        if (Files.exists(assistPath)) {
            DeckFileLoader.ParsedDeck dAssist = DeckFileLoader.loadDeck(assistPath);
            assertEquals(40, dAssist.mainDeck.size(), "WXDi001 main deck size = 40");
            assertEquals(11, dAssist.lrigDeck.size(), "WXDi001 lrig deck size = 11");
            assertTrue(dAssist.hasAssistLRIG, "WXDi001 detected 2 Assist LRIGs");
            System.out.println("  Loaded WXDi001_AncientSurprise: main=" + dAssist.mainDeck.size()
                    + ", lrig=" + dAssist.lrigDeck.size() + ", assist=" + dAssist.hasAssistLRIG);
        }

        // Also test WX26_P1_Ril
        Path divaPath = Path.of("decks", "WX26_P1_Ril.deck");
        if (Files.exists(divaPath)) {
            DeckFileLoader.ParsedDeck d2 = DeckFileLoader.loadDeck(divaPath);
            assertTrue(d2.mainDeck.size() == 40, "WX26_P1_Ril main deck size = 40");
            assertTrue(d2.lrigDeck.size() >= 10, "WX26_P1_Ril lrig deck size >= 10");
            System.out.println("  Loaded WX26_P1_Ril: main=" + d2.mainDeck.size()
                    + ", lrig=" + d2.lrigDeck.size() + ", assist=" + d2.hasAssistLRIG);
        }

        // Regression: WX26_P1_Ril+Mel.deck (Unlimited Grow! deck: Mel has Assist Lv1/Lv2 + Center Lv3,
        // while Ril has Center Lv1/Lv2/Lv3 -> Ril Lv0 MUST be chosen as Center LRIG, NOT Mel Lv0!)
        Path rilMelPath = Path.of("decks", "WX26_P1_Ril+Mel.deck");
        if (Files.exists(rilMelPath)) {
            DeckFileLoader.ParsedDeck dRilMel = DeckFileLoader.loadDeck(rilMelPath);
            assertEquals(40, dRilMel.mainDeck.size(), "WX26_P1_Ril+Mel main deck size = 40");
            assertEquals(12, dRilMel.lrigDeck.size(), "WX26_P1_Ril+Mel lrig deck size = 12");
            assertTrue(dRilMel.hasAssistLRIG, "WX26_P1_Ril+Mel detected 2 Assist LRIGs");
            assertEquals("WX26-P1-015", dRilMel.lrigDeck.get(0), "WX26_P1_Ril+Mel Center Lv0 = Ril (WX26-P1-015)");
            assertTrue(
                    ("WX26-P1-027".equals(dRilMel.lrigDeck.get(1)) && "WXDi-P05-020".equals(dRilMel.lrigDeck.get(2)))
                            || ("WXDi-P05-020".equals(dRilMel.lrigDeck.get(1)) && "WX26-P1-027".equals(dRilMel.lrigDeck.get(2))),
                    "WX26_P1_Ril+Mel Assist Lv0s = Mel + Yukayuka, got: " + dRilMel.lrigDeck.get(1) + ", " + dRilMel.lrigDeck.get(2));
            AuthoritativeGameState rmState = new AuthoritativeGameState(dRilMel, dRilMel, 0, 77L);
            AuthoritativeGameState.CardRecord lv1 = rmState.findLevel1CenterLrig(0);
            assertTrue(lv1 != null && "WX26-P1-016".equals(lv1.imageSet),
                    "WX26_P1_Ril+Mel auto Lv1 grow = Ril Lv1 (WX26-P1-016), got: " + (lv1 != null ? lv1.imageSet : "null"));
            System.out.println("  Loaded WX26_P1_Ril+Mel: center=" + dRilMel.lrigDeck.get(0)
                    + ", assists=[" + dRilMel.lrigDeck.get(1) + ", " + dRilMel.lrigDeck.get(2) + "], lv1=" + lv1.imageSet);
        }
        System.out.println("[PASS] testDeckLoading");
    }

    private static void testAuthoritativeGameState() throws Exception {
        DeckFileLoader.ParsedDeck d1 = DeckFileLoader.loadDeck(resolveDeckPath("WDK01_RedDoping.deck", "WX26_P1_Ril.deck"));
        DeckFileLoader.ParsedDeck d2 = DeckFileLoader.loadDeck(resolveDeckPath("WDK02_BlueCatharsis.deck", "WX26_P1_Mel.deck"));
        AuthoritativeGameState st = new AuthoritativeGameState(d1, d2, AuthoritativeGameState.ROLE_HOST, 12345L);

        List<String> hostLrig = st.buildOpenLRIGArgs(AuthoritativeGameState.ROLE_HOST);
        List<String> guestLrig = st.buildOpenLRIGArgs(AuthoritativeGameState.ROLE_GUEST);
        assertEquals("1", hostLrig.get(0), "OpenLRIG orderId = 1");
        assertEquals("10", hostLrig.get(1), "Host sees 10 opponent LRIGs");
        assertTrue(hostLrig.get(2).startsWith("1~"), "Host Center LRIG has positive ID");
        assertTrue(guestLrig.get(2).startsWith("-1~"), "Guest Center LRIG has negative ID");
        assertEquals("0", hostLrig.get(hostLrig.size() - 1), "Starting player is HOST (0)");

        List<String> hostHand = st.buildOpenHandArgs(AuthoritativeGameState.ROLE_HOST);
        List<String> guestHand = st.buildOpenHandArgs(AuthoritativeGameState.ROLE_GUEST);
        assertEquals(6, hostHand.size(), "OpenHand has orderId + 5 cards");
        assertEquals(6, guestHand.size(), "Guest OpenHand has orderId + 5 cards");
        assertEquals(35, st.getPlayer(0).mainDeck.size(), "35 cards remain in Host deck after opening hand");

        // Mulligan 0 cards for Host, 2 cards for Guest
        int gCard1 = st.getPlayer(1).hand.get(0).id;
        int gCard2 = st.getPlayer(1).hand.get(1).id;
        List<String>[] mullRes = st.resolveMulligan(Collections.emptyList(), Arrays.asList(gCard1, gCard2));
        assertTrue(mullRes[0].size() >= 4, "Host SELCX has >= 4 args even with 0 mulliganed");
        assertEquals("2", mullRes[0].get(1), "Host sees Guest mulliganed 2 cards");
        assertEquals("0", mullRes[1].get(1), "Guest sees Host mulliganed 0 cards");
        assertEquals(5, mullRes[1].size(), "Guest SELCX has 3 header args + 2 replacement cards");
        assertEquals(7, st.getPlayer(0).lifeCloth.size(), "Host dealt 7 Life Cloth");
        assertEquals(7, st.getPlayer(1).lifeCloth.size(), "Guest dealt 7 Life Cloth");
        assertEquals(28, st.getPlayer(0).mainDeck.size(), "28 cards remain in Host deck after Life Cloth");

        // Test expandTokenForOpponent on a card in Host's hand
        int hCard = st.getPlayer(0).hand.get(0).id;
        String expanded = st.expandTokenForOpponent(String.valueOf(hCard));
        assertTrue(expanded.endsWith("~H"), "Hand card expands with ~H for opponent: " + expanded);

        System.out.println("[PASS] testAuthoritativeGameState");
    }

    private static void testBytecodePatcher() throws Exception {
        ClassPatcher patcher = new ClassPatcher();
        String[] targets = {
                "open/batoru/networking/connection/ConnectionAttempt",
                "open/batoru/networking/NetworkReceiver",
                "open/batoru/Log",
                "open/batoru/ui/WindowController",
                "open/batoru/Main",
                "open/batoru/core/gameplay/GameAction",
                "open/batoru/core/gameplay/ActionQueue",
                "open/batoru/core/gameplay/actions/ActionShuffleDeck",
                "open/batoru/core/gameplay/actions/ActionRequestInfoDeck",
                "open/batoru/core/gameplay/actions/ActionManualGrow",
                "open/batoru/core/gameplay/actions/ActionAttach",
                "open/batoru/core/gameplay/CardIndex",
                "open/batoru/data/ability/CardAbilities"
        };

        try (ZipFile zf = new ZipFile("OpenBatoru.jar")) {
            for (String internal : targets) {
                ZipEntry ze = zf.getEntry(internal + ".class");
                assertTrue(ze != null, "Class exists in JAR: " + internal);
                byte[] orig;
                try (InputStream is = zf.getInputStream(ze)) {
                    orig = is.readAllBytes();
                }
                byte[] patched = patcher.transform(OfflineProtocolTest.class.getClassLoader(), internal, null, null, orig);
                assertTrue(patched != null && patched.length > 0, "Transformed class produced bytes: " + internal);

                // Parse back with ASM ClassReader to ensure valid classfile structure
                ClassReader cr = new ClassReader(patched);
                assertEquals(internal, cr.getClassName(), "Patched class name preserved: " + internal);

                if (internal.endsWith("ConnectionAttempt") || internal.endsWith("NetworkReceiver")) {
                    final boolean[] foundOrig = {false};
                    final boolean[] foundLocal = {false};
                    cr.accept(new jdk.internal.org.objectweb.asm.ClassVisitor(jdk.internal.org.objectweb.asm.Opcodes.ASM9) {
                        @Override
                        public jdk.internal.org.objectweb.asm.MethodVisitor visitMethod(int a, String n, String d, String s, String[] e) {
                            return new jdk.internal.org.objectweb.asm.MethodVisitor(jdk.internal.org.objectweb.asm.Opcodes.ASM9) {
                                @Override
                                public void visitLdcInsn(Object value) {
                                    if (OfflineConfig.ORIG_HOST_IP.equals(value)) foundOrig[0] = true;
                                    if ("127.0.0.1".equals(value)) foundLocal[0] = true;
                                }
                            };
                        }
                    }, 0);
                    assertTrue(!foundOrig[0], "No LDC instruction loads original IP in " + internal);
                    assertTrue(foundLocal[0], "LDC 127.0.0.1 injected into " + internal);
                }
            }
        }
        System.out.println("[PASS] testBytecodePatcher (all 11 classes verified)");
    }

    private static void testLiveUdpGameSession() throws Exception {
        int testGamePort = 42150;
        int testMetaPort = 42151;
        DeckFileLoader.ParsedDeck d1 = DeckFileLoader.loadDeck(resolveDeckPath("WDK01_RedDoping.deck", "WX26_P1_Ril.deck"));
        DeckFileLoader.ParsedDeck d2 = DeckFileLoader.loadDeck(resolveDeckPath("WDK02_BlueCatharsis.deck", "WX26_P1_Mel.deck"));
        AuthoritativeGameState st = new AuthoritativeGameState(d1, d2, AuthoritativeGameState.ROLE_HOST, 999L);

        Path tempReplayDir = java.nio.file.Files.createTempDirectory("openbatoru_replay_test_");
        GameSession session = new GameSession(testGamePort, testMetaPort, st);
        session.configureReplay("TestHost", "TestGuest", 99999, 2, tempReplayDir);
        session.setAutoSaveReplay(true);
        session.start();

        InetAddress localhost = InetAddress.getByName("127.0.0.1");
        try (DatagramSocket hostSock = new DatagramSocket();
             DatagramSocket guestSock = new DatagramSocket()) {
            hostSock.setSoTimeout(2000);
            guestSock.setSoTimeout(2000);

            // 1. Both connect
            send(hostSock, localhost, testGamePort, PacketUtil.buildPacket("C", GameSession.HOST_KEY));
            assertEquals("CX", recv(hostSock).getPacketDataToken(), "Host received CX");
            send(guestSock, localhost, testGamePort, PacketUtil.buildPacket("C", GameSession.GUEST_KEY));
            assertEquals("CX", recv(guestSock).getPacketDataToken(), "Guest received CX");

            // 2. Heartbeat
            send(hostSock, localhost, testGamePort, PacketUtil.buildPacketArgs("0", GameSession.HOST_KEY, "123456"));
            PacketParser hb = recv(hostSock);
            assertEquals("0X", hb.getPacketDataToken(), "Heartbeat 0X");
            assertEquals("123456", hb.getDataArgument(0), "Heartbeat timestamp echoed");

            // 3. Order 1 (ActionOpenLRIG)
            send(hostSock, localhost, testGamePort, PacketUtil.buildPacketArgs("RQ", GameSession.HOST_KEY, "1", "ActionOpenLRIG"));
            PacketParser rqx1H = recv(hostSock);
            assertTrue(rqx1H.isChecksumCorrect(), "RQX$1 Host checksum valid");
            assertEquals("RQX", rqx1H.getPacketDataToken(), "RQX$1 Host token");

            send(guestSock, localhost, testGamePort, PacketUtil.buildPacketArgs("RQ", GameSession.GUEST_KEY, "1", "ActionOpenLRIG"));
            PacketParser rqx1G = recv(guestSock);
            assertEquals("RQX", rqx1G.getPacketDataToken(), "RQX$1 Guest token");

            // 4. Order 2 (ActionOpenHand)
            send(hostSock, localhost, testGamePort, PacketUtil.buildPacketArgs("RQ", GameSession.HOST_KEY, "2", "ActionOpenHand"));
            PacketParser rqx2H = recv(hostSock);
            assertEquals(6, rqx2H.getDataArgsNum(), "Host opening hand = 5 cards");

            send(guestSock, localhost, testGamePort, PacketUtil.buildPacketArgs("RQ", GameSession.GUEST_KEY, "2", "ActionOpenHand"));
            PacketParser rqx2G = recv(guestSock);
            assertEquals(6, rqx2G.getDataArgsNum(), "Guest opening hand = 5 cards");

            // 5. Order 3 (Mulligan with META|MOVE racing ahead of SELC — regression test!)
            int hMull1 = st.getPlayer(0).hand.get(0).id;
            int gMull1 = st.getPlayer(1).hand.get(0).id;
            int gMull2 = st.getPlayer(1).hand.get(1).id;
            send(hostSock, localhost, testMetaPort, PacketUtil.buildPacketArgs("META", GameSession.HOST_KEY, "MOVE", String.valueOf(hMull1), "H", "D"));
            send(guestSock, localhost, testMetaPort, PacketUtil.buildPacketArgs("META", GameSession.GUEST_KEY, "MOVE", String.valueOf(gMull1), "H", "D"));
            send(guestSock, localhost, testMetaPort, PacketUtil.buildPacketArgs("META", GameSession.GUEST_KEY, "MOVE", String.valueOf(gMull2), "H", "D"));
            Thread.sleep(40);
            send(hostSock, localhost, testGamePort, PacketUtil.buildPacketArgs("SELC", GameSession.HOST_KEY, "3", String.valueOf(hMull1)));
            send(guestSock, localhost, testGamePort, PacketUtil.buildPacketArgs("SELC", GameSession.GUEST_KEY, "3", String.valueOf(gMull1), String.valueOf(gMull2)));
            PacketParser selcxH = recv(hostSock);
            PacketParser selcxG = recv(guestSock);
            assertEquals("SELCX", selcxH.getPacketDataToken(), "Host SELCX$3");
            assertEquals("SELCX", selcxG.getPacketDataToken(), "Guest SELCX$3");
            assertEquals("2", selcxH.getDataArgument(1), "Host sees Guest mulliganed 2");
            assertEquals("1", selcxG.getDataArgument(1), "Guest sees Host mulliganed 1");
            assertEquals(4, selcxH.getDataArgsNum(), "Host gets 1 replacement card even after META|MOVE");
            assertTrue(selcxH.getDataArgument(3).contains("~"), "Host replacement card is real id~img: " + selcxH.getDataArgument(3));
            assertEquals(5, selcxG.getDataArgsNum(), "Guest gets 2 replacement cards even after META|MOVE");
            assertTrue(selcxG.getDataArgument(3).contains("~") && selcxG.getDataArgument(4).contains("~"), "Guest replacement cards are real id~img");

            // 6. Order 5 (ActionDraw - Turn 1 = 1 card for HOST)
            send(hostSock, localhost, testMetaPort, PacketUtil.buildPacketArgs("META", GameSession.HOST_KEY, "ACT", "5", "ActionDraw", "tp=0", "tc=1"));
            Thread.sleep(30);
            send(hostSock, localhost, testGamePort, PacketUtil.buildPacketArgs("RQ", GameSession.HOST_KEY, "5", "ActionDraw"));
            send(guestSock, localhost, testGamePort, PacketUtil.buildPacketArgs("RQ", GameSession.GUEST_KEY, "5", "ActionDraw"));
            PacketParser drawH = recv(hostSock);
            PacketParser drawG = recv(guestSock);
            assertEquals(2, drawH.getDataArgsNum(), "Host drew 1 revealed card on turn 1");
            assertEquals("~1", drawG.getDataArgument(1), "Guest sees ~1 hidden draw for Host");

            // 7. Order 8 (Paired Manual Ener Charge: Guest asks RQ$8 first, then Host sends SELC$8)
            int hostHandCardId = st.getPlayer(0).hand.get(0).id;
            send(guestSock, localhost, testGamePort, PacketUtil.buildPacketArgs("RQ", GameSession.GUEST_KEY, "8", "ActionEnerCharge"));
            Thread.sleep(30);
            send(hostSock, localhost, testGamePort, PacketUtil.buildPacketArgs("SELC", GameSession.HOST_KEY, "8", String.valueOf(hostHandCardId)));
            PacketParser enerAckH = recv(hostSock);
            PacketParser enerRqxG = recv(guestSock);
            assertEquals("SELCX", enerAckH.getPacketDataToken(), "Host gets SELCX$8");
            assertEquals("!1", enerAckH.getDataArgument(1), "Host SELCX$8 = !1");
            assertEquals("RQX", enerRqxG.getPacketDataToken(), "Guest waiting RQ$8 resolved");
            assertTrue(enerRqxG.getDataArgument(1).endsWith("~H"), "Guest receives expanded hand card: " + enerRqxG.getDataArgument(1));

            // 7b. Order 12 (Turn 1 automatic 0-cost Grow: BOTH Host and Guest send RQ$12|ActionGrow)
            send(hostSock, localhost, testMetaPort, PacketUtil.buildPacketArgs("META", GameSession.HOST_KEY, "ACT", "12", "ActionGrow", "tp=0", "tc=1"));
            Thread.sleep(30);
            send(hostSock, localhost, testGamePort, PacketUtil.buildPacketArgs("RQ", GameSession.HOST_KEY, "12", "ActionGrow"));
            send(guestSock, localhost, testGamePort, PacketUtil.buildPacketArgs("RQ", GameSession.GUEST_KEY, "12", "ActionGrow"));
            PacketParser growH = recv(hostSock);
            PacketParser growG = recv(guestSock);
            assertEquals("RQX", growH.getPacketDataToken(), "Host auto-grow RQX$12");
            assertEquals("RQX", growG.getPacketDataToken(), "Guest auto-grow RQX$12");
            assertTrue(growG.getDataArgument(1).endsWith("~DL"), "Opponent receives revealed Lv1 LRIG from ~DL: " + growG.getDataArgument(1));

            // 8. Order 15 (Free Action SIGNI -> Host expects SELZX, Guest receives SIGNI with ~H and slot untouched)
            int hostSigniId = st.getPlayer(0).hand.get(1).id;
            send(hostSock, localhost, testGamePort, PacketUtil.buildPacketArgs("SIGNI", GameSession.HOST_KEY, "15", String.valueOf(hostSigniId), "2"));
            PacketParser signiAckH = recv(hostSock);
            PacketParser signiPushG = recv(guestSock);
            assertEquals("SELZX", signiAckH.getPacketDataToken(), "Host gets SELZX for SIGNI");
            assertEquals("SIGNI", signiPushG.getPacketDataToken(), "Guest gets SIGNI push");
            assertTrue(signiPushG.getDataArgument(1).endsWith("~H"), "SIGNI card expanded with ~H");
            assertEquals("2", signiPushG.getDataArgument(2), "SIGNI slot index 2 NOT expanded as cardId!");
            send(guestSock, localhost, testGamePort, PacketUtil.buildPacketArgs("RRX", GameSession.GUEST_KEY, "15"));

            // 9. Order 16 (PASS -> Host gets PASSX, Guest gets PASS)
            send(hostSock, localhost, testGamePort, PacketUtil.buildPacketArgs("PASS", GameSession.HOST_KEY, "16"));
            PacketParser passAckH = recv(hostSock);
            PacketParser passPushG = recv(guestSock);
            assertEquals("PASSX", passAckH.getPacketDataToken(), "Host gets PASSX");
            assertEquals("PASS", passPushG.getPacketDataToken(), "Guest gets PASS");
            assertEquals("!1", passPushG.getDataArgument(1), "Guest PASS arg[1] = !1");
            send(guestSock, localhost, testGamePort, PacketUtil.buildPacketArgs("RRX", GameSession.GUEST_KEY, "16"));

            // 10. Regression test for WX26-P1-103: Reveal top of deck (Order 107) -> EnerCharge(1) (Order 108)
            // Must move the SAME revealed card (plain id) into Ener, NOT pop a new card from deck!
            int topDeckIdBefore = st.getPlayer(1).mainDeck.peekFirst().id;
            send(guestSock, localhost, testMetaPort, PacketUtil.buildPacketArgs("META", GameSession.GUEST_KEY, "ACT", "107", "ActionReveal", "tp=1", "tc=2", "hint=REVEAL;1;D;TOP"));
            Thread.sleep(30);
            send(guestSock, localhost, testGamePort, PacketUtil.buildPacketArgs("RQ", GameSession.GUEST_KEY, "107", "ActionReveal"));
            send(hostSock, localhost, testGamePort, PacketUtil.buildPacketArgs("RQ", GameSession.HOST_KEY, "107", "ActionReveal"));
            PacketParser revG = recv(guestSock);
            PacketParser revH = recv(hostSock);
            assertTrue(revG.getDataArgument(1).startsWith(topDeckIdBefore + "~") && revG.getDataArgument(1).endsWith("~D"), "Reveal popped top deck card: " + revG.getDataArgument(1));
            assertEquals(revG.getDataArgument(1), revH.getDataArgument(1), "Both see same revealed card");

            send(guestSock, localhost, testMetaPort, PacketUtil.buildPacketArgs("META", GameSession.GUEST_KEY, "ACT", "108", "ActionEnerCharge", "tp=1", "tc=2", "hint=ENER_CHARGE;1;D;TOP;1"));
            Thread.sleep(30);
            send(guestSock, localhost, testGamePort, PacketUtil.buildPacketArgs("RQ", GameSession.GUEST_KEY, "108", "ActionEnerCharge"));
            send(hostSock, localhost, testGamePort, PacketUtil.buildPacketArgs("RQ", GameSession.HOST_KEY, "108", "ActionEnerCharge"));
            PacketParser ecG = recv(guestSock);
            PacketParser ecH = recv(hostSock);
            assertEquals(String.valueOf(topDeckIdBefore), ecG.getDataArgument(1), "EnerCharge takes the revealed card (plain id) instead of a new deck card!");
            assertEquals(String.valueOf(topDeckIdBefore), ecH.getDataArgument(1), "Opponent also moves the revealed card into Ener!");

            // 11. Regression test for Manual Grow with Ener cost (Order 98: Guest sends GROW_NEXT + PAY|-32|R, Host asks RQ|ActionGrow)
            AuthoritativeGameState.CardRecord guestLv2 = st.findNextCenterLrig(1);
            assertTrue(guestLv2 != null, "Guest has a next Center LRIG in DL");
            send(guestSock, localhost, testMetaPort, PacketUtil.buildPacketArgs("META", GameSession.GUEST_KEY, "GROW_NEXT", "98", String.valueOf(guestLv2.id)));
            Thread.sleep(30);
            send(hostSock, localhost, testGamePort, PacketUtil.buildPacketArgs("RQ", GameSession.HOST_KEY, "98", "ActionGrow"));
            Thread.sleep(30);
            send(guestSock, localhost, testGamePort, PacketUtil.buildPacketArgs("PAY", GameSession.GUEST_KEY, "98", "-32", "R"));
            PacketParser payAckG = recv(guestSock);
            PacketParser growRqxH = recv(hostSock);
            assertEquals("PAYX", payAckG.getPacketDataToken(), "Guest gets PAYX$98");
            assertEquals("RQX", growRqxH.getPacketDataToken(), "Host gets RQX$98 for ActionGrow");
            assertTrue(growRqxH.getDataArgument(1).equals(guestLv2.fullToken("DL")), "Host RQX$98 arg[1] is next LRIG ~DL: " + growRqxH.getDataArgument(1));
            assertEquals("-32", growRqxH.getDataArgument(2), "Host RQX$98 arg[2] is paid Ener card ID");
            assertEquals("R", growRqxH.getDataArgument(3), "Host RQX$98 arg[3] is paid Ener color");

            // 11b. Regression test for WX26-P1-098 (Code Eat Tacos): ActionAttach from DECK_MAIN
            int attachTopId = st.getPlayer(0).mainDeck.peekFirst().id;
            send(hostSock, localhost, testMetaPort, PacketUtil.buildPacketArgs("META", GameSession.HOST_KEY, "ACT", "130", "ActionAttach", "tp=0", "tc=2", "hint=ATTACH;0;D;TOP"));
            Thread.sleep(30);
            send(hostSock, localhost, testGamePort, PacketUtil.buildPacketArgs("RQ", GameSession.HOST_KEY, "130", "ActionAttach"));
            send(guestSock, localhost, testGamePort, PacketUtil.buildPacketArgs("RQ", GameSession.GUEST_KEY, "130", "ActionAttach"));
            PacketParser attH = recv(hostSock);
            PacketParser attG = recv(guestSock);
            assertEquals("RQX", attH.getPacketDataToken(), "Host ActionAttach RQX$130");
            assertTrue(attH.getDataArgument(1).startsWith(attachTopId + "~") && attH.getDataArgument(1).endsWith("~D"), "ActionAttach popped top deck card: " + attH.getDataArgument(1));
            assertEquals(attH.getDataArgument(1), attG.getDataArgument(1), "Both receive same attached card");

            // 11c. Regression test for 0-target ActionManualTargetCard -> opponent ActionPlayerChoiceCard must NOT hang!
            send(guestSock, localhost, testGamePort, PacketUtil.buildPacketArgs("RQ", GameSession.GUEST_KEY, "24", "ActionPlayerChoiceCard"));
            Thread.sleep(30);
            send(hostSock, localhost, testMetaPort, PacketUtil.buildPacketArgs("META", GameSession.HOST_KEY, "MANUAL_DONE", "24", "ActionManualTargetCard"));
            PacketParser emptyChoiceG = recv(guestSock);
            assertEquals("RQX", emptyChoiceG.getPacketDataToken(), "Opponent receives RQX$24 on 0-target ActionManualTargetCard");
            assertEquals(2, emptyChoiceG.getDataArgsNum(), "RQX$24 has 2 args (orderId + empty)");
            assertEquals("", emptyChoiceG.getDataArgument(1), "RQX$24 arg[1] is empty string");

            // 11d. Regression test for WX26-P1-069 look(5) with ZERO sleep between META and RQ (unified FIFO gamePort!)
            int hostDeckSizeBefore = st.getPlayer(0).mainDeck.size();
            for (int k = 0; k < 5; k++) {
                int ord = 200 + k;
                // Send META and RQ back-to-back on the SAME gamePort with ZERO sleep!
                send(guestSock, localhost, testGamePort, PacketUtil.buildPacketArgs("META", GameSession.GUEST_KEY, "ACT", String.valueOf(ord), "ActionLook", "tp=1", "tc=2", "hint=LOOK;1;D;TOP;1"));
                send(guestSock, localhost, testGamePort, PacketUtil.buildPacketArgs("RQ", GameSession.GUEST_KEY, String.valueOf(ord), "ActionLook"));
                send(hostSock, localhost, testGamePort, PacketUtil.buildPacketArgs("RQ", GameSession.HOST_KEY, String.valueOf(ord), "ActionLook"));
                PacketParser lookG = recv(guestSock);
                PacketParser lookH = recv(hostSock);
                assertTrue(lookG.getDataArgument(1).startsWith("-") && lookG.getDataArgument(1).endsWith("~D"),
                        "Guest look(" + k + ") sees own negative card ID: " + lookG.getDataArgument(1));
                assertEquals("1~D", lookH.getDataArgument(1), "Host sees hidden 1~D for Guest look(" + k + ")");
            }
            assertEquals(hostDeckSizeBefore, st.getPlayer(0).mainDeck.size(), "Host deck untouched by Guest look(5)!");

            // 11e. Regression test for WX26-P1-018 (Honest): SEARCH from DECK_LRIG -> SEARCHX + RQX(~DL) for ActionPlayerChoiceCard
            int hostLrigCard1 = st.getPlayer(0).lrigDeckOrdered.get(5).id;
            int hostLrigCard2 = st.getPlayer(0).lrigDeckOrdered.get(6).id;
            send(guestSock, localhost, testGamePort, PacketUtil.buildPacketArgs("RQ", GameSession.GUEST_KEY, "353", "ActionPlayerChoiceCard"));
            Thread.sleep(20);
            send(hostSock, localhost, testGamePort, PacketUtil.buildPacketArgs("SEARCH", GameSession.HOST_KEY, "353", String.valueOf(hostLrigCard1), String.valueOf(hostLrigCard2)));
            PacketParser searchAckH = recv(hostSock);
            PacketParser searchRqxG = recv(guestSock);
            assertEquals("SEARCHX", searchAckH.getPacketDataToken(), "Host gets SEARCHX$353");
            assertEquals("RQX", searchRqxG.getPacketDataToken(), "Guest gets RQX$353 for Honest");
            assertTrue(searchRqxG.getDataArgument(1).endsWith("~DL"), "Honest card 1 expanded with ~DL: " + searchRqxG.getDataArgument(1));
            assertTrue(searchRqxG.getDataArgument(2).endsWith("~DL"), "Honest card 2 expanded with ~DL: " + searchRqxG.getDataArgument(2));

            // 11f. Regression test for Assist LRIG Grow (ACTLRIG + PAY -> opponent receives GROW, NOT ACTLRIG!)
            List<AuthoritativeGameState.CardRecord> guestLrigs = new java.util.ArrayList<>();
            for (AuthoritativeGameState.CardRecord cr : st.getPlayer(1).lrigDeckOrdered) {
                open.batoru.data.Card cRef = open.batoru.data.CardLoader.getCardByImageSet(cr.imageSet);
                if (cRef != null && open.batoru.data.CardConst.CardType.isLRIG(cRef.getType())) {
                    guestLrigs.add(cr);
                }
            }
            AuthoritativeGameState.CardRecord guestAssistCand = guestLrigs.get(guestLrigs.size() - 1);
            guestAssistCand.zone = "DL";
            send(guestSock, localhost, testGamePort, PacketUtil.buildPacketArgs("ACTLRIG", GameSession.GUEST_KEY, "360", String.valueOf(guestAssistCand.id)));
            PacketParser actLrigAckG = recv(guestSock);
            assertEquals("ACTLRIGX", actLrigAckG.getPacketDataToken(), "Guest gets ACTLRIGX$360");
            send(guestSock, localhost, testGamePort, PacketUtil.buildPacketArgs("PAY", GameSession.GUEST_KEY, "360", "-35", "G"));
            PacketParser payAckG1 = recv(guestSock);
            PacketParser growPushH = recv(hostSock);
            assertEquals("PAYX", payAckG1.getPacketDataToken(), "Guest gets PAYX$360");
            assertEquals("GROW", growPushH.getPacketDataToken(), "Host gets GROW$360 push (NOT ACTLRIG!)");
            assertEquals("360", growPushH.getDataArgument(0), "Host GROW$360 orderId");
            assertTrue(growPushH.getDataArgument(1).equals(guestAssistCand.fullToken("DL")), "Host GROW$360 arg[1] is ~DL: " + growPushH.getDataArgument(1));
            assertEquals("-35", growPushH.getDataArgument(2), "Host GROW$360 arg[2] is paid Ener ID");
            assertEquals("G", growPushH.getDataArgument(3), "Host GROW$360 arg[3] is paid Ener color");

            // Cancelled Assist LRIG Grow (ACTLRIG + PAY|!1 -> opponent receives GROW|0)
            AuthoritativeGameState.CardRecord guestAssistCand2 = guestLrigs.get(Math.max(1, guestLrigs.size() - 2));
            guestAssistCand2.zone = "DL";
            send(guestSock, localhost, testGamePort, PacketUtil.buildPacketArgs("ACTLRIG", GameSession.GUEST_KEY, "361", String.valueOf(guestAssistCand2.id)));
            PacketParser actLrigAckG2 = recv(guestSock);
            assertEquals("ACTLRIGX", actLrigAckG2.getPacketDataToken(), "Guest gets ACTLRIGX$361");
            send(guestSock, localhost, testGamePort, PacketUtil.buildPacketArgs("PAY", GameSession.GUEST_KEY, "361", "!1"));
            PacketParser payAckG2 = recv(guestSock);
            PacketParser growCancelH = recv(hostSock);
            assertEquals("PAYX", payAckG2.getPacketDataToken(), "Guest gets PAYX$361");
            assertEquals("GROW", growCancelH.getPacketDataToken(), "Host gets GROW$361 on cancel");
            assertEquals("0", growCancelH.getDataArgument(1), "Host GROW$361 arg[1] = 0 on cancel");

            // 11g. Regression test for WX26-P1-051 (Aiyai Ribbit): Host's ability runs look(5, getOpponent())
            // -> targetRole=1 (Guest), viewerRole=1 (Guest) so Guest sees own cards (-id~img~D) and Host sees 1~D!
            send(hostSock, localhost, testGamePort, PacketUtil.buildPacketArgs("META", GameSession.HOST_KEY, "ACT", "539", "ActionLook", "tp=0", "tc=3", "hint=LOOK;1;D;TOP;1"));
            send(hostSock, localhost, testGamePort, PacketUtil.buildPacketArgs("RQ", GameSession.HOST_KEY, "539", "ActionLook"));
            send(guestSock, localhost, testGamePort, PacketUtil.buildPacketArgs("RQ", GameSession.GUEST_KEY, "539", "ActionLook"));
            PacketParser ribbitH = recv(hostSock);
            PacketParser ribbitG = recv(guestSock);
            assertEquals("1~D", ribbitH.getDataArgument(1), "Host sees hidden 1~D for WX26-P1-051 look(5, getOpponent())");
            assertTrue(ribbitG.getDataArgument(1).startsWith("-") && ribbitG.getDataArgument(1).endsWith("~D"),
                    "Guest sees own looked card for WX26-P1-051: " + ribbitG.getDataArgument(1));

            // 11h. Regression test for unrevealed LOOKED -> ENER (ActionPutInEner on Guest while Host doesn't call RQ):
            //      Case A: Host sends CARD_HINT BEFORE Guest sends RQ (order 1086)
            //      Case B: Guest sends RQ BEFORE Host sends CARD_HINT (order 1087, race condition proof!)
            AuthoritativeGameState.CardRecord lookedCardA = st.getPlayer(0).mainDeck.removeFirst();
            lookedCardA.zone = "O";
            lookedCardA.originZone = "D";
            st.getPlayer(0).looked.add(lookedCardA);
            send(hostSock, localhost, testGamePort, PacketUtil.buildPacketArgs("META", GameSession.HOST_KEY, "CARD_HINT", "1086", String.valueOf(lookedCardA.id), "O", "0"));
            send(guestSock, localhost, testGamePort, PacketUtil.buildPacketArgs("META", GameSession.GUEST_KEY, "ACT", "1086", "ActionPutInEner", "tp=0", "tc=5", "cid=0", "loc=O", "owner=0"));
            send(guestSock, localhost, testGamePort, PacketUtil.buildPacketArgs("RQ", GameSession.GUEST_KEY, "1086", "ActionPutInEner"));
            PacketParser lookEnerG1 = recv(guestSock);
            assertEquals("RQX", lookEnerG1.getPacketDataToken(), "Guest gets RQX$1086 for LOOKED->ENER via CARD_HINT");
            assertEquals(lookedCardA.shortToken(), lookEnerG1.getDataArgument(1), "Guest gets shortToken id~img for dummy CardIndex");

            AuthoritativeGameState.CardRecord lookedCardB = st.getPlayer(0).mainDeck.removeFirst();
            lookedCardB.zone = "O";
            lookedCardB.originZone = "D";
            st.getPlayer(0).looked.add(lookedCardB);
            send(guestSock, localhost, testGamePort, PacketUtil.buildPacketArgs("META", GameSession.GUEST_KEY, "ACT", "1087", "ActionPutInEner", "tp=0", "tc=5", "cid=0", "loc=O", "owner=0"));
            send(guestSock, localhost, testGamePort, PacketUtil.buildPacketArgs("RQ", GameSession.GUEST_KEY, "1087", "ActionPutInEner"));
            Thread.sleep(30);
            send(hostSock, localhost, testGamePort, PacketUtil.buildPacketArgs("META", GameSession.HOST_KEY, "CARD_HINT", "1087", String.valueOf(lookedCardB.id), "O", "0"));
            PacketParser lookEnerG2 = recv(guestSock);
            assertEquals("RQX", lookEnerG2.getPacketDataToken(), "Guest waiting RQ$1087 resolves when Host CARD_HINT arrives");
            assertEquals(lookedCardB.shortToken(), lookEnerG2.getDataArgument(1), "Guest gets shortToken id~img on late CARD_HINT");

            // 11i. Regression test for Deck-Out Refresh + Refresh Penalty (ActionRefresh 1089 + ActionTrash 1091 -> Trash top Life Cloth!)
            int trashMovedCount = 0;
            while (!st.getPlayer(0).mainDeck.isEmpty()) {
                AuthoritativeGameState.CardRecord dCard = st.getPlayer(0).mainDeck.removeFirst();
                dCard.zone = "T";
                dCard.originZone = "T";
                trashMovedCount++;
            }
            assertEquals(0, st.getPlayer(0).mainDeck.size(), "Host deck emptied before refresh");
            int lcBeforeRefresh = st.getPlayer(0).lifeCloth.size();
            send(hostSock, localhost, testGamePort, PacketUtil.buildPacketArgs("META", GameSession.HOST_KEY, "REFRESH", "1089", "0"));
            send(guestSock, localhost, testGamePort, PacketUtil.buildPacketArgs("META", GameSession.GUEST_KEY, "REFRESH", "1089", "0"));
            Thread.sleep(30);
            assertEquals(trashMovedCount, st.getPlayer(0).mainDeck.size(), "META|REFRESH restores all Trash cards back into Main Deck!");

            // Both Host and Guest send RQ for RuleProcessing's no-arg ActionTrash() (1091) with NO hint and cid=0 -> server pops top LC!
            send(hostSock, localhost, testGamePort, PacketUtil.buildPacketArgs("META", GameSession.HOST_KEY, "ACT", "1091", "ActionTrash", "tp=0", "tc=5"));
            send(guestSock, localhost, testGamePort, PacketUtil.buildPacketArgs("META", GameSession.GUEST_KEY, "ACT", "1091", "ActionTrash", "tp=0", "tc=5"));
            send(hostSock, localhost, testGamePort, PacketUtil.buildPacketArgs("RQ", GameSession.HOST_KEY, "1091", "ActionTrash"));
            send(guestSock, localhost, testGamePort, PacketUtil.buildPacketArgs("RQ", GameSession.GUEST_KEY, "1091", "ActionTrash"));
            PacketParser refTrashH = recv(hostSock);
            PacketParser refTrashG = recv(guestSock);
            assertEquals("RQX", refTrashH.getPacketDataToken(), "Host receives RQX$1091 for Refresh Penalty ActionTrash");
            assertEquals("RQX", refTrashG.getPacketDataToken(), "Guest receives RQX$1091 for Refresh Penalty ActionTrash");
            assertTrue(refTrashH.getDataArgument(1).endsWith("~LC"), "Refresh Penalty token has ~LC zone suffix: " + refTrashH.getDataArgument(1));
            assertEquals(refTrashH.getDataArgument(1), refTrashG.getDataArgument(1), "Both players trash the exact same top Life Cloth card");
            assertEquals(lcBeforeRefresh - 1, st.getPlayer(0).lifeCloth.size(), "Host Life Cloth decremented by 1 on refresh");

            // 11j. Regression test for paid Center LRIG ActionGrow when opponent RQ arrives before PAY (and rogue CARD_HINT!)
            //      CARD_HINT must NOT prematurely resolve ActionGrow without the paid Ener IDs from PAY!
            AuthoritativeGameState.CardRecord guestNextLrig = guestLrigs.get(Math.min(1, guestLrigs.size() - 1));
            guestNextLrig.zone = "DL";
            assertTrue(guestNextLrig != null, "Guest has an LRIG card in DL for paid grow test");
            // Host (opponent) queues RQ#1120|ActionGrow first
            send(hostSock, localhost, testGamePort, PacketUtil.buildPacketArgs("RQ", GameSession.HOST_KEY, "1120", "ActionGrow"));
            Thread.sleep(25);
            // Guest dispatches ActionManualGrow (sends GROW_NEXT, and even if a rogue CARD_HINT arrives, ActionGrow must wait for PAY!)
            send(guestSock, localhost, testGamePort, PacketUtil.buildPacketArgs("META", GameSession.GUEST_KEY, "GROW_NEXT", "1120", String.valueOf(guestNextLrig.id)));
            send(guestSock, localhost, testGamePort, PacketUtil.buildPacketArgs("META", GameSession.GUEST_KEY, "CARD_HINT", "1120", String.valueOf(guestNextLrig.id), "DL", "1"));
            Thread.sleep(25);
            // Guest pays 2 Green Ener cards via PAY#1120|-40|G|-41|G
            send(guestSock, localhost, testGamePort, PacketUtil.buildPacketArgs("PAY", GameSession.GUEST_KEY, "1120", "-40", "G", "-41", "G"));
            PacketParser payxG1120 = recv(guestSock);
            PacketParser growRqxH1120 = recv(hostSock);
            assertEquals("PAYX", payxG1120.getPacketDataToken(), "Guest gets PAYX for paid Grow 1120");
            assertEquals("RQX", growRqxH1120.getPacketDataToken(), "Host gets RQX for paid Grow 1120");
            assertEquals("1120", growRqxH1120.getDataArgument(0), "Host Grow RQX order=1120");
            assertTrue(growRqxH1120.getDataArgument(1).endsWith("~DL"), "Host Grow RQX arg[1] has ~DL: " + growRqxH1120.getDataArgument(1));
            assertEquals(6, growRqxH1120.getDataArgsNum(), "Host Grow RQX MUST carry paid Ener args (order, nextLrig, -40, G, -41, G)");
            assertEquals("-40", growRqxH1120.getDataArgument(2), "Host Grow RQX enerId1 preserved");
            assertEquals("G", growRqxH1120.getDataArgument(3), "Host Grow RQX color1 preserved");
            assertEquals("-41", growRqxH1120.getDataArgument(4), "Host Grow RQX enerId2 preserved");
            assertEquals("G", growRqxH1120.getDataArgument(5), "Host Grow RQX color2 preserved");

            // 11k. Regression test for ActionManualChoiceHand (SELCH|<count>) paired with opponent ActionPlayerChoiceCard (G7 Tamago fix)
            send(guestSock, localhost, testGamePort, PacketUtil.buildPacketArgs("RQ", GameSession.GUEST_KEY, "1130", "ActionPlayerChoiceCard"));
            Thread.sleep(20);
            send(hostSock, localhost, testGamePort, PacketUtil.buildPacketArgs("SELCH", GameSession.HOST_KEY, "1130", "2"));
            PacketParser selchxH = recv(hostSock);
            PacketParser selchRqxG = recv(guestSock);
            assertEquals("SELCHX", selchxH.getPacketDataToken(), "Host receives SELCHX for ActionManualChoiceHand");
            assertEquals("!1", selchxH.getDataArgument(1), "SELCHX confirms !1");
            assertEquals("RQX", selchRqxG.getPacketDataToken(), "Guest receives RQX for paired ActionPlayerChoiceCard");
            assertEquals("1130", selchRqxG.getDataArgument(0), "Guest SELCH RQX order=1130");
            assertEquals(3, selchRqxG.getDataArgsNum(), "Guest SELCH RQX carries 2 picked hand card IDs (order + 2 ids)");

            // 11l. Regression test for ActionAddToLifeCloth (META|ADD_LC) keeping Life Cloth in sync for ActionCrush (G3 Sanga fix)
            int lcBeforeAdd = st.getPlayer(1).lifeCloth.size();
            int deckBeforeAdd = st.getPlayer(1).mainDeck.size();
            send(hostSock, localhost, testGamePort, PacketUtil.buildPacketArgs("META", GameSession.HOST_KEY, "ADD_LC", "1140", "1", "1", "TOP"));
            send(guestSock, localhost, testGamePort, PacketUtil.buildPacketArgs("META", GameSession.GUEST_KEY, "ADD_LC", "1140", "1", "1", "TOP"));
            Thread.sleep(25);
            assertEquals(lcBeforeAdd + 1, st.getPlayer(1).lifeCloth.size(), "META|ADD_LC adds 1 card to Guest Life Cloth (deduplicated across both clients)");
            assertEquals(deckBeforeAdd - 1, st.getPlayer(1).mainDeck.size(), "META|ADD_LC pops 1 card from Guest Main Deck");

            // 11m. Regression test for dynamically crafted token card MOVE + ACTLRIG expansion (G1 Zeal/Yamino fix)
            send(guestSock, localhost, testGamePort, PacketUtil.buildPacketArgs("META", GameSession.GUEST_KEY, "MOVE", "-54", "R", "DL", "WX25-P1-TK2"));
            Thread.sleep(25);
            send(guestSock, localhost, testGamePort, PacketUtil.buildPacketArgs("ACTLRIG", GameSession.GUEST_KEY, "1150", "-54"));
            PacketParser actlrigxG = recvToken(guestSock, "ACTLRIGX");
            PacketParser actlrigH = recvToken(hostSock, "ACTLRIG");
            assertEquals("ACTLRIGX", actlrigxG.getPacketDataToken(), "Guest gets ACTLRIGX for crafted token -54");
            assertEquals("ACTLRIG", actlrigH.getPacketDataToken(), "Host gets ACTLRIG push for crafted token -54");
            assertTrue(actlrigH.getDataArgument(1).startsWith("-54~") && actlrigH.getDataArgument(1).endsWith("~DL"),
                    "Host ACTLRIG push expands crafted token -54 with ~img~DL: " + actlrigH.getDataArgument(1));
            send(hostSock, localhost, testGamePort, PacketUtil.buildPacketArgs("RRX", GameSession.HOST_KEY, "1150"));

            // 11n. Regression test for under-LRIG ("L") ActionReveal via CARD_HINT (G8 Remember/Mahomaho fix)
            AuthoritativeGameState.CardRecord hostCardForL = st.getPlayer(0).hand.get(0);
            send(guestSock, localhost, testGamePort, PacketUtil.buildPacketArgs("META", GameSession.GUEST_KEY, "ACT", "1160", "ActionReveal", "tp=1", "tc=5", "cid=0", "loc=L", "owner=0"));
            send(guestSock, localhost, testGamePort, PacketUtil.buildPacketArgs("RQ", GameSession.GUEST_KEY, "1160", "ActionReveal"));
            Thread.sleep(20);
            send(hostSock, localhost, testGamePort, PacketUtil.buildPacketArgs("META", GameSession.HOST_KEY, "CARD_HINT", "1160", String.valueOf(hostCardForL.id), "L", "0", hostCardForL.imageSet));
            PacketParser revealRqxG = recv(guestSock);
            assertEquals("RQX", revealRqxG.getPacketDataToken(), "Guest receives RQX for under-LRIG ActionReveal via CARD_HINT");
            assertEquals("1160", revealRqxG.getDataArgument(0), "Reveal RQX order=1160");
            assertTrue(revealRqxG.getDataArgument(1).startsWith(hostCardForL.id + "~"),
                    "Reveal RQX carries shortToken id~img for dummy CardIndex: " + revealRqxG.getDataArgument(1));

            // 11o. Regression test for post-SELCH ActionDiscard resolved via owner's CARD_HINT (G4/G6/G7 fix!)
            AuthoritativeGameState.CardRecord guestDiscCard = st.getPlayer(1).hand.get(0);
            send(hostSock, localhost, testGamePort, PacketUtil.buildPacketArgs("META", GameSession.HOST_KEY, "ACT", "1165", "ActionDiscard", "tp=0", "tc=5", "cid=0", "loc=H", "owner=1"));
            send(hostSock, localhost, testGamePort, PacketUtil.buildPacketArgs("RQ", GameSession.HOST_KEY, "1165", "ActionDiscard"));
            Thread.sleep(20);
            send(guestSock, localhost, testGamePort, PacketUtil.buildPacketArgs("META", GameSession.GUEST_KEY, "CARD_HINT", "1165", String.valueOf(guestDiscCard.id), "H", "1", guestDiscCard.imageSet));
            PacketParser discRqxH = recvToken(hostSock, "RQX");
            assertEquals("RQX", discRqxH.getPacketDataToken(), "Host receives RQX for post-SELCH ActionDiscard via owner's CARD_HINT");
            assertEquals("1165", discRqxH.getDataArgument(0), "Post-SELCH ActionDiscard RQX order=1165");
            assertTrue(discRqxH.getDataArgument(1).startsWith(guestDiscCard.id + "~"),
                    "Post-SELCH ActionDiscard RQX carries guest card token: " + discRqxH.getDataArgument(1));

            // 11p. Regression test for ActionLook on an empty zone (0 Life Cloth, e.g. Remember//Memoria @A)
            //      Both viewer and opponent MUST receive "0" (never "1~LC", which causes Optional.of(null) NPE!).
            st.getPlayer(1).lifeCloth.clear();
            send(guestSock, localhost, testGamePort, PacketUtil.buildPacketArgs("META", GameSession.GUEST_KEY, "ACT", "1170", "ActionLook", "tp=1", "tc=8", "hint=LOOK;1;LC;TOP;1"));
            send(hostSock, localhost, testGamePort, PacketUtil.buildPacketArgs("META", GameSession.HOST_KEY, "ACT", "1170", "ActionLook", "tp=1", "tc=8", "hint=LOOK;1;LC;TOP;1"));
            send(guestSock, localhost, testGamePort, PacketUtil.buildPacketArgs("RQ", GameSession.GUEST_KEY, "1170", "ActionLook"));
            send(hostSock, localhost, testGamePort, PacketUtil.buildPacketArgs("RQ", GameSession.HOST_KEY, "1170", "ActionLook"));
            PacketParser lookEmptyG = recvToken(guestSock, "RQX");
            PacketParser lookEmptyH = recvToken(hostSock, "RQX");
            assertEquals("1170", lookEmptyG.getDataArgument(0), "Empty LC ActionLook Guest RQX order=1170");
            assertEquals("0", lookEmptyG.getDataArgument(1), "Empty LC ActionLook Guest (viewer) MUST receive 0");
            assertEquals("1170", lookEmptyH.getDataArgument(0), "Empty LC ActionLook Host RQX order=1170");
            assertEquals("0", lookEmptyH.getDataArgument(1), "Empty LC ActionLook Host (opponent) MUST receive 0");

            // 11q. Regression test for multi-card ActionDiscard.listCards via META|CARD_HINT_LIST (G2 Tamago / G4 Deus fix!)
            AuthoritativeGameState.CardRecord gDisc1 = st.getPlayer(1).hand.get(0);
            AuthoritativeGameState.CardRecord gDisc2 = st.getPlayer(1).hand.get(1);
            send(hostSock, localhost, testGamePort, PacketUtil.buildPacketArgs("META", GameSession.HOST_KEY, "ACT", "1175", "ActionDiscard", "tp=0", "tc=6", "cid=0", "loc=", "owner=-1"));
            send(hostSock, localhost, testGamePort, PacketUtil.buildPacketArgs("RQ", GameSession.HOST_KEY, "1175", "ActionDiscard"));
            Thread.sleep(20);
            String item1 = gDisc1.id + "~H~1~" + gDisc1.imageSet;
            String item2 = gDisc2.id + "~H~1~" + gDisc2.imageSet;
            send(guestSock, localhost, testGamePort, PacketUtil.buildPacketArgs("META", GameSession.GUEST_KEY, "CARD_HINT_LIST", "1175", item1, item2));
            PacketParser multiDiscRqxH = recvToken(hostSock, "RQX");
            assertEquals("1175", multiDiscRqxH.getDataArgument(0), "Multi-card ActionDiscard RQX order=1175");
            assertEquals(3, multiDiscRqxH.getDataArgsNum(), "Multi-card ActionDiscard RQX carries order + 2 full tokens");
            assertTrue(multiDiscRqxH.getDataArgument(1).startsWith(gDisc1.id + "~") && multiDiscRqxH.getDataArgument(1).endsWith("~H"),
                    "Multi-card ActionDiscard arg[1] is fullToken ~H: " + multiDiscRqxH.getDataArgument(1));
            assertTrue(multiDiscRqxH.getDataArgument(2).startsWith(gDisc2.id + "~") && multiDiscRqxH.getDataArgument(2).endsWith("~H"),
                    "Multi-card ActionDiscard arg[2] is fullToken ~H: " + multiDiscRqxH.getDataArgument(2));

            // 11q2. Same multi-card ActionDiscard when CARD_HINT_LIST arrives BEFORE opponent's RQ (the exact live G2/G4 race order!)
            send(guestSock, localhost, testGamePort, PacketUtil.buildPacketArgs("META", GameSession.GUEST_KEY, "CARD_HINT_LIST", "1176", item1, item2));
            Thread.sleep(20);
            send(hostSock, localhost, testGamePort, PacketUtil.buildPacketArgs("META", GameSession.HOST_KEY, "ACT", "1176", "ActionDiscard", "tp=0", "tc=6", "cid=0", "loc=", "owner=-1"));
            send(hostSock, localhost, testGamePort, PacketUtil.buildPacketArgs("RQ", GameSession.HOST_KEY, "1176", "ActionDiscard"));
            PacketParser multiDiscPreRqxH = recvToken(hostSock, "RQX");
            assertEquals("1176", multiDiscPreRqxH.getDataArgument(0), "Pre-hinted ActionDiscard RQX order=1176");
            assertEquals(3, multiDiscPreRqxH.getDataArgsNum(), "Pre-hinted ActionDiscard RQX carries order + 2 full tokens");
            assertTrue(multiDiscPreRqxH.getDataArgument(1).startsWith(gDisc1.id + "~") && multiDiscPreRqxH.getDataArgument(1).endsWith("~H"),
                    "Pre-hinted ActionDiscard arg[1] is fullToken ~H: " + multiDiscPreRqxH.getDataArgument(1));

            // 11r. Regression test for ENDCUT immediate ENDCUTX + delayed ENDCUT opponent push (G5 Cut-In localhost race fix)
            send(guestSock, localhost, testGamePort, PacketUtil.buildPacketArgs("ENDCUT", GameSession.GUEST_KEY, "1180"));
            PacketParser endcutxG = recvToken(guestSock, "ENDCUTX");
            PacketParser endcutH = recvToken(hostSock, "ENDCUT");
            assertEquals("1180", endcutxG.getDataArgument(0), "Guest gets ENDCUTX order=1180");
            assertEquals("1180", endcutH.getDataArgument(0), "Host gets delayed ENDCUT push order=1180");
            assertEquals("!1", endcutH.getDataArgument(1), "Host ENDCUT push carries !1");
            send(hostSock, localhost, testGamePort, PacketUtil.buildPacketArgs("RRX", GameSession.HOST_KEY, "1180"));

            // 11s. Regression test for eager SELC token expansion BEFORE chooser races ahead with META|MOVE (O -> R)
            AuthoritativeGameState.CardRecord lookedCard = st.getPlayer(0).hand.get(0);
            lookedCard.zone = "O";
            send(hostSock, localhost, testGamePort, PacketUtil.buildPacketArgs("SELC", GameSession.HOST_KEY, "1185", String.valueOf(lookedCard.id)));
            PacketParser selcxRace = recvToken(hostSock, "SELCX");
            assertEquals("1185", selcxRace.getDataArgument(0), "Host gets SELCX for order 1185");
            // Host immediately races ahead and reveals card (O -> R) BEFORE Guest sends RQ#1185!
            send(hostSock, localhost, testGamePort, PacketUtil.buildPacketArgs("META", GameSession.HOST_KEY, "MOVE", String.valueOf(lookedCard.id), "O", "R"));
            Thread.sleep(20);
            send(guestSock, localhost, testGamePort, PacketUtil.buildPacketArgs("RQ", GameSession.GUEST_KEY, "1185", "ActionPlayerChoiceCard"));
            PacketParser raceRqxG = recvToken(guestSock, "RQX");
            assertEquals("1185", raceRqxG.getDataArgument(0), "Guest receives RQX order=1185 after chooser raced ahead");
            assertTrue(raceRqxG.getDataArgument(1).startsWith(lookedCard.id + "~") && raceRqxG.getDataArgument(1).endsWith("~O"),
                    "Guest RQX MUST still carry eagerly-expanded ~O token even after META|MOVE O->R: " + raceRqxG.getDataArgument(1));

            // 11t. Regression test for selecting the same LOOKED ("O") card twice before it leaves "O" (Batch 1 G6/G12 fix):
            //      First SELC expands to id~img~O; second SELC while still in "O" MUST send plain id (avoiding
            //      RandomizedPrivateCardResolver Index -1 crash); after moving O->D->O it expands to ~O again!
            AuthoritativeGameState.CardRecord lookTwice = st.getPlayer(0).hand.get(1);
            lookTwice.zone = "O";
            lookTwice.revealedToOpponentInZone = null;
            String exp1 = st.expandTokenForOpponent(String.valueOf(lookTwice.id));
            String exp2 = st.expandTokenForOpponent(String.valueOf(lookTwice.id));
            assertTrue(exp1.startsWith(lookTwice.id + "~") && exp1.endsWith("~O"),
                    "First LOOKED expansion returns fullToken ~O: " + exp1);
            assertEquals(String.valueOf(lookTwice.id), exp2,
                    "Second LOOKED expansion while still in O returns plain id (no duplicate ~O crash)");
            st.syncCardLocation(lookTwice.id, "O", "D");
            st.syncCardLocation(lookTwice.id, "D", "O");
            String exp3 = st.expandTokenForOpponent(String.valueOf(lookTwice.id));
            assertTrue(exp3.startsWith(lookTwice.id + "~") && exp3.endsWith("~O"),
                    "After leaving and re-entering O, expansion returns fullToken ~O again: " + exp3);

            // 11u. Regression test for both-players RQ|ActionEnerCharge fallback when last deck card is in REVEALED (Batch 2 G24 fix)
            AuthoritativeGameState.CardRecord revDeckTop = st.popCard(1, "D", true);
            revDeckTop.originZone = "D";
            revDeckTop.zone = "R";
            st.getPlayer(1).revealed.add(revDeckTop);
            send(hostSock, localhost, testGamePort, PacketUtil.buildPacketArgs("META", GameSession.HOST_KEY, "ACT", "1190", "ActionEnerCharge", "tp=1", "tc=12"));
            send(guestSock, localhost, testGamePort, PacketUtil.buildPacketArgs("META", GameSession.GUEST_KEY, "ACT", "1190", "ActionEnerCharge", "tp=1", "tc=12"));
            send(hostSock, localhost, testGamePort, PacketUtil.buildPacketArgs("RQ", GameSession.HOST_KEY, "1190", "ActionEnerCharge"));
            send(guestSock, localhost, testGamePort, PacketUtil.buildPacketArgs("RQ", GameSession.GUEST_KEY, "1190", "ActionEnerCharge"));
            PacketParser ecRevH = recvToken(hostSock, "RQX");
            PacketParser ecRevG = recvToken(guestSock, "RQX");
            assertEquals("1190", ecRevH.getDataArgument(0), "Both-RQ ActionEnerCharge Host RQX order=1190");
            assertEquals(String.valueOf(revDeckTop.id), ecRevH.getDataArgument(1), "Both-RQ ActionEnerCharge pops REVEALED deck top as plain id");
            assertEquals("1190", ecRevG.getDataArgument(0), "Both-RQ ActionEnerCharge Guest RQX order=1190");
            assertEquals(String.valueOf(revDeckTop.id), ecRevG.getDataArgument(1), "Both-RQ ActionEnerCharge Guest receives same plain id");

            // 11v. Regression test for Hanare Luminous Crush override -> new ActionTrash(dummy LC CardIndex, cid=0, loc=LC) (Batch 3 G25 fix)
            int lcCountBefore = st.getPlayer(0).lifeCloth.size();
            assertTrue(lcCountBefore > 0, "Host has Life Cloth for Hanare Luminous override test");
            AuthoritativeGameState.CardRecord expectedTopLc = st.peekCard(0, "LC", true, 0);
            send(hostSock, localhost, testGamePort, PacketUtil.buildPacketArgs("META", GameSession.HOST_KEY, "ACT", "1195", "ActionTrash", "tp=1", "tc=8", "cid=0", "loc=LC", "owner=0", "zidx=" + (lcCountBefore - 1), "zsize=" + lcCountBefore));
            send(guestSock, localhost, testGamePort, PacketUtil.buildPacketArgs("META", GameSession.GUEST_KEY, "ACT", "1195", "ActionTrash", "tp=1", "tc=8", "cid=0", "loc=LC", "owner=0", "zidx=" + (lcCountBefore - 1), "zsize=" + lcCountBefore));
            send(hostSock, localhost, testGamePort, PacketUtil.buildPacketArgs("RQ", GameSession.HOST_KEY, "1195", "ActionTrash"));
            send(guestSock, localhost, testGamePort, PacketUtil.buildPacketArgs("RQ", GameSession.GUEST_KEY, "1195", "ActionTrash"));
            PacketParser hanareH = recvToken(hostSock, "RQX");
            PacketParser hanareG = recvToken(guestSock, "RQX");
            assertEquals("1195", hanareH.getDataArgument(0), "Hanare override ActionTrash Host RQX order=1195");
            assertEquals(expectedTopLc.shortToken(), hanareH.getDataArgument(1), "Hanare override ActionTrash Host gets shortToken of top LC");
            assertEquals(expectedTopLc.shortToken(), hanareG.getDataArgument(1), "Hanare override ActionTrash Guest gets same shortToken");
            assertEquals(lcCountBefore - 1, st.getPlayer(0).lifeCloth.size(), "Hanare override popped top LC from authoritative state");
            assertEquals("T", expectedTopLc.zone, "Hanare override moved top LC to Trash zone");

            // 11w. Regression test for owner-only META|MOVE (Batch 4 G44 Layla/Machina fix):
            //      Non-owner HOST sending a stale META|MOVE for Guest's card MUST NOT overwrite Guest's "O" zone!
            AuthoritativeGameState.CardRecord guestLookCard = st.getPlayer(1).hand.get(0);
            send(guestSock, localhost, testGamePort, PacketUtil.buildPacketArgs("META", GameSession.GUEST_KEY, "MOVE", String.valueOf(guestLookCard.id), "T", "O"));
            Thread.sleep(20);
            assertEquals("O", guestLookCard.zone, "Guest owner META|MOVE sets card zone to O");
            send(hostSock, localhost, testGamePort, PacketUtil.buildPacketArgs("META", GameSession.HOST_KEY, "MOVE", String.valueOf(guestLookCard.id), "O", "T"));
            Thread.sleep(20);
            assertEquals("O", guestLookCard.zone, "Non-owner HOST stale META|MOVE MUST NOT overwrite Guest card zone!");

            // 12. Regression test for Surrender (GG -> sender gets GGX$!1|0, opponent gets GG$0|1|1)
            send(guestSock, localhost, testGamePort, PacketUtil.buildPacket("GG", GameSession.GUEST_KEY));
            PacketParser ggxG = recvToken(guestSock, "GGX");
            PacketParser ggH = recvToken(hostSock, "GG");
            assertEquals("GGX", ggxG.getPacketDataToken(), "Surrendering player gets GGX");
            assertEquals("!1", ggxG.getDataArgument(0), "GGX arg[0] MUST be !1 so OverlayGameControls shows Lose screen!");
            assertTrue(ggxG.getDataArgsNum() >= 2, "GGX has >= 2 args");
            assertEquals("GG", ggH.getPacketDataToken(), "Opponent gets GG push");

            // Verify auto-saved .replay file parses cleanly via Open!batoru's real ReplayDataParser
            Path savedReplay = session.getReplayRecorder().getLastSavedPath();
            assertTrue(savedReplay != null && java.nio.file.Files.exists(savedReplay),
                    "Replay file MUST be auto-saved on game end");
            open.batoru.replays.ReplayDataParser replayParser = new open.batoru.replays.ReplayDataParser(savedReplay);
            replayParser.parse();
            assertEquals(open.batoru.replays.ReplayDataParser.ParseResult.SUCCESS, replayParser.getParseResult(),
                    "ReplayDataParser MUST parse auto-saved offline replay as SUCCESS");
            assertEquals("TestHost", replayParser.getUsername(), "Replay host username");
            assertEquals("TestGuest", replayParser.getUsernameOP(), "Replay guest username");
            assertEquals(Boolean.TRUE, replayParser.isWin(), "Host wins when Guest surrenders");
            assertEquals(open.batoru.replays.ReplayDataParser.GameEndReason.SURRENDER, replayParser.getGameEndReason(),
                    "Replay end reason is SURRENDER");
            assertTrue(replayParser.getData().size() > 10, "Replay contains full packet stream");
        } finally {
            session.stop();
            try (var stream = java.nio.file.Files.walk(tempReplayDir)) {
                stream.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                    try { java.nio.file.Files.deleteIfExists(p); } catch (Exception ignored) {}
                });
            }
        }
        System.out.println("[PASS] testLiveUdpGameSession");
    }

    private static void send(DatagramSocket sock, InetAddress addr, int port, String wire) throws Exception {
        byte[] b = wire.getBytes(StandardCharsets.UTF_8);
        sock.send(new DatagramPacket(b, b.length, addr, port));
    }

    private static PacketParser recvToken(DatagramSocket sock, String expectedToken) throws Exception {
        PacketParser pp = recv(sock);
        for (int i = 0; i < 10 && !expectedToken.equals(pp.getPacketDataToken()); i++) {
            pp = recv(sock);
        }
        return pp;
    }

    private static PacketParser recv(DatagramSocket sock) throws Exception {
        byte[] buf = new byte[4096];
        DatagramPacket dp = new DatagramPacket(buf, buf.length);
        sock.receive(dp);
        String raw = new String(dp.getData(), 0, dp.getLength(), StandardCharsets.UTF_8);
        return new PacketParser(raw);
    }
}
