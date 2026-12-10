package offline.ai;

import open.batoru.catalog.description.DescriptionParser;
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
import open.batoru.data.Card;
import open.batoru.data.CardConst.CardColor;
import open.batoru.data.ability.Ability;
import open.batoru.data.ability.AutoAbility;
import open.batoru.data.ability.stock.StockAbility;
import open.batoru.data.ability.stock.StockAbilityAssassin;
import open.batoru.data.ability.stock.StockAbilityDoubleCrush;
import open.batoru.data.ability.stock.StockAbilityLancer;
import open.batoru.data.ability.stock.StockAbilitySLancer;
import open.batoru.data.ability.stock.StockAbilityTripleCrush;
import open.batoru.game.GameField;
import open.batoru.game.PlayerField;
import open.batoru.game.ZoneSIGNI;
import open.batoru.game._3d.Card3D;
import open.batoru.ui.UI;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/**
 * Captures a clean, immutable snapshot of the live Open!batoru board state.
 * Used directly by HeuristicDecisionProvider and also serializable to compact JSON
 * for future LLM integration (Phase 3).
 */
public final class AiStateSerializer {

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

        public LaneSnapshot(SIGNIZonePosition pos, boolean occupied, String name, int level, double power, boolean downed) {
            this(pos, occupied, name, level, power, downed, false, false, false, false, false, 1);
        }

        public LaneSnapshot(SIGNIZonePosition pos, boolean occupied, String name, int level, double power, boolean downed,
                            boolean cantAttack, boolean hasLancer, boolean hasSLancer,
                            boolean hasAssassin, boolean hasOnAttackRemoval, int crushDamage) {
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

        public AiBoardSnapshot(int turnCount, GamePhase phase, boolean ownTurn, boolean guardStep,
                               int ownLrigLevel, double ownLrigLimit, int ownSigniLimitUsed,
                               String ownLrigColor, boolean ownLrigDowned,
                               int ownLifeCloth, int oppLifeCloth,
                               int ownHandCount, int oppHandCount,
                               int ownDeckCount, int oppDeckCount,
                               int ownEnerTotal, int oppEnerTotal,
                               Map<CardColor, Integer> ownEnerByColor,
                               List<LaneSnapshot> ownLanes, List<LaneSnapshot> oppLanes) {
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
              .append(",\"ener\":").append(ownEnerTotal)
              .append(",\"deck\":").append(ownDeckCount)
              .append(",\"lanes\":").append(lanesToJson(ownLanes))
              .append("}");
            sb.append(",\"opp\":{\"life\":").append(oppLifeCloth)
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
                    sb.append(",\"name\":\"").append(escapeJson(l.name)).append("\"")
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

        private static String escapeJson(String s) {
            if (s == null) return "";
            return s.replace("\\", "\\\\").replace("\"", "\\\"");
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
            GamePhase phase = (rules != null && rules.getPhaseList() != null && rules.getPhaseList().getCurrentPhase() != null)
                    ? rules.getPhaseList().getCurrentPhase().getId() : GamePhase.MAIN;
            boolean ownTurn = rules != null && rules.isOwnTurn();
            boolean guardStep = rules != null && rules.isGuardStep();

            int ownLrigLv = 0;
            double ownLimit = 0;
            String ownColor = "COLORLESS";
            boolean ownLrigDown = false;
            if (own.getLRIGZone() != null && own.getLRIGZone().getTopCard() != null) {
                CardIndex ci = own.getLRIGZone().getTopCard().getCardIndex();
                if (ci != null && ci.getIndexedInstance() != null) {
                    ownLrigLv = ci.getIndexedInstance().getLevel().getValue();
                    ownLimit = ci.getIndexedInstance().getLimit().getValue();
                    CardColor cc = ci.getIndexedInstance().getColor().getPrimaryValue();
                    if (cc != null) ownColor = cc.name();
                    ownLrigDown = ci.getIndexedInstance().isState(CardStateFlag.DOWNED);
                }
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
            int ownDeck = own.getDeckZone(open.batoru.core.Deck.DeckType.MAIN) != null
                    ? own.getDeckZone(open.batoru.core.Deck.DeckType.MAIN).getTotalCards() : 0;
            int oppDeck = opp.getDeckZone(open.batoru.core.Deck.DeckType.MAIN) != null
                    ? opp.getDeckZone(open.batoru.core.Deck.DeckType.MAIN).getTotalCards() : 0;
            int limitUsed = own.getSIGNILimitSum();

            List<LaneSnapshot> ownLanes = readLanes(own);
            List<LaneSnapshot> oppLanes = readLanes(opp);

            return new AiBoardSnapshot(turn, phase, ownTurn, guardStep,
                    ownLrigLv, ownLimit, limitUsed, ownColor, ownLrigDown,
                    ownLife, oppLife, ownHand, oppHand, ownDeck, oppDeck,
                    ownEner, oppEner, enerMap, ownLanes, oppLanes);
        } catch (Exception e) {
            return emptySnapshot();
        }
    }

    private static List<LaneSnapshot> readLanes(PlayerField pf) {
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
                boolean cantAttack = (atkFlags & AttackModifierFlag.CANT_ATTACK) != 0;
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

                list.add(new LaneSnapshot(pos, true, name, lv, pwr, down,
                        cantAttack, hasLancer, hasSLancer, hasAssassin, hasOnAttackRemoval, crushDamage));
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

        return new AiDecisionProvider.AiCardOption(idx, c3d, ci, name, img, type, lv, pwr, color,
                own, loc, isServant, hasLb, downed);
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
