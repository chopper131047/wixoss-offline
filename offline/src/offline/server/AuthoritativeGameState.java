package offline.server;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Random;

/**
 * Authoritative offline state for both HOST (roleId=0, cardIds > 0) and GUEST (roleId=1, cardIds < 0).
 * Tracks exact deck order, life cloth order, hand, LRIG deck, and current zone of every card.
 */
public final class AuthoritativeGameState {

    public static final int ROLE_HOST = 0;
    public static final int ROLE_GUEST = 1;

    public static final class CardRecord {
        public final int id;
        public final int ownerRole; // 0=HOST, 1=GUEST
        public final String imageSet;
        public final String compressedImageSet;
        public String zone; // short label: D, DL, H, LC, E, T, C, O, R, L, LL, LR, SL, SC, SR, K, X
        /** Tracks where a card in temporary zones (R/O) originated from (e.g. "D" for deck top). */
        public String originZone;
        /** Non-null when opponent already received id~img~zone while this card remained in that exact hidden zone. */
        public String revealedToOpponentInZone;

        public CardRecord(int id, int ownerRole, String imageSet, String zone) {
            this.id = id;
            this.ownerRole = ownerRole;
            this.imageSet = imageSet;
            this.compressedImageSet = DeckFileLoader.compressImageSet(imageSet);
            this.zone = zone;
            this.originZone = zone;
        }

        public String shortToken() {
            return id + "~" + compressedImageSet;
        }

        public String fullToken(String zoneLabel) {
            return id + "~" + compressedImageSet + "~" + (zoneLabel != null && !zoneLabel.isEmpty() ? zoneLabel : zone);
        }
    }

    public static final class PlayerZones {
        public final int role;
        public final boolean hasAssistLRIG;
        public final List<CardRecord> lrigDeckOrdered = new ArrayList<>();
        /** Index 0 = TOP of Main Deck, last index = BOTTOM. */
        public final LinkedList<CardRecord> mainDeck = new LinkedList<>();
        /** Index 0 = TOP of Life Cloth. */
        public final LinkedList<CardRecord> lifeCloth = new LinkedList<>();
        public final List<CardRecord> hand = new ArrayList<>();
        public final List<CardRecord> revealed = new ArrayList<>();
        public final List<CardRecord> looked = new ArrayList<>();

        public CardRecord centerLrigLv0;
        public CardRecord assistLeftLv0;
        public CardRecord assistRightLv0;

        public PlayerZones(int role, boolean hasAssistLRIG) {
            this.role = role;
            this.hasAssistLRIG = hasAssistLRIG;
        }
    }

    private final Random rng;
    private final int startingPlayerRole; // 0=HOST, 1=GUEST
    private final PlayerZones[] players = new PlayerZones[2];
    private final Map<Integer, CardRecord> cardsById = new HashMap<>();

    private boolean openingHandDealt = false;
    private boolean mulliganResolved = false;

    public AuthoritativeGameState(
            DeckFileLoader.ParsedDeck hostDeck,
            DeckFileLoader.ParsedDeck guestDeck,
            int startingPlayerRole,
            long seed) {
        this.rng = new Random(seed);
        this.startingPlayerRole = (startingPlayerRole == ROLE_GUEST) ? ROLE_GUEST : ROLE_HOST;
        this.players[ROLE_HOST] = initPlayer(ROLE_HOST, hostDeck);
        this.players[ROLE_GUEST] = initPlayer(ROLE_GUEST, guestDeck);
    }

    private PlayerZones initPlayer(int role, DeckFileLoader.ParsedDeck deck) {
        PlayerZones pz = new PlayerZones(role, deck.hasAssistLRIG);
        int sign = (role == ROLE_HOST) ? 1 : -1;
        int nextNum = 1;

        // Assign IDs for LRIG deck in exact order (index 0 = Center Lv0, 1..2 = Assist Lv0 if present)
        for (int i = 0; i < deck.lrigDeck.size(); i++) {
            int id = sign * (nextNum++);
            CardRecord cr = new CardRecord(id, role, deck.lrigDeck.get(i), "DL");
            cardsById.put(id, cr);
            pz.lrigDeckOrdered.add(cr);
            if (i == 0) pz.centerLrigLv0 = cr;
            if (deck.hasAssistLRIG && i == 1) pz.assistLeftLv0 = cr;
            if (deck.hasAssistLRIG && i == 2) pz.assistRightLv0 = cr;
        }

        // Assign IDs for Main Deck & shuffle
        List<CardRecord> mainCards = new ArrayList<>();
        for (String img : deck.mainDeck) {
            int id = sign * (nextNum++);
            CardRecord cr = new CardRecord(id, role, img, "D");
            cardsById.put(id, cr);
            mainCards.add(cr);
        }
        Collections.shuffle(mainCards, rng);
        pz.mainDeck.addAll(mainCards);
        return pz;
    }

    public int getStartingPlayerRole() {
        return startingPlayerRole;
    }

    public PlayerZones getPlayer(int role) {
        return players[role];
    }

    public CardRecord getCard(int id) {
        return cardsById.get(id);
    }

    // ==================== Order 1: ActionOpenLRIG ====================

    public synchronized List<String> buildOpenLRIGArgs(int forRole) {
        PlayerZones own = players[forRole];
        PlayerZones op = players[1 - forRole];

        List<String> args = new ArrayList<>();
        args.add("1"); // orderId
        args.add(String.valueOf(op.lrigDeckOrdered.size()));
        for (CardRecord cr : own.lrigDeckOrdered) {
            args.add(cr.shortToken());
        }
        args.add(own.hasAssistLRIG ? "1" : "0");
        args.add(op.hasAssistLRIG ? "1" : "0");
        args.add(String.valueOf(startingPlayerRole));

        // Update zones of starting LRIGs once opened
        if (own.centerLrigLv0 != null) own.centerLrigLv0.zone = "L";
        if (own.assistLeftLv0 != null) own.assistLeftLv0.zone = "LL";
        if (own.assistRightLv0 != null) own.assistRightLv0.zone = "LR";
        return args;
    }

    // ==================== Order 2: ActionOpenHand ====================

    public synchronized List<String> buildOpenHandArgs(int forRole) {
        if (!openingHandDealt) {
            for (int r = 0; r < 2; r++) {
                PlayerZones pz = players[r];
                for (int i = 0; i < 5 && !pz.mainDeck.isEmpty(); i++) {
                    CardRecord c = pz.mainDeck.removeFirst();
                    c.zone = "H";
                    pz.hand.add(c);
                }
            }
            openingHandDealt = true;
        }
        PlayerZones own = players[forRole];
        List<String> args = new ArrayList<>();
        args.add("2"); // orderId
        for (CardRecord c : own.hand) {
            args.add(c.shortToken());
        }
        return args;
    }

    // ==================== Order 3: ActionOpenMulligan ====================

    /**
     * Resolves mulligan for both players simultaneously, deals 7 Life Cloth to each player,
     * and returns SELCX args for [ROLE_HOST] and [ROLE_GUEST].
     */
    public synchronized List<String>[] resolveMulligan(List<Integer> hostMullIds, List<Integer> guestMullIds) {
        @SuppressWarnings({"unchecked", "rawtypes"})
        List<String>[] res = new List[2];
        if (mulliganResolved) {
            return res;
        }
        List<CardRecord> hostNew = applyMulliganForPlayer(ROLE_HOST, hostMullIds);
        List<CardRecord> guestNew = applyMulliganForPlayer(ROLE_GUEST, guestMullIds);

        // Deal 7 Life Cloth from top of Main Deck for both players
        for (int r = 0; r < 2; r++) {
            PlayerZones pz = players[r];
            for (int i = 0; i < 7 && !pz.mainDeck.isEmpty(); i++) {
                CardRecord c = pz.mainDeck.removeFirst();
                c.zone = "LC";
                pz.lifeCloth.addLast(c); // top of life cloth is first/last? Verify below
            }
        }
        mulliganResolved = true;

        res[ROLE_HOST] = buildMulliganResponse(ROLE_HOST, guestMullIds.size(), hostNew);
        res[ROLE_GUEST] = buildMulliganResponse(ROLE_GUEST, hostMullIds.size(), guestNew);
        return res;
    }

    private List<CardRecord> applyMulliganForPlayer(int role, List<Integer> mullIds) {
        PlayerZones pz = players[role];
        List<CardRecord> returned = new ArrayList<>();
        for (Integer id : mullIds) {
            CardRecord c = cardsById.get(id);
            if (c != null && c.ownerRole == role && !returned.contains(c)) {
                // Remove from both hand and mainDeck (in case client META|MOVE ran before SELC arrived)
                pz.hand.remove(c);
                pz.mainDeck.remove(c);
                c.zone = "D";
                returned.add(c);
            }
        }
        int drawCount = returned.size();
        if (!returned.isEmpty()) {
            pz.mainDeck.addAll(returned);
            Collections.shuffle(pz.mainDeck, rng);
        }
        List<CardRecord> drawn = new ArrayList<>();
        for (int i = 0; i < drawCount && !pz.mainDeck.isEmpty(); i++) {
            CardRecord c = pz.mainDeck.removeFirst();
            c.zone = "H";
            pz.hand.add(c);
            drawn.add(c);
        }
        return drawn;
    }

    private List<String> buildMulliganResponse(int forRole, int opMullCount, List<CardRecord> ownNewCards) {
        PlayerZones op = players[1 - forRole];
        List<String> args = new ArrayList<>();
        args.add("3"); // orderId
        args.add(String.valueOf(opMullCount));
        args.add(op.centerLrigLv0 != null ? op.centerLrigLv0.shortToken() : "0");
        if (op.hasAssistLRIG) {
            args.add(op.assistLeftLv0 != null ? op.assistLeftLv0.shortToken() : "0");
            args.add(op.assistRightLv0 != null ? op.assistRightLv0.shortToken() : "0");
        }
        for (CardRecord c : ownNewCards) {
            args.add(c.shortToken());
        }
        // ActionOpenMulligan validator requires getDataArgsNum() >= 4
        while (args.size() < 4) {
            args.add("");
        }
        return args;
    }

    // ==================== Draw / Crush / Pop / Look / Reveal ====================

    public static final class PoppedCard {
        public final CardRecord card;
        public final String sourceZone; // actual zone short label (e.g. "R", "O", "D")

        public PoppedCard(CardRecord card, String sourceZone) {
            this.card = card;
            this.sourceZone = sourceZone;
        }
    }

    /**
     * Pops top/bottom of a zone, honoring WIXOSS rule that cards currently in Reveal ("R") or Look ("O")
     * originating from Main Deck ("D") are still treated as the top card(s) of the Main Deck!
     */
    public synchronized PoppedCard popCardWithSource(int role, String zoneShort, boolean fromTop) {
        PlayerZones pz = players[role];
        boolean isDeck = "D".equals(zoneShort) || "DECK_MAIN".equals(zoneShort);
        if (isDeck && fromTop) {
            for (int i = 0; i < pz.revealed.size(); i++) {
                CardRecord c = pz.revealed.get(i);
                if ("D".equals(c.originZone)) {
                    pz.revealed.remove(i);
                    return new PoppedCard(c, "R");
                }
            }
            for (int i = 0; i < pz.looked.size(); i++) {
                CardRecord c = pz.looked.get(i);
                if ("D".equals(c.originZone)) {
                    pz.looked.remove(i);
                    return new PoppedCard(c, "O");
                }
            }
        }
        CardRecord c = popCard(role, zoneShort, fromTop);
        return (c != null) ? new PoppedCard(c, isDeck ? "D" : zoneShort) : null;
    }

    public synchronized List<CardRecord> drawCards(int role, int count) {
        PlayerZones pz = players[role];
        List<CardRecord> drawn = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            PoppedCard pc = popCardWithSource(role, "D", true);
            if (pc == null) break;
            pc.card.zone = "H";
            pc.card.originZone = "H";
            pc.card.revealedToOpponentInZone = null;
            pz.hand.add(pc.card);
            drawn.add(pc.card);
        }
        return drawn;
    }

    public synchronized CardRecord popCard(int role, String zoneShort, boolean fromTop) {
        PlayerZones pz = players[role];
        LinkedList<CardRecord> list = selectZoneList(pz, zoneShort);
        if (list != null && !list.isEmpty()) {
            // Note: For Life Cloth, ActionOpenMulligan moves 7 cards from deck top onto LifeCloth stack;
            // the 7th card placed is on TOP (last element of lifeCloth).
            if ("LC".equals(zoneShort)) {
                return fromTop ? list.removeLast() : list.removeFirst();
            }
            return fromTop ? list.removeFirst() : list.removeLast();
        }
        if ("H".equals(zoneShort) && !pz.hand.isEmpty()) {
            int idx = fromTop ? 0 : pz.hand.size() - 1;
            return pz.hand.remove(idx);
        }
        if ("R".equals(zoneShort) && !pz.revealed.isEmpty()) {
            int idx = fromTop ? 0 : pz.revealed.size() - 1;
            return pz.revealed.remove(idx);
        }
        if ("O".equals(zoneShort) && !pz.looked.isEmpty()) {
            int idx = fromTop ? 0 : pz.looked.size() - 1;
            return pz.looked.remove(idx);
        }
        return null;
    }

    public synchronized CardRecord peekCard(int role, String zoneShort, boolean fromTop, int offset) {
        PlayerZones pz = players[role];
        LinkedList<CardRecord> list = selectZoneList(pz, zoneShort);
        if (list != null && offset >= 0 && offset < list.size()) {
            if ("LC".equals(zoneShort)) {
                return fromTop ? list.get(list.size() - 1 - offset) : list.get(offset);
            }
            return fromTop ? list.get(offset) : list.get(list.size() - 1 - offset);
        }
        return null;
    }

    /**
     * Pops the card at the given offset from top/bottom of a hidden stack ("LC" or "D").
     * Used when an action (e.g. Hanare Luminous Crush override -> new ActionTrash(lcDummyCardIndex))
     * targets a face-down stack card directly via dummy CardIndex (cid=0, loc=LC/D).
     */
    public synchronized CardRecord popCardAtOffset(int role, String zoneShort, boolean fromTop, int offset) {
        if (role < 0 || role >= players.length) return null;
        PlayerZones pz = players[role];
        LinkedList<CardRecord> list = selectZoneList(pz, zoneShort);
        if (list == null || list.isEmpty()) return null;
        int clamped = Math.max(0, Math.min(offset, list.size() - 1));
        if ("LC".equals(zoneShort) || "LIFE_CLOTH".equals(zoneShort)) {
            int idx = fromTop ? (list.size() - 1 - clamped) : clamped;
            return list.remove(idx);
        }
        int idx = fromTop ? clamped : (list.size() - 1 - clamped);
        return list.remove(idx);
    }

    public synchronized List<CardRecord> peekDeckCards(int role, int count, boolean fromTop) {
        PlayerZones pz = players[role];
        int n = (count <= 0) ? pz.mainDeck.size() : Math.min(count, pz.mainDeck.size());
        List<CardRecord> out = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            int idx = fromTop ? i : (pz.mainDeck.size() - 1 - i);
            out.add(pz.mainDeck.get(idx));
        }
        return out;
    }

    private LinkedList<CardRecord> selectZoneList(PlayerZones pz, String zoneShort) {
        if ("D".equals(zoneShort) || "DECK_MAIN".equals(zoneShort)) return pz.mainDeck;
        if ("LC".equals(zoneShort) || "LIFE_CLOTH".equals(zoneShort)) return pz.lifeCloth;
        return null;
    }

    // ==================== Shuffle & Zone Sync ====================

    public synchronized void shuffleMainDeck(int role, int rangeOffset, String pos) {
        PlayerZones pz = players[role];
        if (pz.mainDeck.size() <= 1) return;
        if (rangeOffset <= 0 || rangeOffset >= pz.mainDeck.size()) {
            Collections.shuffle(pz.mainDeck, rng);
        } else if ("BOTTOM".equalsIgnoreCase(pos)) {
            List<CardRecord> sub = new ArrayList<>(pz.mainDeck.subList(pz.mainDeck.size() - rangeOffset, pz.mainDeck.size()));
            Collections.shuffle(sub, rng);
            for (int i = 0; i < sub.size(); i++) {
                pz.mainDeck.set(pz.mainDeck.size() - rangeOffset + i, sub.get(i));
            }
        } else {
            List<CardRecord> sub = new ArrayList<>(pz.mainDeck.subList(0, rangeOffset));
            Collections.shuffle(sub, rng);
            for (int i = 0; i < sub.size(); i++) {
                pz.mainDeck.set(i, sub.get(i));
            }
        }
    }

    public synchronized void shuffleLifeCloth(int role) {
        PlayerZones pz = players[role];
        if (pz.lifeCloth.size() > 1) {
            Collections.shuffle(pz.lifeCloth, rng);
        }
    }

    /**
     * Moves all cards currently in Main Trash ("T") for the given player back into their Main Deck ("D")
     * during ActionRefresh, ensuring the authoritative deck is complete before ActionShuffleDeck runs.
     */
    public synchronized int refreshDeckFromTrash(int role) {
        if (role < 0 || role >= players.length) return 0;
        PlayerZones pz = players[role];
        int moved = 0;
        for (CardRecord c : cardsById.values()) {
            if (c.ownerRole == role && "T".equals(c.zone)) {
                c.zone = "D";
                c.originZone = "D";
                c.revealedToOpponentInZone = null;
                if (!pz.mainDeck.contains(c)) {
                    pz.mainDeck.addLast(c);
                }
                moved++;
            }
        }
        return moved;
    }

    /**
     * Moves top/bottom card(s) from Main Deck directly onto Life Cloth (for ActionAddToLifeCloth heal).
     */
    public synchronized int addDeckCardsToLifeCloth(int role, int count, boolean fromTop) {
        if (role < 0 || role >= players.length || count <= 0) return 0;
        PlayerZones pz = players[role];
        int added = 0;
        for (int i = 0; i < count; i++) {
            CardRecord c = popCard(role, "D", fromTop);
            if (c == null) break;
            c.zone = "LC";
            c.originZone = "LC";
            c.revealedToOpponentInZone = null;
            pz.lifeCloth.addLast(c);
            added++;
        }
        return added;
    }

    /**
     * Picks up to count distinct card IDs randomly from the given player's hand
     * (used to resolve ActionManualChoiceHand / SELCH -> ActionPlayerChoiceCard).
     */
    public synchronized List<String> pickRandomHandCardIds(int role, int count) {
        List<String> out = new ArrayList<>();
        if (role < 0 || role >= players.length || count <= 0) return out;
        List<CardRecord> pool = new ArrayList<>(players[role].hand);
        if (pool.isEmpty()) {
            for (CardRecord cr : cardsById.values()) {
                if (cr.ownerRole == role && "H".equals(cr.zone)) {
                    pool.add(cr);
                }
            }
        }
        Collections.shuffle(pool, rng);
        int n = Math.min(count, pool.size());
        for (int i = 0; i < n; i++) {
            out.add(String.valueOf(pool.get(i).id));
        }
        return out;
    }

    /**
     * Registers a dynamically created (ActionCraft) card if not yet present in cardsById.
     */
    public synchronized CardRecord registerKnownCardIfMissing(int cardId, int ownerRole, String imageSet, String zone) {
        if (cardId == 0 || imageSet == null || imageSet.isEmpty()) return cardsById.get(cardId);
        CardRecord existing = cardsById.get(cardId);
        if (existing != null) return existing;
        int effOwner = (ownerRole >= 0 && ownerRole < players.length)
                ? ownerRole : (cardId > 0 ? ROLE_HOST : ROLE_GUEST);
        CardRecord created = new CardRecord(cardId, effOwner, imageSet, (zone != null && !zone.isEmpty()) ? zone : "R");
        cardsById.put(cardId, created);
        return created;
    }

    /** Called via META|MOVE when a known card changes zone on the client. */
    public synchronized void syncCardLocation(int cardId, String oldZone, String newZone) {
        syncCardLocation(cardId, oldZone, newZone, null);
    }

    /** Called via META|MOVE when a known (or crafted) card changes zone on the client. */
    public synchronized void syncCardLocation(int cardId, String oldZone, String newZone, String imageSet) {
        // Do not let pre-game UI animations / Mulligan pre-SELC setLocation mutate server authority
        if (!mulliganResolved) return;
        CardRecord c = cardsById.get(cardId);
        if (c == null && imageSet != null && !imageSet.isEmpty()) {
            int owner = (cardId > 0) ? ROLE_HOST : ROLE_GUEST;
            c = registerKnownCardIfMissing(cardId, owner, imageSet, oldZone);
        }
        if (c == null || newZone == null || newZone.isEmpty()) return;
        if (newZone.equals(c.zone)) return;

        PlayerZones pz = players[c.ownerRole];
        // Remove from previous tracked collections
        pz.mainDeck.remove(c);
        pz.lifeCloth.remove(c);
        pz.hand.remove(c);
        pz.revealed.remove(c);
        pz.looked.remove(c);

        c.zone = newZone;
        c.revealedToOpponentInZone = null;
        if (!"R".equals(newZone) && !"O".equals(newZone)) {
            c.originZone = newZone;
        }
        switch (newZone) {
            case "D":
                // Returning from Reveal/Look usually goes back to TOP of deck
                if ("R".equals(oldZone) || "O".equals(oldZone)) {
                    pz.mainDeck.addFirst(c);
                } else {
                    pz.mainDeck.addLast(c);
                }
                break;
            case "LC":
                pz.lifeCloth.addLast(c);
                break;
            case "H":
                pz.hand.add(c);
                break;
            case "R":
                pz.revealed.add(c);
                break;
            case "O":
                pz.looked.add(c);
                break;
            default:
                break;
        }
    }

    /**
     * Finds the lowest-level remaining Center LRIG in LRIG Deck (fallback if GROW_NEXT meta was not received).
     */
    public synchronized CardRecord findNextCenterLrig(int role) {
        PlayerZones pz = players[role];
        open.batoru.data.Card centerLv0Card = (pz.centerLrigLv0 != null)
                ? open.batoru.data.CardLoader.getCardByImageSet(pz.centerLrigLv0.imageSet)
                : null;
        CardRecord best = null;
        int bestLevel = Integer.MAX_VALUE;
        for (CardRecord cr : pz.lrigDeckOrdered) {
            if (!"DL".equals(cr.zone)) continue;
            open.batoru.data.Card card = open.batoru.data.CardLoader.getCardByImageSet(cr.imageSet);
            if (card == null || card.getType() != open.batoru.data.CardConst.CardType.LRIG) continue;
            if (centerLv0Card != null
                    && centerLv0Card.getLRIGType() != null
                    && card.getLRIGType() != null
                    && !card.getLRIGType().matches(centerLv0Card.getLRIGType())) {
                continue;
            }
            if (card.getLevel() < bestLevel) {
                bestLevel = card.getLevel();
                best = cr;
            }
        }
        return best;
    }

    /**
     * Finds the Level 1 Center LRIG for automatic 0-cost Turn 1 Grow.
     */
    public synchronized CardRecord findLevel1CenterLrig(int role) {
        PlayerZones pz = players[role];
        open.batoru.data.Card centerLv0Card = (pz.centerLrigLv0 != null)
                ? open.batoru.data.CardLoader.getCardByImageSet(pz.centerLrigLv0.imageSet)
                : null;
        CardRecord fallback = null;
        for (CardRecord cr : pz.lrigDeckOrdered) {
            if (!"DL".equals(cr.zone)) continue;
            open.batoru.data.Card card = open.batoru.data.CardLoader.getCardByImageSet(cr.imageSet);
            if (card == null) continue;
            if (card.getType() == open.batoru.data.CardConst.CardType.LRIG && card.getLevel() == 1) {
                if (fallback == null) fallback = cr;
                if (centerLv0Card != null
                        && centerLv0Card.getLRIGType() != null
                        && card.getLRIGType() != null
                        && card.getLRIGType().matches(centerLv0Card.getLRIGType())) {
                    return cr;
                }
            }
        }
        // Only fall back when Center Lv0 metadata is unavailable; never grow a mismatched LRIG type.
        return (centerLv0Card == null || centerLv0Card.getLRIGType() == null) ? fallback : null;
    }

    /**
     * Expands a raw card-id token (e.g. "-45" or "21") into full packet format
     * ("-45~compressedImg~H") when revealing a card from a hidden zone to the opponent.
     */
    public synchronized String expandTokenForOpponent(String rawToken) {
        if (rawToken == null || rawToken.isEmpty() || rawToken.contains("~")) {
            return rawToken;
        }
        try {
            int id = Integer.parseInt(rawToken);
            CardRecord c = cardsById.get(id);
            if (c == null) return rawToken;
            if (isHiddenZone(c.zone)) {
                // If opponent ALREADY received id~img~zone while c stayed in this exact hidden zone
                // (e.g. chosen in LOOKED "O" once, stayed in "O", then chosen again to return to deck),
                // sending id~img~O a second time crashes RandomizedPrivateCardResolver.getPrivateCard (-1)!
                // Sending plain id lets IndexRegistry resolve the already-known Card3D cleanly!
                if (c.zone.equals(c.revealedToOpponentInZone)) {
                    return rawToken;
                }
                c.revealedToOpponentInZone = c.zone;
                return c.fullToken(c.zone);
            }
            return rawToken;
        } catch (NumberFormatException e) {
            return rawToken;
        }
    }

    /**
     * Expands a raw card-id token to short format ("id~compressedImg") if known.
     */
    public synchronized String expandShortToken(String rawToken) {
        if (rawToken == null || rawToken.isEmpty() || rawToken.contains("~")) {
            return rawToken;
        }
        try {
            int id = Integer.parseInt(rawToken);
            CardRecord c = cardsById.get(id);
            if (c == null) return rawToken;
            return c.shortToken();
        } catch (NumberFormatException e) {
            return rawToken;
        }
    }

    public static boolean isHiddenZone(String zoneShort) {
        return "H".equals(zoneShort) || "D".equals(zoneShort)
                || "DL".equals(zoneShort) || "LC".equals(zoneShort)
                || "O".equals(zoneShort);
    }
}
