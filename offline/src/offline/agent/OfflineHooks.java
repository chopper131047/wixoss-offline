package offline.agent;

import javafx.application.Platform;
import javafx.stage.Stage;
import offline.common.OfflineConfig;
import offline.common.PacketUtil;
import open.batoru.Main;
import open.batoru.core.Deck;
import open.batoru.core.Game;
import open.batoru.core.Game.GamePlayerRole;
import open.batoru.core.Game.GameState;
import open.batoru.core.Player;
import open.batoru.core.gameplay.CardIndex;
import open.batoru.core.gameplay.GameAction;
import open.batoru.core.gameplay.GameConst.CardLocation;
import open.batoru.core.gameplay.GameRules;
import open.batoru.core.rooms.Room;
import open.batoru.data.CardConst.PlayFormat;
import open.batoru.data.ability.CardAbilities;
import open.batoru.game.Zone;
import open.batoru.game.Zone.ZonePosition;
import open.batoru.game._3d.Card3D;
import open.batoru.networking.GameReceiver;
import open.batoru.networking.NetworkFrame;
import open.batoru.networking.PacketParser;
import open.batoru.networking.connection.GameSendPlayerConnectAttempt;
import open.batoru.networking.connection.RunnableConnection;
import open.batoru.ui.UI;

import java.lang.reflect.Field;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedDeque;

/**
 * Runtime hook target invoked by bytecode injected via ClassPatcher.
 */
public final class OfflineHooks {

    private static DatagramSocket metaSocket;
    private static InetAddress metaAddress;

    /** Pending metadata captured from CardAbilities right before an action is queued. */
    private static final ThreadLocal<ConcurrentLinkedDeque<String>> PENDING_ABILITY_META =
            ThreadLocal.withInitial(ConcurrentLinkedDeque::new);

    /** Maps a queued GameAction instance -> captured metadata string. */
    private static final Map<GameAction<?>, String> ACTION_META_MAP =
            Collections.synchronizedMap(new IdentityHashMap<>());

    /** Tracks which action instances already transmitted META to server. */
    private static final Set<GameAction<?>> SENT_ACTIONS =
            Collections.synchronizedSet(Collections.newSetFromMap(new IdentityHashMap<>()));

    /** Tracks the most recently queued ActionRefresh so its paired RuleProcessing ActionTrash() gets a LC pop hint. */
    private static volatile int lastRefreshOrderId = -1;
    private static volatile int lastRefreshRoleId = -1;

    private static volatile boolean metaInitialized = false;

    private static synchronized void ensureMetaSocket() {
        if (metaInitialized) return;
        try {
            metaSocket = new DatagramSocket();
            metaAddress = InetAddress.getByName(OfflineConfig.getTargetHost());
            metaInitialized = true;
        } catch (Exception e) {
            System.err.println("[OfflineHooks] Failed to create meta socket: " + e);
        }
    }

    private static int getGamePort() {
        Game g = Game.getCurrentGame();
        if (g != null) {
            return g.getGameServerPort();
        }
        int offset = 0;
        try {
            offset = Integer.parseInt(System.getProperty(OfflineConfig.PROP_PORT_OFFSET, "0"));
        } catch (Exception ignored) {}
        return OfflineConfig.PORT_GAME_BASE + offset;
    }

    private static void sendMeta(String payload) {
        if (!OfflineConfig.isOfflineEnabled()) return;
        ensureMetaSocket();
        if (metaSocket == null || metaAddress == null) return;
        try {
            String key = Player.getKeyHash();
            if (key == null || key.isEmpty()) {
                key = System.getProperty(OfflineConfig.PROP_KEYHASH, "OFFLINE");
            }
            String pktStr = PacketUtil.buildPacket("META", key + "|" + payload);
            byte[] buf = pktStr.getBytes(StandardCharsets.UTF_8);
            // Send META to the EXACT SAME UDP gamePort as RQ so GameSession processes META strictly before RQ (FIFO)!
            DatagramPacket dp = new DatagramPacket(buf, buf.length, metaAddress, getGamePort());
            metaSocket.send(dp);
        } catch (Exception e) {
            System.err.println("[OfflineHooks] Failed to send META: " + e);
        }
    }

    private static String roleIdStr(GamePlayerRole role) {
        return role == null ? "-1" : String.valueOf(role.getId());
    }

    private static String locStr(CardLocation loc) {
        if (loc == null) return "";
        try {
            Field f = CardLocation.class.getDeclaredField("shortLabel");
            f.setAccessible(true);
            Object v = f.get(loc);
            if (v != null) return v.toString();
        } catch (Exception ignored) {}
        return loc.name();
    }

    private static String posStr(ZonePosition pos) {
        return pos == null ? "TOP" : pos.name();
    }

    // ==================== Main Startup & Window Positioning ====================

    public static void onMainStarted(Stage stage) {
        if (!OfflineConfig.isOfflineEnabled()) return;
        System.out.println("[OfflineHooks] onMainStarted invoked!");
        try {
            if (OfflineConfig.isAiEnabled() && OfflineConfig.isAiWindowHidden()) {
                // Keep JavaFX 3D animations ticking at full speed off-screen instead of iconifying
                stage.setMaximized(false);
                stage.setWidth(640);
                stage.setHeight(400);
                stage.setX(-32000);
                stage.setY(-32000);
                stage.setOpacity(0.0);
                stage.toBack();
            } else {
                String winX = System.getProperty(OfflineConfig.PROP_WIN_X);
                String winY = System.getProperty(OfflineConfig.PROP_WIN_Y);
                String winW = System.getProperty(OfflineConfig.PROP_WIN_W);
                String winH = System.getProperty(OfflineConfig.PROP_WIN_H);
                if (winW != null && winH != null) {
                    stage.setMaximized(false);
                    stage.setWidth(Double.parseDouble(winW));
                    stage.setHeight(Double.parseDouble(winH));
                    if (winX != null) stage.setX(Double.parseDouble(winX));
                    if (winY != null) stage.setY(Double.parseDouble(winY));
                }
            }
        } catch (Exception e) {
            System.err.println("[OfflineHooks] Window layout failed: " + e);
        }

        if ("true".equalsIgnoreCase(System.getProperty(OfflineConfig.PROP_AUTOSTART, "false"))) {
            Platform.runLater(OfflineHooks::autoStartOfflineGame);
        }

        if (OfflineConfig.isAiEnabled()) {
            Platform.runLater(offline.ai.AiController::start);
        }
    }

    private static void autoStartOfflineGame() {
        try {
            String roleStr = System.getProperty(OfflineConfig.PROP_ROLE, "HOST");
            GamePlayerRole myRole = "GUEST".equalsIgnoreCase(roleStr)
                    ? GamePlayerRole.GUEST : GamePlayerRole.HOST;
            String myName = System.getProperty(OfflineConfig.PROP_USERNAME,
                    myRole == GamePlayerRole.HOST ? "Player 1" : "Player 2");
            String opName = System.getProperty(OfflineConfig.PROP_OPPONENT,
                    myRole == GamePlayerRole.HOST ? "Player 2" : "Player 1");
            String keyHash = System.getProperty(OfflineConfig.PROP_KEYHASH,
                    myRole == GamePlayerRole.HOST ? "OFFLINE_HOST_KEY" : "OFFLINE_GUEST_KEY");
            int portOffset = Integer.parseInt(System.getProperty(OfflineConfig.PROP_PORT_OFFSET, "0"));
            int gameId = Integer.parseInt(System.getProperty(OfflineConfig.PROP_GAME_ID, "1001"));
            int roomFlags = Integer.parseInt(System.getProperty(OfflineConfig.PROP_ROOM_FLAGS, "7"));

            PlayFormat format = parseFormat(System.getProperty(OfflineConfig.PROP_FORMAT, "DIVA"));
            Room.StartingPlayer startingPlayer = parseStartingPlayer(
                    System.getProperty(OfflineConfig.PROP_STARTING_PLAYER, "RANDOM"));

            Player.setUsername(myName);
            Player.setKeyHash(keyHash);
            if (Player.getNetworkFrame() == null) {
                Player.setNetworkFrame(new NetworkFrame());
            }

            Room room = new Room(1, roomFlags, format, startingPlayer, Room.TimeLimit.UNLIMITED, 0, "Offline 2P Match");
            room.setGameId(gameId);
            String hostName = (myRole == GamePlayerRole.HOST) ? myName : opName;
            String guestName = (myRole == GamePlayerRole.GUEST) ? myName : opName;
            room.getPlayerData(GamePlayerRole.HOST).setPlayerName(hostName);
            room.getPlayerData(GamePlayerRole.GUEST).setPlayerName(guestName);

            Main.updateWindowTitle("[OFFLINE " + roleStr + "] ");
            UI.getTabGame().prepareNewGame(myName, opName);

            Game game = new Game(portOffset, gameId, myRole, room);
            Game.setCurrentGame(game);
            game.setGameState(GameState.CONNECTING);

            System.out.println("[OfflineHooks] autoStartOfflineGame starting for role=" + roleStr + ", portOffset=" + portOffset);
            @SuppressWarnings("deprecation") // Upstream Open!batoru API uses RunnableConnection for game socket handshake
            RunnableConnection conn = new RunnableConnection(
                    () -> new GameSendPlayerConnectAttempt(game.getGameServerPortOffset()),
                    (DatagramSocket socket, PacketParser pp, RunnableConnection.ResponseStatus status) -> {
                        System.out.println("[OfflineHooks] Connect response status=" + status + " for role=" + roleStr);
                        if (status != RunnableConnection.ResponseStatus.SUCCESS) {
                            System.err.println("[OfflineHooks] Failed to connect to local game server: " + status);
                            return;
                        }
                        if (Game.getCurrentGame() == null
                                || Game.getCurrentGame().getGameState() != GameState.CONNECTING) {
                            return;
                        }
                        Game.getCurrentGame().setGameState(GameState.GAME_SETUP);
                        UI.getTabGame().initNewGame();
                        Player.getNetworkFrame().startGameReceiver(
                                new GameReceiver(socket, game.getGameServerPortOffset()));
                        Game.getCurrentGame().initStartActions();
                        Main.updateWindowTitle("[OFFLINE " + roleStr + "] ");
                    }
            );
            Thread t = new Thread(conn, "OfflineAutoConnect-" + roleStr);
            t.setDaemon(true);
            t.start();
        } catch (Exception e) {
            System.err.println("[OfflineHooks] Auto-start offline game failed: " + e);
            e.printStackTrace();
        }
    }

    private static PlayFormat parseFormat(String s) {
        if (s == null) return PlayFormat.DIVA;
        try {
            return PlayFormat.valueOf(s.trim().toUpperCase());
        } catch (Exception e) {
            return PlayFormat.DIVA;
        }
    }

    private static Room.StartingPlayer parseStartingPlayer(String s) {
        if (s == null) return Room.StartingPlayer.RANDOM;
        try {
            return Room.StartingPlayer.valueOf(s.trim().toUpperCase());
        } catch (Exception e) {
            return Room.StartingPlayer.RANDOM;
        }
    }

    // ==================== CardAbilities Parameter Captures ====================

    public static void captureDraw(GamePlayerRole role, int count) {
        if (count <= 0) return;
        PENDING_ABILITY_META.get().addLast("DRAW|" + roleIdStr(role) + "|" + count);
    }

    public static void captureZonePop(Object roleObj, CardLocation loc) {
        GamePlayerRole role = (roleObj instanceof GamePlayerRole) ? (GamePlayerRole) roleObj : null;
        PENDING_ABILITY_META.get().addLast("ZONE_POP|" + roleIdStr(role) + "|" + locStr(loc) + "|TOP|1");
    }

    private static int clampToZoneSize(int count, GamePlayerRole role, CardLocation loc) {
        if (count <= 0) return 0;
        try {
            if (role != null && loc != null) {
                Zone z = open.batoru.game.FieldData.getZoneByLocation(role, loc);
                if (z != null) {
                    int total = z.getTotalCards();
                    // WIXOSS rule: cards in REVEALED/LOOKED originating from DECK_MAIN still count as top of deck
                    // (e.g. ActionReveal last deck card followed by enerCharge(1) in Batch 2 G24 Yukime!)
                    if (loc == CardLocation.DECK_MAIN) {
                        Zone zr = open.batoru.game.FieldData.getZoneByLocation(role, CardLocation.REVEALED);
                        Zone zo = open.batoru.game.FieldData.getZoneByLocation(role, CardLocation.LOOKED);
                        if (zr != null) total += zr.getTotalCards();
                        if (zo != null) total += zo.getTotalCards();
                    }
                    return Math.min(count, total);
                }
            }
        } catch (Exception ignored) {}
        return count;
    }

    public static void captureTrashMulti(CardAbilities self, CardLocation loc, int count) {
        GamePlayerRole role = getOwnerSafe(self);
        int actual = clampToZoneSize(count, role, loc);
        for (int i = 0; i < actual; i++) {
            PENDING_ABILITY_META.get().addLast("ZONE_POP|" + roleIdStr(role) + "|" + locStr(loc) + "|TOP|1");
        }
    }

    public static void captureMillUntil(GamePlayerRole role) {
        // millDeckUntil loops calling ActionTrash(); mark sticky hint for current effect thread
        PENDING_ABILITY_META.get().addLast("MILL_UNTIL|" + roleIdStr(role) + "|D|TOP|1");
    }

    public static void captureLook(CardAbilities self, GamePlayerRole role, CardLocation loc, ZonePosition pos) {
        GamePlayerRole viewer = getOwnerSafe(self);
        PENDING_ABILITY_META.get().addLast("LOOK|" + roleIdStr(role) + "|" + locStr(loc) + "|" + posStr(pos) + "|" + roleIdStr(viewer));
    }

    public static void captureLookMulti(CardAbilities self, int count, GamePlayerRole role, CardLocation loc) {
        // Multi-card look(count, role[, loc]) has `role` look at their own deck (e.g. WX26-P1-051 Aiyai Ribbit, Bang Big Bang).
        GamePlayerRole viewer = (role != null) ? role : getOwnerSafe(self);
        int actual = clampToZoneSize(count, role, loc);
        for (int i = 0; i < actual; i++) {
            PENDING_ABILITY_META.get().addLast("LOOK|" + roleIdStr(role) + "|" + locStr(loc) + "|TOP|" + roleIdStr(viewer));
        }
    }

    public static void captureReveal(GamePlayerRole role, CardLocation loc, ZonePosition pos) {
        PENDING_ABILITY_META.get().addLast("REVEAL|" + roleIdStr(role) + "|" + locStr(loc) + "|" + posStr(pos));
    }

    public static void captureRevealMulti(int count, GamePlayerRole role, CardLocation loc) {
        int actual = clampToZoneSize(count, role, loc);
        for (int i = 0; i < actual; i++) {
            PENDING_ABILITY_META.get().addLast("REVEAL|" + roleIdStr(role) + "|" + locStr(loc) + "|TOP");
        }
    }

    public static void captureEnerCharge(GamePlayerRole role, int count) {
        int actual = clampToZoneSize(count, role, CardLocation.DECK_MAIN);
        for (int i = 0; i < actual; i++) {
            PENDING_ABILITY_META.get().addLast("ENER_CHARGE|" + roleIdStr(role) + "|D|TOP|1");
        }
    }

    public static void captureCheckZone(GamePlayerRole role, CardLocation loc, ZonePosition pos) {
        PENDING_ABILITY_META.get().addLast("CHECK_ZONE|" + roleIdStr(role) + "|" + locStr(loc) + "|" + posStr(pos));
    }

    public static void captureShuffleLifeCloth(CardAbilities self) {
        GamePlayerRole owner = getOwnerSafe(self);
        sendMeta("SHUFFLE_LC|" + roleIdStr(owner));
    }

    private static GamePlayerRole getOwnerSafe(CardAbilities self) {
        if (self == null) return null;
        try {
            CardIndex ci = self.getCardIndex();
            if (ci != null) return ci.getCurrentOwnerSafe();
        } catch (Exception ignored) {}
        return null;
    }

    // ==================== ActionQueue & GameAction Hooks ====================

    public static void onActionQueued(int orderId, GameAction<?> action) {
        if (action == null || !OfflineConfig.isOfflineEnabled()) return;
        String simple = action.getClass().getSimpleName();

        // 1. Track ActionRefresh -> inform server to move Trash -> Deck and tag the paired Refresh Penalty ActionTrash()!
        if ("ActionRefresh".equals(simple)) {
            try {
                Field fRole = action.getClass().getDeclaredField("rolePlayer");
                fRole.setAccessible(true);
                GamePlayerRole r = (GamePlayerRole) fRole.get(action);
                if (r != null) {
                    lastRefreshOrderId = orderId;
                    lastRefreshRoleId = r.getId();
                    sendMeta("REFRESH|" + orderId + "|" + r.getId());
                }
            } catch (Exception ignored) {}
        }

        // 1b. Track ActionAddToLifeCloth (deck -> Life Cloth heal without RQ or known cid!)
        if ("ActionAddToLifeCloth".equals(simple)) {
            try {
                CardIndex ci = extractCardIndex(action);
                Field fNum = action.getClass().getDeclaredField("numToAdd");
                fNum.setAccessible(true);
                int numToAdd = fNum.getInt(action);
                if (ci == null && numToAdd > 0) {
                    Field fRole = action.getClass().getDeclaredField("rolePlayer");
                    fRole.setAccessible(true);
                    GamePlayerRole r = (GamePlayerRole) fRole.get(action);
                    Field fPos = action.getClass().getDeclaredField("position");
                    fPos.setAccessible(true);
                    Object pos = fPos.get(action);
                    if (r != null) {
                        int actual = clampToZoneSize(numToAdd, r, CardLocation.DECK_MAIN);
                        if (actual > 0) {
                            sendMeta("ADD_LC|" + orderId + "|" + r.getId() + "|" + actual + "|" + (pos != null ? pos.toString() : "TOP"));
                        }
                    }
                }
            } catch (Exception ignored) {}
        }

        ConcurrentLinkedDeque<String> q = PENDING_ABILITY_META.get();
        if (!q.isEmpty()) {
            if (isMetaConsumerAction(simple)) {
                String hint = q.peekFirst();
                if (hint != null && hint.startsWith("MILL_UNTIL|") && "ActionTrash".equals(simple)) {
                    // Keep MILL_UNTIL active until another non-trash action clears or loop ends
                    ACTION_META_MAP.put(action, "ZONE_POP" + hint.substring("MILL_UNTIL".length()));
                } else {
                    String popped = q.pollFirst();
                    if (popped != null) {
                        ACTION_META_MAP.put(action, popped);
                    }
                }
            } else if ("ActionEffectProcessComplete".equals(simple)) {
                q.clear();
            } else if (!"ActionEmpty".equals(simple)) {
                // If a MILL_UNTIL was left over and a different action is queued, drop it
                if (q.peekFirst() != null && q.peekFirst().startsWith("MILL_UNTIL|")) {
                    q.pollFirst();
                }
            }
        }

        // 2. Refresh Penalty: RuleProcessing.callDefaultRefreshBehavior queues a no-arg ActionTrash()
        //    immediately after ActionRefresh + ActionShuffleDeck to trash the top Life Cloth!
        if ("ActionTrash".equals(simple) && !ACTION_META_MAP.containsKey(action)) {
            CardIndex ci = extractCardIndex(action);
            if (ci == null && lastRefreshRoleId >= 0
                    && orderId > lastRefreshOrderId && orderId <= lastRefreshOrderId + 4) {
                ACTION_META_MAP.put(action, "ZONE_POP|" + lastRefreshRoleId + "|LC|TOP|1");
                lastRefreshOrderId = -1;
                lastRefreshRoleId = -1;
            }
        }

        // 3. Hidden-zone known-card sync: when one side queues an action with a known CardIndex from a
        //    hidden/private zone (O/H/DL/LC/D, or face-down under LRIG/SIGNI: L/LL/LR/SL/SC/SR), that side
        //    will NOT call requestData(), whereas the opponent (holding dummy id=0) WILL call requestData()!
        //    Sending CARD_HINT lets GameSession immediately resolve the opponent's RQ with the exact card id!
        //    IMPORTANT: Never emit CARD_HINT for ActionManual* / ActionEffectManual* / ActionGrow
        //    (ActionManualGrow holds cardIndexNextLRIG in DL, which would prematurely resolve opponent's ActionGrow without paid Ener!).
        if (orderId > 0 && !simple.startsWith("ActionManual") && !simple.startsWith("ActionEffectManual")
                && !"ActionGrow".equals(simple)) {
            // 3a. Multi-card ActionDiscard holds its cards in List<CardIndex> listCards (not cardIndex),
            //     e.g. immediately after ActionManualChoiceHand (SELCH) / ActionPlayerChoiceCard!
            if ("ActionDiscard".equals(simple)) {
                List<CardIndex> list = extractCardIndexList(action);
                if (list != null && !list.isEmpty()) {
                    boolean allKnown = true;
                    boolean anyHidden = false;
                    StringBuilder sb = new StringBuilder("CARD_HINT_LIST|").append(orderId);
                    for (CardIndex item : list) {
                        if (item == null || item.getId() == 0) {
                            allKnown = false;
                            break;
                        }
                        String loc = locStr(item.getLocation());
                        if ("O".equals(loc) || "H".equals(loc) || "DL".equals(loc) || "LC".equals(loc) || "D".equals(loc)) {
                            anyHidden = true;
                        }
                        String img = item.getImageSet() != null ? item.getImageSet() : "";
                        sb.append('|').append(item.getId()).append('~').append(loc)
                                .append('~').append(roleIdStr(item.getCurrentOwnerSafe()))
                                .append('~').append(img);
                    }
                    if (allKnown && anyHidden) {
                        sendMeta(sb.toString());
                    }
                }
            }
            CardIndex ci = extractCardIndex(action);
            if (ci != null && ci.getId() != 0) {
                String loc = locStr(ci.getLocation());
                if ("O".equals(loc) || "H".equals(loc) || "DL".equals(loc) || "LC".equals(loc) || "D".equals(loc)
                        || "L".equals(loc) || "LL".equals(loc) || "LR".equals(loc)
                        || "SL".equals(loc) || "SC".equals(loc) || "SR".equals(loc)) {
                    String img = ci.getImageSet();
                    sendMeta("CARD_HINT|" + orderId + "|" + ci.getId() + "|" + loc + "|" + roleIdStr(ci.getCurrentOwnerSafe())
                            + (img != null && !img.isEmpty() ? ("|" + img) : ""));
                }
            }
        }
    }

    private static boolean isMetaConsumerAction(String simpleName) {
        switch (simpleName) {
            case "ActionDraw":
            case "ActionTrash":
            case "ActionLook":
            case "ActionReveal":
            case "ActionAddToHand":
            case "ActionEnerCharge":
            case "ActionPutInEner":
            case "ActionPutInCheckZone":
                return true;
            default:
                return false;
        }
    }

    public static void onBeforeRequestData(GameAction<?> action, int minArgs) {
        if (action == null || !OfflineConfig.isOfflineEnabled()) return;
        if (!SENT_ACTIONS.add(action)) return;

        int orderId = action.getOrderId();
        if (action.isChildAction() && Game.getCurrentGame() != null) {
            orderId = Game.getCurrentGame().getActionQueue().getLastOrder();
        }

        String simple = action.getClass().getSimpleName();
        StringBuilder sb = new StringBuilder();
        sb.append("ACT|").append(orderId).append("|").append(simple);

        // Append turn player / turn count context
        Game g = Game.getCurrentGame();
        int turnPlayerId = -1;
        int turnCount = 0;
        if (g != null && g.getGameRules() != null) {
            try {
                GameRules rules = g.getGameRules();
                Field fTurnPlayer = GameRules.class.getDeclaredField("roleTurnPlayer");
                fTurnPlayer.setAccessible(true);
                GamePlayerRole tp = (GamePlayerRole) fTurnPlayer.get(rules);
                turnPlayerId = (tp == null) ? -1 : tp.getId();

                Field fTurnCount = GameRules.class.getDeclaredField("turnCount");
                fTurnCount.setAccessible(true);
                turnCount = fTurnCount.getInt(rules);
            } catch (Exception ignored) {}
        }
        sb.append("|tp=").append(turnPlayerId).append("|tc=").append(turnCount);

        // Append captured CardAbilities hint if present
        String hint = ACTION_META_MAP.remove(action);
        if (hint != null) {
            sb.append("|hint=").append(hint.replace('|', ';'));
        }

        // Append action-specific fields via reflection
        try {
            if ("ActionCrush".equals(simple)) {
                Field fRole = action.getClass().getDeclaredField("rolePlayer");
                fRole.setAccessible(true);
                GamePlayerRole r = (GamePlayerRole) fRole.get(action);
                sb.append("|role=").append(roleIdStr(r));
            } else if ("ActionRequestInfoPrivateCard".equals(simple)) {
                Field fCard = action.getClass().getDeclaredField("card3D");
                fCard.setAccessible(true);
                Card3D c3d = (Card3D) fCard.get(action);
                if (c3d != null && c3d.getCardIndex() != null) {
                    CardIndex ci = c3d.getCardIndex();
                    sb.append("|cid=").append(ci.getId())
                      .append("|loc=").append(locStr(ci.getLocation()))
                      .append("|owner=").append(roleIdStr(ci.getCurrentOwnerSafe()));
                    Zone z = ci.getZoneByLocation();
                    if (z != null) {
                        int idx = z.getZoneCardList().indexOf(c3d);
                        sb.append("|zidx=").append(idx).append("|zsize=").append(z.getTotalCards());
                    }
                }
            } else if ("ActionGameEnd".equals(simple)) {
                Field fWin = action.getClass().getDeclaredField("rolePlayerWinner");
                fWin.setAccessible(true);
                GamePlayerRole w = (GamePlayerRole) fWin.get(action);
                sb.append("|winner=").append(roleIdStr(w));
            } else {
                // Check for cardIndex field in action or superclass (CardGameAction / TransientCardGameAction)
                CardIndex ci = extractCardIndex(action);
                if (ci != null) {
                    sb.append("|cid=").append(ci.getId())
                      .append("|loc=").append(locStr(ci.getLocation()))
                      .append("|owner=").append(roleIdStr(ci.getCurrentOwnerSafe()));
                }
            }
        } catch (Exception ignored) {}

        sendMeta(sb.toString());
    }

    private static CardIndex extractCardIndex(Object action) {
        Class<?> cls = action.getClass();
        while (cls != null && cls != Object.class) {
            for (String fieldName : new String[]{"cardIndex", "cardIndexNextLRIG"}) {
                try {
                    Field f = cls.getDeclaredField(fieldName);
                    f.setAccessible(true);
                    Object v = f.get(action);
                    if (v instanceof CardIndex) return (CardIndex) v;
                } catch (NoSuchFieldException ignored) {
                } catch (Exception ignored) {
                    break;
                }
            }
            cls = cls.getSuperclass();
        }
        return null;
    }

    private static List<CardIndex> extractCardIndexList(Object action) {
        if (action == null) return null;
        try {
            Field f = action.getClass().getDeclaredField("listCards");
            f.setAccessible(true);
            Object v = f.get(action);
            if (v instanceof List<?>) {
                List<CardIndex> out = new ArrayList<>();
                for (Object elem : (List<?>) v) {
                    if (elem instanceof CardIndex) {
                        out.add((CardIndex) elem);
                    }
                }
                return out;
            }
        } catch (Exception ignored) {}
        return null;
    }

    // ==================== Shuffle & Zone Sync Hooks ====================

    public static void onShuffleDeckDispatch(Object shuffleAction) {
        if (shuffleAction == null || !OfflineConfig.isOfflineEnabled()) return;
        try {
            Field fRole = shuffleAction.getClass().getDeclaredField("rolePlayer");
            fRole.setAccessible(true);
            GamePlayerRole r = (GamePlayerRole) fRole.get(shuffleAction);

            Field fOff = shuffleAction.getClass().getDeclaredField("rangeOffset");
            fOff.setAccessible(true);
            int rangeOffset = fOff.getInt(shuffleAction);

            Field fPos = shuffleAction.getClass().getDeclaredField("position");
            fPos.setAccessible(true);
            Object pos = fPos.get(shuffleAction);

            sendMeta("SHUFFLE_DECK|" + roleIdStr(r) + "|" + rangeOffset + "|" + (pos == null ? "TOP" : pos.toString()));
        } catch (Exception e) {
            System.err.println("[OfflineHooks] onShuffleDeckDispatch error: " + e);
        }
    }

    public static void onRequestInfoDeckDispatch(GameAction<?> action) {
        if (action == null || !OfflineConfig.isOfflineEnabled()) return;
        try {
            int orderId = action.getOrderId();
            Field fRole = action.getClass().getDeclaredField("rolePlayer");
            fRole.setAccessible(true);
            GamePlayerRole r = (GamePlayerRole) fRole.get(action);

            Field fNum = action.getClass().getDeclaredField("numToRequest");
            fNum.setAccessible(true);
            int num = fNum.getInt(action);

            Field fPos = action.getClass().getDeclaredField("position");
            fPos.setAccessible(true);
            Object pos = fPos.get(action);

            sendMeta("DINFO_REQ|" + orderId + "|" + roleIdStr(r) + "|" + num + "|" + (pos == null ? "TOP" : pos.toString()));
        } catch (Exception e) {
            System.err.println("[OfflineHooks] onRequestInfoDeckDispatch error: " + e);
        }
    }

    public static void onManualGrowDispatch(GameAction<?> action) {
        if (action == null || !OfflineConfig.isOfflineEnabled()) return;
        try {
            int orderId = action.getOrderId();
            Field fNext = action.getClass().getDeclaredField("cardIndexNextLRIG");
            fNext.setAccessible(true);
            CardIndex nextCi = (CardIndex) fNext.get(action);
            if (nextCi != null && nextCi.getId() != 0) {
                sendMeta("GROW_NEXT|" + orderId + "|" + nextCi.getId());
            }
        } catch (Exception e) {
            System.err.println("[OfflineHooks] onManualGrowDispatch error: " + e);
        }
    }

    public static void onActionAttachInit(GameAction<?> action, CardIndex target, CardLocation loc) {
        if (action == null || loc == null || !OfflineConfig.isOfflineEnabled()) return;
        GamePlayerRole owner = (target != null) ? target.getCurrentOwnerSafe() : null;
        ACTION_META_MAP.put(action, "ATTACH|" + roleIdStr(owner) + "|" + locStr(loc) + "|TOP");
    }

    public static void onActionCompleted(GameAction<?> action) {
        if (action == null || !OfflineConfig.isOfflineEnabled()) return;
        if (action.isCompleted()) return;
        int orderId = action.getOrderId();
        if (orderId <= 0) return;
        String simple = action.getClass().getSimpleName();
        if (simple.startsWith("ActionManual") || simple.startsWith("ActionEffectManual")) {
            sendMeta("MANUAL_DONE|" + orderId + "|" + simple);
        }
    }

    public static void onCardLocationChanging(CardIndex ci, CardLocation newLoc) {
        if (ci == null || newLoc == null || !OfflineConfig.isOfflineEnabled()) return;
        int id = ci.getId();
        if (id == 0) return;
        CardLocation oldLoc = ci.getLocation();
        if (oldLoc == newLoc) return;
        // Only send when location actually changes for a known card id (include imageSet for crafted/token cards!)
        String img = ci.getImageSet();
        sendMeta("MOVE|" + id + "|" + locStr(oldLoc) + "|" + locStr(newLoc)
                + (img != null && !img.isEmpty() ? ("|" + img) : ""));
    }

    private OfflineHooks() {}
}
