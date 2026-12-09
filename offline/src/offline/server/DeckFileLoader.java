package offline.server;

import open.batoru.Settings;
import open.batoru.core.Deck;
import open.batoru.data.Card;
import open.batoru.data.CardConst.CardType;
import open.batoru.data.CardDataImageSet;
import open.batoru.data.CardLoader;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Parses .deck files and classifies cards into Main Deck vs LRIG Deck
 * (including Center LRIG Lv0 and optional Assist LRIG Lv0 pair) using Open!batoru's CardLoader.
 */
public final class DeckFileLoader {

    private static volatile boolean cardsLoaded = false;

    public static synchronized void ensureCardsLoaded() {
        if (cardsLoaded) return;
        Settings.INSTANCE.init();
        CardLoader.load();
        cardsLoaded = true;
    }

    public static final class ParsedDeck {
        public final String fileName;
        public final List<String> mainDeck = new ArrayList<>();
        /** Ordered so index 0 = Center LRIG Lv0, and if hasAssistLRIG: index 1 & 2 = Assist LRIG Lv0s. */
        public final List<String> lrigDeck = new ArrayList<>();
        public boolean hasAssistLRIG = false;

        public ParsedDeck(String fileName) {
            this.fileName = fileName;
        }
    }

    public static ParsedDeck loadDeck(Path deckPath) throws IOException {
        ensureCardsLoaded();
        List<String> lines = Files.readAllLines(deckPath, StandardCharsets.UTF_8);
        ParsedDeck result = new ParsedDeck(deckPath.getFileName().toString());

        List<String> lv0Lrigs = new ArrayList<>();
        List<Card> lrigCardsAll = new ArrayList<>();
        List<String> otherLrig = new ArrayList<>();

        for (String raw : lines) {
            String line = raw.trim();
            if (line.isEmpty() || line.startsWith("#")) continue;
            // Strip optional leading BOM
            if (line.charAt(0) == '\uFEFF') {
                line = line.substring(1).trim();
            }
            if (line.isEmpty()) continue;

            Card card = CardLoader.getCardByImageSet(line);
            if (card == null) {
                System.err.println("[DeckFileLoader] Warning: unknown card imageSet '" + line + "' in " + deckPath);
                continue;
            }

            if (Deck.isMainDeckCard(card)) {
                result.mainDeck.add(line);
            } else {
                lrigCardsAll.add(card);
                CardType type = card.getType();
                int level = card.getLevel();
                if ((type == CardType.LRIG || type == CardType.LRIG_ASSIST) && level == 0) {
                    lv0Lrigs.add(line);
                } else {
                    otherLrig.add(line);
                }
            }
        }

        // Determine Center Lv0 LRIG vs Assist Lv0 LRIGs (in Diva, all 3 Lv0 LRIGs have CardType.LRIG!)
        String centerLv0 = null;
        List<String> assistLv0s = new ArrayList<>();

        if (lv0Lrigs.size() == 1) {
            centerLv0 = lv0Lrigs.get(0);
        } else if (lv0Lrigs.size() >= 2) {
            // Score each Lv0 LRIG candidate to accurately identify Center LRIG vs Assist LRIGs.
            // (In Diva, all 3 Lv0 LRIGs have CardType.LRIG, and Unlimited Grow! decks even include
            // a Lv3 CardType.LRIG matching an Assist LRIG alongside that Assist's LRIG_ASSIST Lv1/Lv2!)
            int bestIdx = 0;
            int bestScore = Integer.MIN_VALUE;
            for (int i = 0; i < lv0Lrigs.size(); i++) {
                Card cand = CardLoader.getCardByImageSet(lv0Lrigs.get(i));
                int score = scoreCenterLv0Candidate(cand, lrigCardsAll);
                if (score > bestScore) {
                    bestScore = score;
                    bestIdx = i;
                }
            }
            centerLv0 = lv0Lrigs.get(bestIdx);
            for (int i = 0; i < lv0Lrigs.size(); i++) {
                if (i == bestIdx) continue;
                if (lv0Lrigs.size() >= 3) {
                    assistLv0s.add(lv0Lrigs.get(i));
                } else {
                    otherLrig.add(lv0Lrigs.get(i));
                }
            }
        }

        if (centerLv0 != null) {
            result.lrigDeck.add(centerLv0);
        }
        if (assistLv0s.size() >= 2) {
            result.hasAssistLRIG = true;
            result.lrigDeck.add(assistLv0s.get(0));
            result.lrigDeck.add(assistLv0s.get(1));
            for (int i = 2; i < assistLv0s.size(); i++) {
                otherLrig.add(assistLv0s.get(i));
            }
        } else {
            otherLrig.addAll(assistLv0s);
        }
        result.lrigDeck.addAll(otherLrig);

        if (result.lrigDeck.isEmpty()) {
            throw new IOException("Deck has no LRIG cards: " + deckPath);
        }
        if (result.mainDeck.isEmpty()) {
            throw new IOException("Deck has no Main Deck cards: " + deckPath);
        }
        return result;
    }

    /**
     * Scores a Level-0 LRIG candidate for being the Center LRIG (higher = more likely Center).
     * Handles standard Diva decks, Unlimited Grow! decks (where an Assist LRIG also has a Lv3 CardType.LRIG),
     * and Lv0-only Center decks.
     */
    private static int scoreCenterLv0Candidate(Card lv0Card, List<Card> allLrigCards) {
        if (lv0Card == null || lv0Card.getLRIGType() == null) return -10000;
        boolean hasCenterLv1 = false;
        boolean hasCenterLv2 = false;
        boolean hasAssistHigher = false;
        int centerHigherCount = 0;
        for (Card other : allLrigCards) {
            if (other == null || other == lv0Card || other.getLRIGType() == null) continue;
            if (!other.getLRIGType().matches(lv0Card.getLRIGType())) continue;
            CardType t = other.getType();
            int lv = other.getLevel();
            if (t == CardType.LRIG && lv >= 1) {
                centerHigherCount++;
                if (lv == 1) hasCenterLv1 = true;
                if (lv == 2) hasCenterLv2 = true;
            } else if (t == CardType.LRIG_ASSIST) {
                hasAssistHigher = true;
            }
        }
        int score = centerHigherCount * 10;
        if (hasCenterLv1) score += 1000;
        if (hasCenterLv2) score += 100;
        if (hasAssistHigher) score -= 500;
        return score;
    }

    public static String compressImageSet(String imageSet) {
        try {
            return CardDataImageSet.compressImageSetData(imageSet);
        } catch (Exception e) {
            return imageSet;
        }
    }

    private DeckFileLoader() {}
}
