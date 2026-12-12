package offline.server;

import offline.common.PacketUtil;
import offline.common.PacketUtil.ParsedPacket;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Handles a 2-player offline match over UDP on port 42007 + portOffset,
 * plus sideband META packets on port 42099.
 */
public final class GameSession {

    public static final String HOST_KEY = "OFFLINE_HOST_KEY";
    public static final String GUEST_KEY = "OFFLINE_GUEST_KEY";

    private static final Set<String> FREE_ACTION_TOKENS = new HashSet<>(Arrays.asList(
            "PASS", "ENDCUT", "GROW", "RET", "SIGNI", "SPELL", "ACTLRIG", "ACT", "ATK"
    ));

    private static final Set<String> MANUAL_CHOICE_TOKENS = new HashSet<>(Arrays.asList(
            "SELC", "SELCH", "SELZ", "SELA", "PLCH", "PAY", "EXCEED", "SEARCH"
    ));

    private final int gamePort;
    private final int metaPort;
    private final AuthoritativeGameState state;

    private DatagramSocket gameSocket;
    private DatagramSocket metaSocket;
    private volatile boolean running = false;
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "OfflineGameSession-Retry");
        t.setDaemon(true);
        return t;
    });

    /** Endpoint address per role: [0]=HOST, [1]=GUEST. */
    private final InetSocketAddress[] clientAddrs = new InetSocketAddress[2];

    /** Idempotent response cache: key = role + ":" + respToken + ":" + orderId -> full wire packet. */
    private final Map<String, String> responseCache = new ConcurrentHashMap<>();

    /** Pending opponent pushes awaiting RRX ACK: key = targetRole + ":" + orderId -> PushEntry. */
    private final Map<String, PushEntry> pendingPushes = new ConcurrentHashMap<>();

    /** Metadata received from OfflineHooks per orderId. */
    private final Map<Integer, ActionMeta> actionMetas = new ConcurrentHashMap<>();
    private final Map<Integer, DinfoMeta> dinfoMetas = new ConcurrentHashMap<>();
    private final Map<Integer, Integer> growNextLrigIds = new ConcurrentHashMap<>();
    private final Map<Integer, CardHintMeta> cardHintMetas = new ConcurrentHashMap<>();
    private final Map<Integer, List<CardHintMeta>> cardHintListMetas = new ConcurrentHashMap<>();
    private final Map<Integer, Integer> refreshOrderToRole = new ConcurrentHashMap<>();
    private final Set<Integer> appliedAddLcOrders = Collections.synchronizedSet(new HashSet<>());

    /** Pending Order 1 (ActionOpenLRIG) RQ waiting for both players to connect. */
    private final Set<Integer> waitingOpenLrigRoles = Collections.synchronizedSet(new HashSet<>());

    /** Mulligan (Order 3) selections per role. */
    @SuppressWarnings("unchecked")
    private final List<Integer>[] mulliganPicks = new List[2];

    /** Paired manual choices: orderId -> ChoiceSubmission. */
    private final Map<Integer, ChoiceSubmission> submittedChoices = new ConcurrentHashMap<>();

    /** Waiting opponent RQ for paired manual actions: orderId -> WaitingRq. */
    private final Map<Integer, WaitingRq> waitingOpponentRqs = new ConcurrentHashMap<>();

    /**
     * Pending Assist LRIG grows initiated via ACTLRIG (where opponent expects a GROW push
     * once the choosing player finishes ActionManualGrow and sends PAY for the same orderId).
     */
    private final Map<Integer, AuthoritativeGameState.CardRecord> pendingAssistLrigGrows = new ConcurrentHashMap<>();

    /** Shared action results (e.g. Crush, Draw, Look, Reveal, Trash) keyed by orderId so both players see same card. */
    private final Map<Integer, ResolvedSharedResult> sharedResults = new ConcurrentHashMap<>();

    /** Deduplicate shuffle META notifications within short window. */
    private volatile long lastShuffleSeqTime = 0L;
    private volatile String lastShuffleKey = "";

    private static final class PushEntry {
        final int targetRole;
        final int orderId;
        final String wirePacket;
        int retriesLeft = 8;

        PushEntry(int targetRole, int orderId, String wirePacket) {
            this.targetRole = targetRole;
            this.orderId = orderId;
            this.wirePacket = wirePacket;
        }
    }

    private static final class ActionMeta {
        final int orderId;
        final String actionName;
        final int turnPlayerId;
        final int turnCount;
        final String hint;
        final int role;
        final int cid;
        final String loc;
        final int owner;
        final int zidx;
        final int zsize;
        final int winner;

        ActionMeta(int orderId, String actionName, int turnPlayerId, int turnCount,
                   String hint, int role, int cid, String loc, int owner, int zidx, int zsize, int winner) {
            this.orderId = orderId;
            this.actionName = actionName;
            this.turnPlayerId = turnPlayerId;
            this.turnCount = turnCount;
            this.hint = hint;
            this.role = role;
            this.cid = cid;
            this.loc = loc;
            this.owner = owner;
            this.zidx = zidx;
            this.zsize = zsize;
            this.winner = winner;
        }
    }

    private static final class DinfoMeta {
        final int roleId;
        final int numToRequest;
        final String position;
        List<AuthoritativeGameState.CardRecord> snapshot;

        DinfoMeta(int roleId, int numToRequest, String position) {
            this.roleId = roleId;
            this.numToRequest = numToRequest;
            this.position = position;
        }
    }

    private static final class CardHintMeta {
        final int cid;
        final String loc;
        final int owner;

        CardHintMeta(int cid, String loc, int owner) {
            this.cid = cid;
            this.loc = loc != null ? loc : "";
            this.owner = owner;
        }
    }

    private static final class ChoiceSubmission {
        final int chooserRole;
        final String token;
        final List<String> rawArgs; // args after keyHash and orderId
        final List<String> expandedArgs; // eagerly expanded hidden-zone tokens at submission time

        ChoiceSubmission(int chooserRole, String token, List<String> rawArgs, List<String> expandedArgs) {
            this.chooserRole = chooserRole;
            this.token = token;
            this.rawArgs = rawArgs;
            this.expandedArgs = expandedArgs;
        }
    }

    private static final class WaitingRq {
        final int requesterRole;
        final int orderId;
        final String actionName;

        WaitingRq(int requesterRole, int orderId, String actionName) {
            this.requesterRole = requesterRole;
            this.orderId = orderId;
            this.actionName = actionName;
        }
    }

    private static final class ResolvedSharedResult {
        final List<String> hostArgs;
        final List<String> guestArgs;

        ResolvedSharedResult(List<String> hostArgs, List<String> guestArgs) {
            this.hostArgs = hostArgs;
            this.guestArgs = guestArgs;
        }
    }

    public GameSession(int gamePort, int metaPort, AuthoritativeGameState state) {
        this.gamePort = gamePort;
        this.metaPort = metaPort;
        this.state = state;
    }

    public void start() throws Exception {
        this.gameSocket = new DatagramSocket(gamePort);
        this.running = true;

        if (metaPort > 0 && metaPort != gamePort) {
            this.metaSocket = new DatagramSocket(metaPort);
            Thread metaThread = new Thread(this::metaLoop, "OfflineServer-Meta");
            metaThread.setDaemon(true);
            metaThread.start();
        }

        Thread gameThread = new Thread(this::gameLoop, "OfflineServer-Game-" + gamePort);
        gameThread.setDaemon(true);
        gameThread.start();

        scheduler.scheduleAtFixedRate(this::retryPendingPushes, 400, 400, TimeUnit.MILLISECONDS);
        System.out.println("[GameSession] Listening on UDP gamePort=" + gamePort
                + (metaPort > 0 && metaPort != gamePort ? (", metaPort=" + metaPort) : " (unified META+Game FIFO)"));
    }

    public void stop() {
        running = false;
        scheduler.shutdownNow();
        if (gameSocket != null) gameSocket.close();
        if (metaSocket != null) metaSocket.close();
    }

    private void metaLoop() {
        byte[] buf = new byte[4096];
        while (running) {
            try {
                DatagramPacket dp = new DatagramPacket(buf, buf.length);
                metaSocket.receive(dp);
                String raw = new String(dp.getData(), 0, dp.getLength(), StandardCharsets.UTF_8);
                ParsedPacket pp = PacketUtil.parse(raw);
                if (pp != null && "META".equals(pp.token)) {
                    handleMetaPacket(pp);
                }
            } catch (Exception e) {
                if (running) System.err.println("[GameSession] Meta error: " + e);
            }
        }
    }

    private void gameLoop() {
        byte[] buf = new byte[4096];
        while (running) {
            try {
                DatagramPacket dp = new DatagramPacket(buf, buf.length);
                gameSocket.receive(dp);
                String raw = new String(dp.getData(), 0, dp.getLength(), StandardCharsets.UTF_8);
                InetSocketAddress sender = new InetSocketAddress(dp.getAddress(), dp.getPort());
                ParsedPacket pp = PacketUtil.parse(raw);
                if (pp != null) {
                    handleGamePacket(pp, sender);
                }
            } catch (Exception e) {
                if (running) System.err.println("[GameSession] Game loop error: " + e);
            }
        }
    }

    // ==================== META Handling ====================

    private synchronized void handleMetaPacket(ParsedPacket pp) {
        if (pp.argCount() < 2) return;
        String key = pp.arg(0);
        int senderRole = resolveRoleByKey(key);
        String kind = pp.arg(1);

        if ("ACT".equals(kind) && pp.argCount() >= 4) {
            int orderId = parseIntSafe(pp.arg(2), -1);
            String actionName = pp.arg(3);
            int tp = -1, tc = 0, role = -1, cid = 0, owner = -1, zidx = -1, zsize = 0, winner = -1;
            String hint = null, loc = "";
            for (int i = 4; i < pp.argCount(); i++) {
                String kv = pp.arg(i);
                int eq = kv.indexOf('=');
                if (eq <= 0) continue;
                String k = kv.substring(0, eq);
                String v = kv.substring(eq + 1);
                switch (k) {
                    case "tp": tp = parseIntSafe(v, -1); break;
                    case "tc": tc = parseIntSafe(v, 0); break;
                    case "hint": hint = v; break;
                    case "role": role = parseIntSafe(v, -1); break;
                    case "cid": cid = parseIntSafe(v, 0); break;
                    case "loc": loc = v; break;
                    case "owner": owner = parseIntSafe(v, -1); break;
                    case "zidx": zidx = parseIntSafe(v, -1); break;
                    case "zsize": zsize = parseIntSafe(v, 0); break;
                    case "winner": winner = parseIntSafe(v, -1); break;
                }
            }
            ActionMeta incoming = new ActionMeta(orderId, actionName, tp, tc, hint, role, cid, loc, owner, zidx, zsize, winner);
            // Prefer metadata that has a hint or explicit fields (or first received)
            actionMetas.merge(orderId, incoming, (oldVal, newVal) -> {
                if (oldVal.hint == null && newVal.hint != null) return newVal;
                if (oldVal.cid == 0 && newVal.cid != 0) return newVal;
                return oldVal;
            });
        } else if ("DINFO_REQ".equals(kind) && pp.argCount() >= 6) {
            int orderId = parseIntSafe(pp.arg(2), -1);
            int roleId = parseIntSafe(pp.arg(3), 0);
            int num = parseIntSafe(pp.arg(4), 0);
            String pos = pp.arg(5);
            dinfoMetas.putIfAbsent(orderId, new DinfoMeta(roleId, num, pos));
        } else if ("GROW_NEXT".equals(kind) && pp.argCount() >= 4) {
            int orderId = parseIntSafe(pp.arg(2), -1);
            int nextId = parseIntSafe(pp.arg(3), 0);
            if (orderId >= 0 && nextId != 0) {
                growNextLrigIds.put(orderId, nextId);
            }
        } else if ("MANUAL_DONE".equals(kind) && pp.argCount() >= 4) {
            int orderId = parseIntSafe(pp.arg(2), -1);
            if (orderId > 0 && senderRole >= 0) {
                handleManualCompletedWithoutPacket(senderRole, orderId);
            }
        } else if ("SHUFFLE_DECK".equals(kind) && pp.argCount() >= 5) {
            // Both clients execute ActionShuffleDeck.dispatch -> deduplicate by HOST or time window
            if (senderRole == AuthoritativeGameState.ROLE_HOST || clientAddrs[AuthoritativeGameState.ROLE_HOST] == null) {
                String skey = pp.arg(2) + "|" + pp.arg(3) + "|" + pp.arg(4);
                long now = System.currentTimeMillis();
                if (!skey.equals(lastShuffleKey) || (now - lastShuffleSeqTime) > 100) {
                    lastShuffleKey = skey;
                    lastShuffleSeqTime = now;
                    state.shuffleMainDeck(parseIntSafe(pp.arg(2), 0), parseIntSafe(pp.arg(3), 0), pp.arg(4));
                }
            }
        } else if ("SHUFFLE_LC".equals(kind) && pp.argCount() >= 3) {
            if (senderRole == AuthoritativeGameState.ROLE_HOST || clientAddrs[AuthoritativeGameState.ROLE_HOST] == null) {
                state.shuffleLifeCloth(parseIntSafe(pp.arg(2), 0));
            }
        } else if ("REFRESH".equals(kind) && pp.argCount() >= 4) {
            int orderId = parseIntSafe(pp.arg(2), -1);
            int refreshRole = parseIntSafe(pp.arg(3), -1);
            if (orderId > 0 && refreshRole >= 0 && refreshOrderToRole.putIfAbsent(orderId, refreshRole) == null) {
                int moved = state.refreshDeckFromTrash(refreshRole);
                System.out.println("[GameSession] Refresh at order=" + orderId + " for role=" + refreshRole
                        + " (restored " + moved + " cards from Trash to Main Deck)");
            }
        } else if ("ADD_LC".equals(kind) && pp.argCount() >= 6) {
            int orderId = parseIntSafe(pp.arg(2), -1);
            int targetRole = parseIntSafe(pp.arg(3), -1);
            int count = parseIntSafe(pp.arg(4), 0);
            boolean fromTop = !"BOTTOM".equalsIgnoreCase(pp.arg(5));
            if (orderId > 0 && targetRole >= 0 && count > 0 && appliedAddLcOrders.add(orderId)) {
                state.addDeckCardsToLifeCloth(targetRole, count, fromTop);
            }
        } else if ("CARD_HINT".equals(kind) && pp.argCount() >= 6) {
            int orderId = parseIntSafe(pp.arg(2), -1);
            int cid = parseIntSafe(pp.arg(3), 0);
            String loc = pp.arg(4);
            int owner = parseIntSafe(pp.arg(5), -1);
            String img = pp.argCount() >= 7 ? pp.arg(6) : null;
            if (orderId > 0 && cid != 0) {
                if (img != null && !img.isEmpty()) {
                    state.registerKnownCardIfMissing(cid, owner, img, loc);
                }
                cardHintMetas.putIfAbsent(orderId, new CardHintMeta(cid, loc, owner));
                tryWakeupWaitingRqFromCardHint(orderId);
            }
        } else if ("CARD_HINT_LIST".equals(kind) && pp.argCount() >= 4) {
            int orderId = parseIntSafe(pp.arg(2), -1);
            if (orderId > 0) {
                List<CardHintMeta> hints = new ArrayList<>();
                for (int i = 3; i < pp.argCount(); i++) {
                    String item = pp.arg(i);
                    if (item == null || item.isEmpty()) continue;
                    String[] parts = item.split("~", -1);
                    if (parts.length < 3) continue;
                    int cid = parseIntSafe(parts[0], 0);
                    String loc = parts[1];
                    int owner = parseIntSafe(parts[2], -1);
                    String img = parts.length >= 4 ? parts[3] : null;
                    if (cid != 0) {
                        if (img != null && !img.isEmpty()) {
                            state.registerKnownCardIfMissing(cid, owner, img, loc);
                        }
                        hints.add(new CardHintMeta(cid, loc, owner));
                    }
                }
                if (!hints.isEmpty()) {
                    cardHintListMetas.putIfAbsent(orderId, hints);
                    tryWakeupWaitingRqFromCardHint(orderId);
                }
            }
        } else if ("MOVE".equals(kind) && pp.argCount() >= 5) {
            int cid = parseIntSafe(pp.arg(2), 0);
            String oldLoc = pp.arg(3);
            String newLoc = pp.arg(4);
            String img = pp.argCount() >= 6 ? pp.arg(5) : null;
            // Sync authoritative zone list ONLY when the card's owner reports zone change
            // (never let the opponent's recycled/stale dummy Card3D overwrite the owner's hidden zone!).
            if (cid != 0) {
                int cardOwner = (cid > 0) ? AuthoritativeGameState.ROLE_HOST : AuthoritativeGameState.ROLE_GUEST;
                if (senderRole == cardOwner || clientAddrs[cardOwner] == null) {
                    state.syncCardLocation(cid, oldLoc, newLoc, img);
                }
            }
        }
    }

    /**
     * If opponent already sent RQ for this orderId (e.g. ActionPutInEner from LOOKED, under-LRIG ActionReveal,
     * or post-SELCH multi-card ActionDiscard), resolve immediately once CARD_HINT / CARD_HINT_LIST arrives!
     * NEVER resolves paired manual choice actions like ActionGrow / ActionEnerPay (they must wait for PAY/SELC).
     */
    private void tryWakeupWaitingRqFromCardHint(int orderId) {
        WaitingRq waiting = waitingOpponentRqs.get(orderId);
        if (waiting != null && canResolveViaCardHint(waiting.actionName)) {
            waitingOpponentRqs.remove(orderId);
            ActionMeta meta = actionMetas.get(orderId);
            ResolvedSharedResult resolved = resolveAuthoritativeAction(orderId, waiting.actionName, waiting.requesterRole, meta);
            if (resolved != null) {
                sharedResults.put(orderId, resolved);
                List<String> args = (waiting.requesterRole == AuthoritativeGameState.ROLE_HOST)
                        ? resolved.hostArgs : resolved.guestArgs;
                sendCached(waiting.requesterRole, "RQX", orderId, args);
            } else {
                waitingOpponentRqs.put(orderId, waiting);
            }
        }
    }

    // ==================== Game UDP Packet Handling ====================

    private synchronized void handleGamePacket(ParsedPacket pp, InetSocketAddress sender) {
        String token = pp.token;
        if (pp.argCount() < 1) return;

        // 0. Unified META packets sent on gamePort (FIFO-ordered strictly before RQ!)
        if ("META".equals(token)) {
            handleMetaPacket(pp);
            return;
        }

        String key = pp.arg(0);
        int role = resolveRoleByKey(key);
        if (role < 0) {
            System.err.println("[GameSession] Unknown keyHash in packet: " + pp);
            return;
        }
        clientAddrs[role] = sender;

        // 1. Connect: C -> CX
        if ("C".equals(token)) {
            sendWire(role, PacketUtil.buildPacket("CX", "!1"));
            System.out.println("[GameSession] Player connected: role=" + role + " from " + sender);
            // If both players are now connected and someone was waiting for Order 1 (ActionOpenLRIG), fulfill!
            if (bothConnected() && !waitingOpenLrigRoles.isEmpty()) {
                for (int r : new ArrayList<>(waitingOpenLrigRoles)) {
                    fulfillOpenLRIG(r);
                }
                waitingOpenLrigRoles.clear();
            }
            return;
        }

        // 2. Heartbeat: 0 -> 0X
        if ("0".equals(token)) {
            String ts = pp.argCount() >= 2 ? pp.arg(1) : String.valueOf(System.currentTimeMillis());
            sendWire(role, PacketUtil.buildPacketArgs("0X", ts));
            return;
        }

        // 3. Receive ACK: RRX
        if ("RRX".equals(token)) {
            if (pp.argCount() >= 2) {
                int ackOrder = parseIntSafe(pp.arg(1), -1);
                pendingPushes.remove(role + ":" + ackOrder);
            }
            return;
        }

        // 4. Surrender: GG -> OverlayGameControls expects GGX with arg[0] = "!1", arg[1] = replayData ("0")
        if ("GG".equals(token)) {
            sendCached(role, "GGX", 0, Arrays.asList("!1", "0"));
            int opp = 1 - role;
            pushToOpponent(opp, 0, "GG", Arrays.asList("0", "1", "1"));
            return;
        }

        // 5. Deck info chunks: RQDINFO -> DINFO
        if ("RQDINFO".equals(token)) {
            int orderId = parseIntSafe(pp.arg(1), -1);
            int chunkIdx = pp.argCount() >= 3 ? parseIntSafe(pp.arg(2), 0) : 0;
            handleRqDinfo(role, orderId, chunkIdx);
            return;
        }

        // 6. Action data request: RQ -> RQX
        if ("RQ".equals(token)) {
            int orderId = parseIntSafe(pp.arg(1), -1);
            String actionName = pp.argCount() >= 3 ? pp.arg(2) : "";
            handleRq(role, orderId, actionName);
            return;
        }

        // 7. Manual choices: SELC, SELZ, SELA, PLCH, PAY, EXCEED, SEARCH
        if (MANUAL_CHOICE_TOKENS.contains(token)) {
            int orderId = parseIntSafe(pp.arg(1), -1);
            List<String> payload = extractTailArgs(pp, 2);
            handleManualChoice(role, token, orderId, payload);
            return;
        }

        // 8. Free-action initiation: PASS, ENDCUT, GROW, RET, SIGNI, SPELL, ACTLRIG, ACT, ATK
        if (FREE_ACTION_TOKENS.contains(token)) {
            int orderId = parseIntSafe(pp.arg(1), -1);
            List<String> payload = extractTailArgs(pp, 2);
            handleFreeAction(role, token, orderId, payload);
            return;
        }

        System.out.println("[GameSession] Unhandled token: " + pp);
    }

    // ==================== Opening & RQ Resolution ====================

    private void fulfillOpenLRIG(int role) {
        String cacheKey = role + ":RQX:1";
        String wire = responseCache.computeIfAbsent(cacheKey, k ->
                PacketUtil.buildPacketList("RQX", state.buildOpenLRIGArgs(role)));
        sendWire(role, wire);
    }

    private void handleRq(int role, int orderId, String actionName) {
        String cacheKey = role + ":RQX:" + orderId;
        String cached = responseCache.get(cacheKey);
        if (cached != null) {
            sendWire(role, cached);
            return;
        }

        // Order 1: ActionOpenLRIG
        if (orderId == 1 || "ActionOpenLRIG".equals(actionName)) {
            if (!bothConnected()) {
                waitingOpenLrigRoles.add(role);
                return;
            }
            fulfillOpenLRIG(role);
            return;
        }

        // Order 2: ActionOpenHand
        if (orderId == 2 || "ActionOpenHand".equals(actionName)) {
            sendCached(role, "RQX", orderId, state.buildOpenHandArgs(role));
            return;
        }

        // ActionGameEnd
        if ("ActionGameEnd".equals(actionName)) {
            ActionMeta endMeta = actionMetas.get(orderId);
            int winRole = (endMeta != null) ? endMeta.winner : -1;
            System.out.println("[GameSession] Game ended at order=" + orderId + " winnerRole=" + winRole + " (reportedBy=" + role + ")");
            sendCached(role, "RQX", orderId, Arrays.asList(String.valueOf(orderId), "!1"));
            return;
        }

        // Check if this RQ is waiting on a paired Manual Choice submitted by the opponent (same orderId)
        ChoiceSubmission sub = submittedChoices.get(orderId);
        if (sub != null && sub.chooserRole != role) {
            resolveWaitingRqFromChoice(role, orderId, actionName, sub);
            return;
        }

        // If this is a paired non-choosing action and opponent hasn't submitted yet -> check if BOTH players sent RQ!
        if (isPairedChoiceAction(actionName)) {
            ActionMeta meta = actionMetas.get(orderId);
            boolean hasDeckHint = (meta != null && meta.hint != null);
            boolean hasAllowedCardHint = canResolveViaCardHint(actionName)
                    && (cardHintMetas.containsKey(orderId) || cardHintListMetas.containsKey(orderId));
            if (!hasDeckHint && !hasAllowedCardHint && !isUnpairedDeckAction(actionName, meta)) {
                WaitingRq prevWait = waitingOpponentRqs.get(orderId);
                // Special case: Turn 1 automatic 0-cost Grow -> BOTH turn player and opponent send RQ for ActionGrow!
                if ("ActionGrow".equals(actionName) && prevWait != null && prevWait.requesterRole != role) {
                    waitingOpponentRqs.remove(orderId);
                    resolveAutoLevel1Grow(orderId, meta);
                    return;
                }
                // Safety fallback: if BOTH players send RQ for ActionEnerCharge (never happens in manual Ener Phase
                // where the turn player sends SELC), resolve as an effect-driven deck Ener Charge!
                if ("ActionEnerCharge".equals(actionName) && prevWait != null && prevWait.requesterRole != role) {
                    waitingOpponentRqs.remove(orderId);
                    int chargeRole = (meta != null && meta.role >= 0) ? meta.role
                            : (meta != null && meta.turnPlayerId >= 0 ? meta.turnPlayerId : state.getStartingPlayerRole());
                    AuthoritativeGameState.PoppedCard pc = state.popCardWithSource(chargeRole, "D", true);
                    String tok;
                    if (pc == null || pc.card == null) {
                        tok = "0";
                    } else if ("R".equals(pc.sourceZone)) {
                        tok = String.valueOf(pc.card.id);
                    } else {
                        tok = pc.card.fullToken(pc.sourceZone);
                    }
                    if (pc != null && pc.card != null) {
                        pc.card.zone = "E";
                        pc.card.originZone = "E";
                        pc.card.revealedToOpponentInZone = null;
                    }
                    List<String> bothArgs = Arrays.asList(String.valueOf(orderId), tok);
                    sharedResults.put(orderId, new ResolvedSharedResult(bothArgs, bothArgs));
                    sendCached(0, "RQX", orderId, bothArgs);
                    sendCached(1, "RQX", orderId, bothArgs);
                    return;
                }
                waitingOpponentRqs.put(orderId, new WaitingRq(role, orderId, actionName));
                return;
            }
        }

        // Check if already resolved as a shared authoritative action (Draw, Crush, Look, Reveal, Mill, etc.)
        ResolvedSharedResult existing = sharedResults.get(orderId);
        if (existing != null) {
            List<String> args = (role == AuthoritativeGameState.ROLE_HOST) ? existing.hostArgs : existing.guestArgs;
            sendCached(role, "RQX", orderId, args);
            return;
        }

        // Resolve authoritative hidden-zone action using captured ActionMeta
        ActionMeta meta = actionMetas.get(orderId);
        ResolvedSharedResult resolved = resolveAuthoritativeAction(orderId, actionName, role, meta);
        if (resolved != null) {
            sharedResults.put(orderId, resolved);
            List<String> args = (role == AuthoritativeGameState.ROLE_HOST) ? resolved.hostArgs : resolved.guestArgs;
            sendCached(role, "RQX", orderId, args);
        } else {
            // Possibly a paired manual action whose chooser hasn't clicked yet (e.g. ActionEnerCharge during EnerPhase)
            waitingOpponentRqs.put(orderId, new WaitingRq(role, orderId, actionName));
        }
    }

    private void resolveAutoLevel1Grow(int orderId, ActionMeta meta) {
        int turnRole = (meta != null && meta.turnPlayerId >= 0) ? meta.turnPlayerId : state.getStartingPlayerRole();
        AuthoritativeGameState.CardRecord lv1 = state.findLevel1CenterLrig(turnRole);
        int oppRole = 1 - turnRole;
        if (lv1 == null) {
            List<String> empty = Arrays.asList(String.valueOf(orderId), "0");
            sendCached(turnRole, "RQX", orderId, empty);
            sendCached(oppRole, "RQX", orderId, empty);
            return;
        }
        String ownTok = String.valueOf(lv1.id);
        String oppTok = lv1.fullToken("DL");
        lv1.zone = "L";
        System.out.println("[GameSession] Auto Lv0->Lv1 Grow at order=" + orderId + " for role=" + turnRole + ": " + oppTok);
        sendCached(turnRole, "RQX", orderId, Arrays.asList(String.valueOf(orderId), ownTok));
        sendCached(oppRole, "RQX", orderId, Arrays.asList(String.valueOf(orderId), oppTok));
    }

    private boolean canResolveViaCardHint(String actionName) {
        return !isPairedChoiceAction(actionName) || "ActionDiscard".equals(actionName);
    }

    private boolean isPairedChoiceAction(String actionName) {
        switch (actionName) {
            case "ActionPlayerChoiceInteger":
            case "ActionPlayerChoiceString":
            case "ActionPlayerChoiceCard":
            case "ActionPlayerChoiceCardSearch":
            case "ActionPlayerChoiceZone":
            case "ActionEffectDecideLifeBurst":
            case "ActionEffectWaitReorder":
            case "ActionEnerPay":
            case "ActionGrow":
            case "ActionExceed":
            case "ActionDiscard":
            case "ActionEnerCharge":
                return true;
            default:
                return false;
        }
    }

    private boolean isUnpairedDeckAction(String actionName, ActionMeta meta) {
        if ("ActionEnerCharge".equals(actionName) && meta != null && meta.hint != null && meta.hint.startsWith("ENER_CHARGE;")) {
            return true;
        }
        return false;
    }

    private ResolvedSharedResult resolveAuthoritativeAction(int orderId, String actionName, int requesterRole, ActionMeta meta) {
        // 1. ActionDraw
        if ("ActionDraw".equals(actionName)) {
            int drawRole;
            int drawCount;
            if (meta != null && meta.hint != null && meta.hint.startsWith("DRAW;")) {
                String[] parts = meta.hint.split(";");
                drawRole = parseIntSafe(parts[1], meta.turnPlayerId >= 0 ? meta.turnPlayerId : state.getStartingPlayerRole());
                drawCount = parseIntSafe(parts[2], 1);
            } else {
                // Standard DrawPhase: Turn 1 draws 1 card, Turn 2+ draws 2 cards
                drawRole = (meta != null && meta.turnPlayerId >= 0) ? meta.turnPlayerId : state.getStartingPlayerRole();
                int tc = (meta != null) ? meta.turnCount : 1;
                drawCount = (tc <= 1) ? 1 : 2;
            }
            List<AuthoritativeGameState.CardRecord> drawn = state.drawCards(drawRole, drawCount);
            List<String> ownerArgs = new ArrayList<>();
            ownerArgs.add(String.valueOf(orderId));
            if (drawn.isEmpty()) {
                ownerArgs.add("0");
            } else {
                for (AuthoritativeGameState.CardRecord c : drawn) {
                    ownerArgs.add(c.shortToken());
                }
            }
            List<String> oppArgs = new ArrayList<>();
            oppArgs.add(String.valueOf(orderId));
            oppArgs.add("~" + drawn.size());
            oppArgs.add(String.valueOf(drawRole));

            return (drawRole == AuthoritativeGameState.ROLE_HOST)
                    ? new ResolvedSharedResult(ownerArgs, oppArgs)
                    : new ResolvedSharedResult(oppArgs, ownerArgs);
        }

        // 2. ActionCrush (Life Cloth top card -> revealed to BOTH players)
        if ("ActionCrush".equals(actionName)) {
            int crushRole = (meta != null && meta.role >= 0) ? meta.role : (1 - (meta != null && meta.turnPlayerId >= 0 ? meta.turnPlayerId : 0));
            AuthoritativeGameState.CardRecord c = state.popCard(crushRole, "LC", true);
            List<String> bothArgs = Arrays.asList(String.valueOf(orderId), c != null ? c.shortToken() : "0");
            if (c != null) c.zone = "C";
            return new ResolvedSharedResult(bothArgs, bothArgs);
        }

        // 3. ActionLook (top/bottom of deck or hidden zone -> visible to viewer, "0~<loc>" to opponent)
        if ("ActionLook".equals(actionName)) {
            int targetRole = (meta != null && meta.turnPlayerId >= 0) ? meta.turnPlayerId : 0;
            String loc = "D";
            boolean fromTop = true;
            int viewerRole = targetRole;
            if (meta != null && meta.hint != null && meta.hint.startsWith("LOOK;")) {
                String[] parts = meta.hint.split(";");
                if (parts.length >= 2) targetRole = parseIntSafe(parts[1], targetRole);
                if (parts.length >= 3 && !parts[2].isEmpty()) loc = parts[2];
                if (parts.length >= 4) fromTop = !"BOTTOM".equalsIgnoreCase(parts[3]);
                if (parts.length >= 5) viewerRole = parseIntSafe(parts[4], targetRole);
            }
            AuthoritativeGameState.CardRecord c = state.popCard(targetRole, loc, fromTop);
            if (c != null) {
                c.originZone = loc;
                c.zone = "O";
                c.revealedToOpponentInZone = null;
                state.getPlayer(targetRole).looked.add(c);
            }
            // IMPORTANT: When the target zone is empty (c == null, e.g. looking at 0 Life Cloth via
            // Remember//Memoria, Code: Heart), BOTH sides MUST receive "0" so CardIndex.getCardFromPacketData
            // returns Optional.empty() instead of throwing NPE on Optional.of(null) from "<role>~<loc>"!
            List<String> viewerArgs = Arrays.asList(String.valueOf(orderId), c != null ? c.fullToken(loc) : "0");
            List<String> hiddenArgs = Arrays.asList(String.valueOf(orderId), c != null ? (targetRole + "~" + loc) : "0");
            return (viewerRole == AuthoritativeGameState.ROLE_HOST)
                    ? new ResolvedSharedResult(viewerArgs, hiddenArgs)
                    : new ResolvedSharedResult(hiddenArgs, viewerArgs);
        }

        // 4. ActionReveal / ActionQuickReveal / ActionPutInCheckZone / ActionEnerCharge(deck) / ActionTrash(deck) / ActionPutInEner / ActionAddToHand / ActionAttach(deck)
        if (meta != null && meta.hint != null) {
            String[] parts = meta.hint.split(";");
            String hType = parts[0];
            if ("REVEAL".equals(hType) || "CHECK_ZONE".equals(hType) || "ENER_CHARGE".equals(hType)
                    || "ZONE_POP".equals(hType) || "ATTACH".equals(hType)) {
                int targetRole = parts.length >= 2 ? parseIntSafe(parts[1], meta.turnPlayerId >= 0 ? meta.turnPlayerId : 0) : 0;
                if (targetRole < 0) targetRole = (meta.turnPlayerId >= 0) ? meta.turnPlayerId : 0;
                String loc = parts.length >= 3 && !parts[2].isEmpty() ? parts[2] : "D";
                boolean fromTop = parts.length < 4 || !"BOTTOM".equalsIgnoreCase(parts[3]);

                AuthoritativeGameState.CardRecord c;
                String actualSourceLoc;
                if ("REVEAL".equals(hType)) {
                    c = state.popCard(targetRole, loc, fromTop);
                    actualSourceLoc = loc;
                } else {
                    // EnerCharge / ZonePop / CheckZone / Attach from "D" must take a card already in Reveal/Look from Deck first!
                    AuthoritativeGameState.PoppedCard pc = state.popCardWithSource(targetRole, loc, fromTop);
                    c = (pc != null) ? pc.card : null;
                    actualSourceLoc = (pc != null) ? pc.sourceZone : loc;
                }

                // If card was already publicly revealed in ZoneReveal ("R"), both clients have it in IndexRegistry -> send plain id!
                String tok;
                if (c == null) {
                    tok = "0";
                } else if ("R".equals(actualSourceLoc)) {
                    tok = String.valueOf(c.id);
                } else {
                    tok = c.fullToken(actualSourceLoc);
                }
                if (c != null) {
                    c.revealedToOpponentInZone = null;
                    if ("REVEAL".equals(hType)) {
                        c.originZone = actualSourceLoc;
                        c.zone = "R";
                        state.getPlayer(targetRole).revealed.add(c);
                    } else if ("ENER_CHARGE".equals(hType) || "ActionPutInEner".equals(actionName)) {
                        c.zone = "E";
                        c.originZone = "E";
                    } else if ("ActionTrash".equals(actionName)) {
                        c.zone = "T";
                        c.originZone = "T";
                    } else if ("ActionAddToHand".equals(actionName)) {
                        c.zone = "H";
                        c.originZone = "H";
                        state.getPlayer(targetRole).hand.add(c);
                    } else if ("CHECK_ZONE".equals(hType)) {
                        c.zone = "C";
                        c.originZone = "C";
                    } else if ("ATTACH".equals(hType)) {
                        c.zone = "SC";
                        c.originZone = "SC";
                    }
                }
                List<String> bothArgs = Arrays.asList(String.valueOf(orderId), tok);
                return new ResolvedSharedResult(bothArgs, bothArgs);
            }
        }

        // 5. ActionRequestInfoPrivateCard (or any card action with known cid/zone)
        if ("ActionRequestInfoPrivateCard".equals(actionName) && meta != null) {
            AuthoritativeGameState.CardRecord c = null;
            if (meta.cid != 0) {
                c = state.getCard(meta.cid);
            }
            if (c == null && meta.owner >= 0 && !meta.loc.isEmpty()) {
                int offset = (meta.zidx >= 0 && meta.zsize > 0) ? Math.max(0, meta.zsize - 1 - meta.zidx) : 0;
                c = state.peekCard(meta.owner, meta.loc, true, offset);
            }
            List<String> bothArgs = Arrays.asList(String.valueOf(orderId), c != null ? c.shortToken() : "0");
            return new ResolvedSharedResult(bothArgs, bothArgs);
        }

        // 6. Card action with known cardId in meta (e.g. ActionPutOnFieldSIGNI, ActionAddToHand, ActionTrash, ActionReveal, ActionExclude, ActionFlip, ActionAttach, ActionRetire)
        if (meta != null && meta.cid != 0) {
            AuthoritativeGameState.CardRecord c = state.getCard(meta.cid);
            if (c != null) {
                String tok = AuthoritativeGameState.isHiddenZone(c.zone) ? c.fullToken(c.zone) : c.shortToken();
                List<String> bothArgs = Arrays.asList(String.valueOf(orderId), tok);
                return new ResolvedSharedResult(bothArgs, bothArgs);
            }
        }

        // 7. Hidden-zone CARD_HINT / CARD_HINT_LIST reported by the player who knew the card id(s)
        //    (e.g. moving unrevealed LOOKED cards, under-LRIG ActionReveal, or post-SELCH ActionDiscard!)
        if (canResolveViaCardHint(actionName)) {
            List<CardHintMeta> hintList = cardHintListMetas.get(orderId);
            if (hintList != null && !hintList.isEmpty()) {
                List<String> bothArgs = new ArrayList<>();
                bothArgs.add(String.valueOf(orderId));
                for (CardHintMeta hm : hintList) {
                    AuthoritativeGameState.CardRecord c = state.getCard(hm.cid);
                    if (c != null) {
                        String srcLoc = !hm.loc.isEmpty() ? hm.loc : c.zone;
                        bothArgs.add(c.fullToken(srcLoc));
                    }
                }
                if (bothArgs.size() > 1) {
                    return new ResolvedSharedResult(bothArgs, bothArgs);
                }
            }
            CardHintMeta cardHint = cardHintMetas.get(orderId);
            if (cardHint != null && cardHint.cid != 0) {
                AuthoritativeGameState.CardRecord c = state.getCard(cardHint.cid);
                if (c != null) {
                    // If requester already holds a dummy CardIndex (meta.loc non-empty), assignCardFromShortPacketData uses shortToken;
                    // otherwise getCardFromPacketData needs fullToken with the original hidden zone label!
                    String tok = (meta != null && !meta.loc.isEmpty())
                            ? c.shortToken()
                            : c.fullToken(!cardHint.loc.isEmpty() ? cardHint.loc : c.zone);
                    List<String> bothArgs = Arrays.asList(String.valueOf(orderId), tok);
                    return new ResolvedSharedResult(bothArgs, bothArgs);
                }
            }
        }

        // 8. Refresh Penalty fallback: no-arg ActionTrash() queued right after ActionRefresh + ActionShuffleDeck
        if ("ActionTrash".equals(actionName) && (meta == null || (meta.hint == null && meta.cid == 0))) {
            Integer refreshRole = findPendingRefreshRoleForOrder(orderId);
            if (refreshRole != null) {
                AuthoritativeGameState.CardRecord lc = state.popCard(refreshRole, "LC", true);
                String tok = (lc != null) ? lc.fullToken("LC") : "0";
                if (lc != null) {
                    lc.zone = "T";
                    lc.originZone = "T";
                    lc.revealedToOpponentInZone = null;
                }
                List<String> bothArgs = Arrays.asList(String.valueOf(orderId), tok);
                return new ResolvedSharedResult(bothArgs, bothArgs);
            }
        }

        // 8b. Direct action on a face-down stack dummy CardIndex (cid=0, loc=LC or D, owner>=0),
        //     e.g. Hanare's Luminous OverrideAction replacing ActionCrush with new ActionTrash(lcCardIndex)!
        //     Because action.getCardIndex() != null, onDataReceived uses assignCardFromShortPacketData (shortToken).
        if (meta != null && meta.cid == 0 && meta.owner >= 0 && ("LC".equals(meta.loc) || "D".equals(meta.loc))
                && !isPairedChoiceAction(actionName)) {
            int offset = (meta.zidx >= 0 && meta.zsize > 0) ? Math.max(0, meta.zsize - 1 - meta.zidx) : 0;
            AuthoritativeGameState.CardRecord c = state.popCardAtOffset(meta.owner, meta.loc, true, offset);
            String tok = (c != null) ? c.shortToken() : "0";
            if (c != null) {
                c.revealedToOpponentInZone = null;
                if ("ActionTrash".equals(actionName)) {
                    c.zone = "T";
                    c.originZone = "T";
                } else if ("ActionPutInEner".equals(actionName) || "ActionEnerCharge".equals(actionName)) {
                    c.zone = "E";
                    c.originZone = "E";
                } else if ("ActionAddToHand".equals(actionName)) {
                    c.zone = "H";
                    c.originZone = "H";
                    state.getPlayer(meta.owner).hand.add(c);
                } else if ("ActionExclude".equals(actionName)) {
                    c.zone = "X";
                    c.originZone = "X";
                } else if ("ActionPutInCheckZone".equals(actionName)) {
                    c.zone = "C";
                    c.originZone = "C";
                } else if ("ActionReveal".equals(actionName)) {
                    c.originZone = meta.loc;
                    c.zone = "R";
                    state.getPlayer(meta.owner).revealed.add(c);
                }
            }
            List<String> bothArgs = Arrays.asList(String.valueOf(orderId), tok);
            return new ResolvedSharedResult(bothArgs, bothArgs);
        }

        return null;
    }

    private Integer findPendingRefreshRoleForOrder(int trashOrderId) {
        for (int delta = 1; delta <= 4; delta++) {
            Integer role = refreshOrderToRole.remove(trashOrderId - delta);
            if (role != null) return role;
        }
        return null;
    }

    // ==================== RQDINFO -> DINFO ====================

    private void handleRqDinfo(int role, int orderId, int chunkIdx) {
        DinfoMeta dm = dinfoMetas.get(orderId);
        int targetRole = (dm != null) ? dm.roleId : role;
        int num = (dm != null) ? dm.numToRequest : 0;
        boolean fromTop = (dm == null) || !"BOTTOM".equalsIgnoreCase(dm.position);

        if (dm != null && dm.snapshot == null) {
            dm.snapshot = state.peekDeckCards(targetRole, num, fromTop);
        }
        List<AuthoritativeGameState.CardRecord> cards = (dm != null && dm.snapshot != null)
                ? dm.snapshot
                : state.peekDeckCards(targetRole, num, fromTop);

        final int chunkSize = 8;
        int start = chunkIdx * chunkSize;
        List<String> args = new ArrayList<>();
        if (start >= cards.size()) {
            args.add("0");
        } else {
            int end = Math.min(start + chunkSize, cards.size());
            for (int i = start; i < end; i++) {
                args.add(cards.get(i).shortToken());
            }
        }
        sendWire(role, PacketUtil.buildPacketList("DINFO", args));
    }

    // ==================== Manual Choice Handling ====================

    private void handleManualChoice(int role, String token, int orderId, List<String> payload) {
        // Special Case: Order 3 = ActionOpenMulligan (BOTH players send SELC)
        if (orderId == 3 && "SELC".equals(token)) {
            String cached = responseCache.get(role + ":SELCX:3");
            if (cached != null) {
                sendWire(role, cached);
                return;
            }
            List<Integer> pickedIds = new ArrayList<>();
            for (String s : payload) {
                if (s != null && !s.isEmpty()) {
                    int id = parseIntSafe(s, 0);
                    if (id != 0) pickedIds.add(id);
                }
            }
            mulliganPicks[role] = pickedIds;
            System.out.println("[GameSession] Mulligan received from role=" + role + ": " + pickedIds);

            if (mulliganPicks[0] != null && mulliganPicks[1] != null) {
                List<String>[] res = state.resolveMulligan(mulliganPicks[0], mulliganPicks[1]);
                sendCached(0, "SELCX", 3, res[0]);
                sendCached(1, "SELCX", 3, res[1]);
            }
            return;
        }

        String respToken = token + "X";
        String cacheKey = role + ":" + respToken + ":" + orderId;
        String cached = responseCache.get(cacheKey);
        if (cached != null) {
            sendWire(role, cached);
            return;
        }

        // Special Case: PAY completing an Assist LRIG Grow initiated via ACTLRIG for the same orderId.
        // Opponent's GameReceiver expects a GROW push (not ACTLRIG, because ActionUseCardFromLRIGDeck
        // only handles SPELL/ARTS/KEY/PIECE/RESONA and ignores LRIG_ASSIST!).
        if ("PAY".equals(token)) {
            AuthoritativeGameState.CardRecord assistLrig = pendingAssistLrigGrows.remove(orderId);
            if (assistLrig != null) {
                sendCached(role, "PAYX", orderId, Arrays.asList(String.valueOf(orderId), "!1"));
                int opp = 1 - role;
                if (!payload.isEmpty() && "!1".equals(payload.get(0))) {
                    // Player cancelled Assist Grow -> push GROW|0 so opponent runs addEmptyServerAction
                    pushToOpponent(opp, orderId, "GROW", Arrays.asList(String.valueOf(orderId), "0"));
                } else {
                    List<String> growArgs = new ArrayList<>();
                    growArgs.add(String.valueOf(orderId));
                    growArgs.add(assistLrig.fullToken("DL"));
                    assistLrig.zone = "L";
                    assistLrig.originZone = "L";
                    for (int i = 0; i < payload.size(); i++) {
                        String a = payload.get(i);
                        if (i == 0 && "!2".equals(a)) continue; // 0-cost grow marker
                        growArgs.add(a);
                    }
                    pushToOpponent(opp, orderId, "GROW", growArgs);
                }
                return;
            }
        }

        // Eagerly snapshot expanded hidden-zone tokens BEFORE replying SELCX/SEARCHX/PAYX/EXCEEDX!
        // Otherwise the chooser can race ahead and send META|MOVE (e.g. O -> R during ActionReveal)
        // before the opponent's RQ arrives, causing expandTokenForOpponent() to skip expanding!
        boolean expandCardIds = "SELC".equals(token)
                || "PAY".equals(token)
                || "EXCEED".equals(token)
                || "SEARCH".equals(token);
        List<String> expanded = new ArrayList<>(payload.size());
        for (String a : payload) {
            expanded.add(expandCardIds ? state.expandTokenForOpponent(a) : a);
        }

        // Store submission for paired opponent RQ
        ChoiceSubmission sub = new ChoiceSubmission(role, token, payload, expanded);
        submittedChoices.put(orderId, sub);

        // Reply to choosing player: SELA echoes args (needed by ActionEffectManualWaitReorder), others reply !1
        if ("SELA".equals(token)) {
            List<String> ack = new ArrayList<>();
            ack.add(String.valueOf(orderId));
            ack.addAll(payload);
            sendCached(role, respToken, orderId, ack);
        } else {
            sendCached(role, respToken, orderId, Arrays.asList(String.valueOf(orderId), "!1"));
        }

        // If opponent was already waiting on RQ for this orderId, resolve it right now!
        WaitingRq waiting = waitingOpponentRqs.remove(orderId);
        if (waiting != null && waiting.requesterRole != role) {
            resolveWaitingRqFromChoice(waiting.requesterRole, orderId, waiting.actionName, sub);
        }
    }

    /**
     * Handles choosing-player ActionManual* completing locally with 0 valid targets (never sent SELC/PLCH/etc.),
     * so the opponent's paired ActionPlayerChoice* RQ does not hang forever!
     */
    private synchronized void handleManualCompletedWithoutPacket(int chooserRole, int orderId) {
        if (orderId == 3) return; // Mulligan uses explicit SELC from both sides
        if (submittedChoices.containsKey(orderId)) return; // Already submitted normally via SELC/PAY/PLCH/etc.

        ChoiceSubmission emptySub = new ChoiceSubmission(chooserRole, "EMPTY", Collections.emptyList(), Collections.emptyList());
        submittedChoices.put(orderId, emptySub);

        WaitingRq waiting = waitingOpponentRqs.remove(orderId);
        if (waiting != null && waiting.requesterRole != chooserRole) {
            resolveWaitingRqFromChoice(waiting.requesterRole, orderId, waiting.actionName, emptySub);
        }
    }

    private void resolveWaitingRqFromChoice(int opponentRole, int orderId, String actionName, ChoiceSubmission sub) {
        List<String> args = new ArrayList<>();
        args.add(String.valueOf(orderId));

        // Special Case: ActionGrow paired with ActionManualGrow's PAY packet
        // ActionManualGrow sends:
        //   "!1" (skip grow) -> ActionGrow expects "0"
        //   "!2" [| curLrigId] (0-cost grow) -> ActionGrow expects "<nextLRIG~img~DL>" [| curLrigId]
        //   "<enerId>|<color>..." (paid grow) -> ActionGrow expects "<nextLRIG~img~DL>|<enerId>|<color>..."
        if ("ActionGrow".equals(actionName) && "PAY".equals(sub.token)) {
            if (!sub.rawArgs.isEmpty() && "!1".equals(sub.rawArgs.get(0))) {
                args.add("0");
                sendCached(opponentRole, "RQX", orderId, args);
                return;
            }
            Integer nextId = growNextLrigIds.get(orderId);
            AuthoritativeGameState.CardRecord nextLrig = (nextId != null)
                    ? state.getCard(nextId)
                    : state.findNextCenterLrig(sub.chooserRole);
            if (nextLrig != null) {
                args.add(nextLrig.fullToken("DL"));
                nextLrig.zone = "L";
                nextLrig.originZone = "L";
            } else {
                args.add("0");
            }
            for (int i = 0; i < sub.rawArgs.size(); i++) {
                String a = sub.rawArgs.get(i);
                if (i == 0 && "!2".equals(a)) continue; // 0-cost grow marker
                args.add(a);
            }
            sendCached(opponentRole, "RQX", orderId, args);
            return;
        }

        // Special Case: ActionManualChoiceHand (SELCH|<count>) paired with opponent's ActionPlayerChoiceCard
        if ("SELCH".equals(sub.token) && "ActionPlayerChoiceCard".equals(actionName)) {
            int count = (!sub.rawArgs.isEmpty()) ? parseIntSafe(sub.rawArgs.get(0), 0) : 0;
            List<String> picked = state.pickRandomHandCardIds(opponentRole, count);
            if (picked.isEmpty()) {
                args.add("");
            } else {
                args.addAll(picked);
            }
            sendCached(opponentRole, "RQX", orderId, args);
            return;
        }

        if (sub.expandedArgs.isEmpty()) {
            args.add("");
        } else {
            args.addAll(sub.expandedArgs);
        }
        sendCached(opponentRole, "RQX", orderId, args);
    }

    // ==================== Free Action Initiation (Idle Phase) ====================

    private void handleFreeAction(int role, String token, int orderId, List<String> payload) {
        // Note: ControlPutSIGNIOnFieldProcedure sends SIGNI and expects SELZX!
        String senderRespToken = "SIGNI".equals(token) ? "SELZX" : (token + "X");
        String cacheKey = role + ":" + senderRespToken + ":" + orderId;
        String cached = responseCache.get(cacheKey);
        if (cached != null) {
            sendWire(role, cached);
            return;
        }

        // 1. Confirm to sender
        sendCached(role, senderRespToken, orderId, Arrays.asList(String.valueOf(orderId), "!1"));

        // Special Case: ACTLRIG for an Assist LRIG (or LRIG) starts ActionManualGrow on the sender.
        // Do NOT push ACTLRIG to the opponent (ActionUseCardFromLRIGDeck ignores LRIG_ASSIST and stalls!).
        // Instead, hold it until the sender sends PAY#<orderId> and then push GROW#<orderId> to the opponent.
        if ("ACTLRIG".equals(token) && !payload.isEmpty()) {
            int cid = parseIntSafe(payload.get(0), 0);
            AuthoritativeGameState.CardRecord cr = (cid != 0) ? state.getCard(cid) : null;
            open.batoru.data.Card card = (cr != null)
                    ? open.batoru.data.CardLoader.getCardByImageSet(cr.imageSet)
                    : null;
            if (card != null && open.batoru.data.CardConst.CardType.isLRIG(card.getType())) {
                pendingAssistLrigGrows.put(orderId, cr);
                return;
            }
        }

        // 2. Push to opponent (expanding ONLY the card-ID argument(s), NOT slot/ability indices!)
        int opp = 1 - role;
        List<String> oppArgs = new ArrayList<>();
        oppArgs.add(String.valueOf(orderId));

        if ("PASS".equals(token) || "ENDCUT".equals(token)) {
            oppArgs.add("!1");
        } else if ("SIGNI".equals(token) || "ACT".equals(token)) {
            // arg 0 = cardId (may be from Hand), arg 1 = zone slot or ability index (DO NOT expand!), arg 2+ = Rise cards (expand!)
            for (int i = 0; i < payload.size(); i++) {
                if (i == 0 || (i >= 2 && "SIGNI".equals(token))) {
                    oppArgs.add(state.expandTokenForOpponent(payload.get(i)));
                } else {
                    oppArgs.add(payload.get(i));
                }
            }
        } else {
            // GROW, RET, SPELL, ACTLRIG, ATK -> card IDs
            for (String p : payload) {
                oppArgs.add(state.expandTokenForOpponent(p));
            }
        }

        if ("ENDCUT".equals(token)) {
            // Delay ENDCUT push slightly on localhost so the Spell/ARTS caster's EffectCallbackThread
            // cleanly enters CutInResponse.waitForResponse() before ActionEffectEndCutInResponse runs
            // (prevents <1ms localhost race where endCutInResponse() sees callbackThread == null!).
            scheduler.schedule(() -> {
                synchronized (GameSession.this) {
                    if (running) {
                        pushToOpponent(opp, orderId, token, oppArgs);
                    }
                }
            }, 200, TimeUnit.MILLISECONDS);
        } else {
            pushToOpponent(opp, orderId, token, oppArgs);
        }
    }

    // ==================== Wire & Retry Helpers ====================

    private void sendCached(int role, String token, int orderId, List<String> args) {
        String key = role + ":" + token + ":" + orderId;
        String wire = responseCache.computeIfAbsent(key, k -> PacketUtil.buildPacketList(token, args));
        sendWire(role, wire);
    }

    private void pushToOpponent(int targetRole, int orderId, String token, List<String> args) {
        String wire = PacketUtil.buildPacketList(token, args);
        pendingPushes.put(targetRole + ":" + orderId, new PushEntry(targetRole, orderId, wire));
        sendWire(targetRole, wire);
    }

    private void retryPendingPushes() {
        for (Map.Entry<String, PushEntry> e : pendingPushes.entrySet()) {
            PushEntry pe = e.getValue();
            if (pe.retriesLeft <= 0) {
                pendingPushes.remove(e.getKey());
                continue;
            }
            pe.retriesLeft--;
            sendWire(pe.targetRole, pe.wirePacket);
        }
    }

    private void sendWire(int role, String wirePacket) {
        InetSocketAddress addr = clientAddrs[role];
        if (addr == null || gameSocket == null || gameSocket.isClosed()) return;
        try {
            byte[] bytes = wirePacket.getBytes(StandardCharsets.UTF_8);
            DatagramPacket dp = new DatagramPacket(bytes, bytes.length, addr.getAddress(), addr.getPort());
            gameSocket.send(dp);
        } catch (Exception e) {
            if (running) System.err.println("[GameSession] sendWire error: " + e);
        }
    }

    private boolean bothConnected() {
        return clientAddrs[0] != null && clientAddrs[1] != null;
    }

    private int resolveRoleByKey(String key) {
        if (HOST_KEY.equals(key)) return AuthoritativeGameState.ROLE_HOST;
        if (GUEST_KEY.equals(key)) return AuthoritativeGameState.ROLE_GUEST;
        return -1;
    }

    private static List<String> extractTailArgs(ParsedPacket pp, int startIdx) {
        List<String> list = new ArrayList<>();
        for (int i = startIdx; i < pp.argCount(); i++) {
            list.add(pp.arg(i));
        }
        return list;
    }

    private static int parseIntSafe(String s, int fallback) {
        if (s == null || s.isEmpty()) return fallback;
        try {
            return Integer.parseInt(s.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }
}
