package offline.ai;

import open.batoru.catalog.description.DescriptionParser;
import open.batoru.core.Game;
import open.batoru.core.gameplay.CardIndex;
import open.batoru.data.Card;
import open.batoru.data.CardConst.CardColor;
import open.batoru.data.CardConst.CardType;
import open.batoru.data.ability.ARTSAbility;
import open.batoru.data.ability.Ability;
import open.batoru.data.ability.AbilityCostList;
import open.batoru.data.ability.cost.AbilityCost;
import open.batoru.data.ability.cost.CoinCost;
import open.batoru.data.ability.cost.DiscardCost;
import open.batoru.data.ability.cost.DownCost;
import open.batoru.data.ability.cost.EnerCost;
import open.batoru.data.ability.cost.ExceedCost;
import open.batoru.data.ability.cost.TrashCost;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Classifies Open!batoru abilities (ARTS, Spells, Action abilities, Assist LRIG Grow)
 * into structured cost + semantic effect profiles for tactical planning and scoring.
 * Pure static logic + safe live-API extractors (unit-testable without JavaFX).
 */
public final class AiAbilityClassifier {

    private static final Pattern POWER_OR_LESS = Pattern.compile("power\\s+(\\d+)\\s+or\\s+less");
    private static final Pattern POWER_OR_MORE = Pattern.compile("power\\s+(\\d+)\\s+or\\s+more");
    private static final Pattern POWER_PLUS = Pattern.compile("power\\s*[+＋]\\s*(\\d+)|[+＋](\\d{3,5})");
    private static final Pattern POWER_MINUS = Pattern.compile("power\\s*[-－]\\s*(\\d+)|[-－](\\d{3,5})");
    private static final Pattern LANCER_CAP = Pattern.compile("lancer\\s*\\([^)]*?(\\d{3,5})\\s+or\\s+less|ランサー[^）\\)]*?(\\d{3,5})以下");

    public static final class AbilityProfile {
        public final String rawDescription;
        public final String activeDescription;
        public final int enerCost;
        public final Map<CardColor, Integer> colorCosts;
        public final int coinCost;
        public final int discardCost;
        public final int exceedCost;
        public final boolean hasDownCost;
        public final boolean hasTrashCost;

        public final boolean isAssistGrow;
        public final boolean isArts;
        public final boolean isSpell;
        public final boolean hasRecollect;
        public final boolean recollectFulfilled;
        public final boolean isRecollectOnly;

        public final boolean drawsOrSearches;
        public final boolean rampsEner;
        public final boolean deploysSigni;
        public final boolean removesOppSigni;
        public final boolean disruptsOppLrig;
        public final boolean buffsOwnSigni;
        public final boolean grantsLancer;
        public final boolean grantsAssassin;
        public final boolean grantsDoubleCrush;
        public final boolean blocksDamageOrAttack;
        public final boolean healsOrAddsLife;
        public final boolean burnsOppEner;
        public final boolean recoversTrash;
        public final boolean addsLimitUpper;
        public final boolean attachesAcce;
        public final boolean movesEnerToHand;
        public final boolean targetsThisSigniOnly;
        public final boolean isHandCycleLoot;

        public final double maxTargetPower; // >0 if explicit "power N or less"
        public final double minTargetPower; // >0 if explicit "power N or more"
        public final double powerBuffDelta; // >0 if explicit "+N"
        public final double powerMinusDelta;// >0 if explicit "-N"
        public final double lancerPowerCap; // >0 if explicit "Lancer (SIGNI with power N or less)"

        public AbilityProfile(
                String rawDescription, String activeDescription,
                int enerCost, Map<CardColor, Integer> colorCosts,
                int coinCost, int discardCost, int exceedCost,
                boolean hasDownCost, boolean hasTrashCost,
                boolean isAssistGrow, boolean isArts, boolean isSpell,
                boolean hasRecollect, boolean recollectFulfilled, boolean isRecollectOnly,
                boolean drawsOrSearches, boolean rampsEner, boolean deploysSigni,
                boolean removesOppSigni, boolean disruptsOppLrig, boolean buffsOwnSigni,
                boolean grantsLancer, boolean grantsAssassin, boolean grantsDoubleCrush,
                boolean blocksDamageOrAttack, boolean healsOrAddsLife, boolean burnsOppEner,
                boolean recoversTrash, boolean addsLimitUpper,
                boolean attachesAcce, boolean movesEnerToHand, boolean targetsThisSigniOnly,
                boolean isHandCycleLoot,
                double maxTargetPower, double minTargetPower,
                double powerBuffDelta, double powerMinusDelta, double lancerPowerCap) {
            this.rawDescription = rawDescription != null ? rawDescription : "";
            this.activeDescription = activeDescription != null ? activeDescription : "";
            this.enerCost = Math.max(0, enerCost);
            this.colorCosts = colorCosts != null ? colorCosts : new EnumMap<>(CardColor.class);
            this.coinCost = Math.max(0, coinCost);
            this.discardCost = Math.max(0, discardCost);
            this.exceedCost = Math.max(0, exceedCost);
            this.hasDownCost = hasDownCost;
            this.hasTrashCost = hasTrashCost;
            this.isAssistGrow = isAssistGrow;
            this.isArts = isArts;
            this.isSpell = isSpell;
            this.hasRecollect = hasRecollect;
            this.recollectFulfilled = recollectFulfilled;
            this.isRecollectOnly = isRecollectOnly;
            this.drawsOrSearches = drawsOrSearches;
            this.rampsEner = rampsEner;
            this.deploysSigni = deploysSigni;
            this.removesOppSigni = removesOppSigni;
            this.disruptsOppLrig = disruptsOppLrig;
            this.buffsOwnSigni = buffsOwnSigni;
            this.grantsLancer = grantsLancer;
            this.grantsAssassin = grantsAssassin;
            this.grantsDoubleCrush = grantsDoubleCrush;
            this.blocksDamageOrAttack = blocksDamageOrAttack;
            this.healsOrAddsLife = healsOrAddsLife;
            this.burnsOppEner = burnsOppEner;
            this.recoversTrash = recoversTrash;
            this.addsLimitUpper = addsLimitUpper;
            this.attachesAcce = attachesAcce;
            this.movesEnerToHand = movesEnerToHand;
            this.targetsThisSigniOnly = targetsThisSigniOnly;
            this.isHandCycleLoot = isHandCycleLoot;
            this.maxTargetPower = maxTargetPower;
            this.minTargetPower = minTargetPower;
            this.powerBuffDelta = powerBuffDelta;
            this.powerMinusDelta = powerMinusDelta;
            this.lancerPowerCap = lancerPowerCap;
        }

        public boolean isNonStackableKeywordGrant() {
            return (grantsLancer || grantsAssassin || grantsDoubleCrush)
                    && !drawsOrSearches && !rampsEner && !removesOppSigni && !deploysSigni;
        }

        public boolean isResourceOrInfo() {
            return drawsOrSearches || rampsEner || recoversTrash || addsLimitUpper;
        }

        public boolean isCombatBuffOnly() {
            return (grantsLancer || grantsAssassin || grantsDoubleCrush)
                    && !drawsOrSearches && !rampsEner && !deploysSigni && !removesOppSigni;
        }
    }

    /**
     * Classifies a live Ability instance (inspects its costs, source card type, Recollect state, and description).
     */
    public static AbilityProfile classify(Ability ab) {
        if (ab == null) {
            return classifyText("", 0, null, 0, 0, 0, false, false, false, false, false, false, false);
        }
        String rawDesc = extractRawDescription(ab);
        boolean hasRec = false;
        boolean recOk = false;
        try {
            hasRec = ab.hasRecollect();
            recOk = hasRec && ab.isRecollectFulfilled();
        } catch (Exception ignored) {}

        boolean isArts = ab instanceof ARTSAbility;
        boolean isSpell = ab instanceof open.batoru.data.ability.SpellAbility;
        boolean isAssistGrow = false;
        CardIndex src = resolveSourceCardIndex(ab);
        if (src != null && src.getCardReference() != null) {
            CardType t = src.getCardReference().getType();
            if (t == CardType.LRIG_ASSIST) isAssistGrow = true;
            else if (t == CardType.ARTS) isArts = true;
            else if (t == CardType.SPELL) isSpell = true;
        }

        int enerCost = 0;
        Map<CardColor, Integer> colorCosts = new EnumMap<>(CardColor.class);
        int coinCost = 0;
        int discardCost = 0;
        int exceedCost = 0;
        boolean hasDown = false;
        boolean hasTrash = false;

        try {
            List<AbilityCostList> costLists = ab.getCostLists();
            if (costLists != null && !costLists.isEmpty()) {
                // Inspect primary (cheapest/first) cost list
                AbilityCostList primary = costLists.get(0);
                if (primary != null && primary.getDataArray() != null) {
                    for (AbilityCost c : primary.getDataArray()) {
                        if (c == null) continue;
                        if (c instanceof EnerCost) {
                            String cs = ((EnerCost) c).getCostString().getValue();
                            enerCost += parseEnerCostString(cs, colorCosts);
                        } else if (c instanceof CoinCost) {
                            coinCost += Math.max(1, c.getCostMinCount());
                        } else if (c instanceof DiscardCost) {
                            discardCost += Math.max(1, c.getCostMinCount());
                        } else if (c instanceof ExceedCost) {
                            exceedCost += Math.max(1, c.getCostMinCount());
                        } else if (c instanceof DownCost) {
                            hasDown = true;
                        } else if (c instanceof TrashCost) {
                            hasTrash = true;
                        }
                    }
                }
            }
            // For ARTS/Spell/Assist LRIG, card's own play cost is stored on IndexedInstance.getCost()
            if (enerCost == 0 && (isArts || isSpell || isAssistGrow) && src != null && src.getIndexedInstance() != null) {
                List<AbilityCostList> cardCosts = src.getIndexedInstance().getCost();
                if (cardCosts != null && !cardCosts.isEmpty() && cardCosts.get(0) != null
                        && cardCosts.get(0).getDataArray() != null) {
                    for (AbilityCost c : cardCosts.get(0).getDataArray()) {
                        if (c instanceof EnerCost) {
                            String cs = ((EnerCost) c).getCostString().getValue();
                            enerCost += parseEnerCostString(cs, colorCosts);
                        } else if (c instanceof CoinCost) {
                            coinCost += Math.max(1, c.getCostMinCount());
                        }
                    }
                }
            }
        } catch (Exception ignored) {}

        return classifyText(rawDesc, enerCost, colorCosts, coinCost, discardCost, exceedCost,
                hasDown, hasTrash, isAssistGrow, isArts, isSpell, hasRec, recOk);
    }

    /**
     * Pure text-and-cost classifier (100% unit-testable without JavaFX/live Game).
     */
    public static AbilityProfile classifyText(
            String rawDesc, int enerCost, Map<CardColor, Integer> colorCosts,
            int coinCost, int discardCost, int exceedCost,
            boolean hasDownCost, boolean hasTrashCost,
            boolean isAssistGrow, boolean isArts, boolean isSpell,
            boolean hasRecollect, boolean recollectFulfilled) {
        String raw = rawDesc != null ? rawDesc : "";
        boolean isRecOnly = AiBoardEvaluator.isRecollectOnlyDescription(raw);

        String active = raw;
        if (hasRecollect && !recollectFulfilled) {
            int recIdx = active.indexOf("&E");
            if (recIdx == 0) {
                active = "";
            } else if (recIdx > 0) {
                active = active.substring(0, recIdx);
            }
        }
        String t = active.toLowerCase();

        boolean movesEnerToHand = (t.contains("from your ener zone") || t.contains("エナゾーンから"))
                && (t.contains("to your hand") || t.contains("手札に加え"));

        // 0-net-card hand cycling / loot (e.g. WX26-P1-075 Billy the Kid @A #C:
        // "Discard up to 3 cards from your hand. Draw cards equal to the number of cards discarded this way.")
        boolean isHandCycleLoot = (t.contains("discard") || t.contains("捨て") || t.contains("舍弃"))
                && (t.contains("equal to the number of cards discarded")
                || t.contains("捨てたカードの枚数に等しい")
                || t.contains("舍弃的牌的张数相等")
                || (t.contains("discard up to") && t.contains("draw") && !t.contains("plus 1") && !t.contains("draw 2") && !t.contains("draw 5")));

        boolean draws = !isHandCycleLoot && (t.contains("draw") || t.contains("search your deck")
                || t.contains("look at") || (!movesEnerToHand && (t.contains("to your hand") || t.contains("手札に加え") || t.contains("加入手牌")))
                || t.contains("引く") || t.contains("カードを見る") || t.contains("抽"));

        boolean attachesAcce = (t.contains("attach") && (t.contains("acce") || t.contains("craft")))
                || t.contains("アクセ");

        boolean targetsThisSigniOnly = (t.contains("this signi gains") || t.contains("このシグニは"))
                && !t.contains("target 1 of your signi") && !t.contains("target up to");

        boolean ramps = t.contains("ener charge") || t.contains("into your ener")
                || t.contains("エナチャージ") || t.contains("エナゾーンに置");

        boolean deploys = t.contains("onto the field") || t.contains("put it onto")
                || t.contains("put them onto") || t.contains("場に出す");

        // NOTE: "can't attack" / "アタックできない" is strictly defensive (blocksDamageOrAttack),
        // NOT blocker removal! Classifying it as removesOppSigni caused defensive ARTS like
        // WX24-D2-08 Flaming Shield from Both Ends to fire during AI's OWN Attack-Pre!
        boolean removes = t.contains("banish") || t.contains("down it") || t.contains("down them")
                || t.contains("freeze") || t.contains("power -") || t.contains("gets -")
                || t.contains("return it to") || t.contains("return them to")
                || t.contains("into the trash")
                || t.contains("バニッシュ") || t.contains("ダウン") || t.contains("凍結")
                || t.contains("パワーを－") || t.contains("パワーを-");

        boolean oppLrig = t.contains("opponent's lrig") || t.contains("opposing lrig")
                || t.contains("lrig or signi") || t.contains("can't [[guard]]")
                || t.contains("can't guard") || t.contains("ガードできない");

        boolean grantsLancer = t.contains("lancer") || t.contains("ランサー");
        boolean grantsAssassin = t.contains("assassin") || t.contains("アサシン");
        boolean grantsDoubleCrush = t.contains("double crush") || t.contains("triple crush")
                || t.contains("ダブルクラッシュ");
        boolean buffs = grantsLancer || grantsAssassin || grantsDoubleCrush
                || t.contains("power +") || t.contains("gets +") || t.contains("shadow")
                || t.contains("パワーは＋") || t.contains("パワーを＋");

        boolean blocks = t.contains("you would be damaged") || t.contains("disable that attack")
                || t.contains("can't attack") || t.contains("cannot attack")
                || t.contains("aren't damaged") || t.contains("ダメージを受けない")
                || t.contains("アタックを無効");

        boolean heals = t.contains("life cloth") && (t.contains("put") || t.contains("add") || t.contains("recover") || t.contains("ライフクロス"));
        boolean burnsEner = (t.contains("opponent") && t.contains("ener") && t.contains("trash"))
                || t.contains("対戦相手のエナゾーン");
        boolean recoversTrash = t.contains("from your trash") || t.contains("トラッシュから");
        boolean limitUpper = t.contains("limit upper") || t.contains("リミットアッパー");

        double maxPwr = parseFirstNumber(POWER_OR_LESS, t);
        double minPwr = parseFirstNumber(POWER_OR_MORE, t);
        double plusDelta = parseFirstNumber(POWER_PLUS, t);
        double minusDelta = parseFirstNumber(POWER_MINUS, t);
        double lancerCap = parseFirstNumber(LANCER_CAP, t);

        return new AbilityProfile(
                raw, active, enerCost, colorCosts, coinCost, discardCost, exceedCost,
                hasDownCost, hasTrashCost, isAssistGrow, isArts, isSpell,
                hasRecollect, recollectFulfilled, isRecOnly,
                draws, ramps, deploys, removes, oppLrig, buffs,
                grantsLancer, grantsAssassin, grantsDoubleCrush,
                blocks, heals, burnsEner, recoversTrash, limitUpper,
                attachesAcce, movesEnerToHand, targetsThisSigniOnly, isHandCycleLoot,
                maxPwr, minPwr, plusDelta, minusDelta, lancerCap);
    }

    /**
     * Parses an Open!batoru Cost string (e.g. "RRX", "GG", "WBBXX") into total Ener count
     * and per-color counts.
     */
    public static int parseEnerCostString(String costStr, Map<CardColor, Integer> outColorCosts) {
        if (costStr == null || costStr.isEmpty()) return 0;
        int total = 0;
        for (int i = 0; i < costStr.length(); i++) {
            char ch = Character.toUpperCase(costStr.charAt(i));
            CardColor cc = null;
            switch (ch) {
                case 'W': cc = CardColor.WHITE; break;
                case 'R': cc = CardColor.RED; break;
                case 'B': cc = CardColor.BLUE; break;
                case 'G': cc = CardColor.GREEN; break;
                case 'K': cc = CardColor.BLACK; break;
                case 'X': case 'C': cc = CardColor.COLORLESS; break;
                default: break;
            }
            if (cc != null) {
                total++;
                if (outColorCosts != null) {
                    outColorCosts.merge(cc, 1, Integer::sum);
                }
            }
        }
        return total;
    }

    public static double parsePowerPlusDelta(String desc) {
        if (desc == null || desc.isEmpty()) return 0.0;
        return parseFirstNumber(POWER_PLUS, desc.toLowerCase());
    }

    public static double parsePowerMinusDelta(String desc) {
        if (desc == null || desc.isEmpty()) return 0.0;
        return parseFirstNumber(POWER_MINUS, desc.toLowerCase());
    }

    public static double parseLancerPowerCap(String desc) {
        if (desc == null || desc.isEmpty()) return 0.0;
        return parseFirstNumber(LANCER_CAP, desc.toLowerCase());
    }

    private static double parseFirstNumber(Pattern p, String text) {
        Matcher m = p.matcher(text);
        if (!m.find()) return 0.0;
        for (int g = 1; g <= m.groupCount(); g++) {
            String v = m.group(g);
            if (v != null && !v.isEmpty()) {
                try {
                    return Double.parseDouble(v);
                } catch (NumberFormatException ignored) {}
            }
        }
        return 0.0;
    }

    public static String extractRawDescription(Ability ab) {
        if (ab == null) return "";
        try {
            String cached = ab.getCachedAbilityDescription();
            if (cached != null && !cached.trim().isEmpty()) return cached;
        } catch (Exception ignored) {}
        try {
            String parsed = DescriptionParser.getAbilityDescription(ab);
            if (parsed != null && !parsed.trim().isEmpty()) return parsed;
        } catch (Exception ignored) {}
        try {
            CardIndex src = resolveSourceCardIndex(ab);
            if (src != null && src.getCardReference() != null && src.getCardReference().getDescription() != null) {
                return src.getCardReference().getDescription();
            }
        } catch (Exception ignored) {}
        return "";
    }

    public static CardIndex resolveSourceCardIndex(Ability ab) {
        if (ab == null) return null;
        try {
            CardIndex src = ab.getSourceCardIndex();
            if (src != null) return src;
            Game g = Game.getCurrentGame();
            if (g != null && g.getIndexRegistry() != null) {
                return g.getIndexRegistry().getIndex(ab.getSourceCardId());
            }
        } catch (Exception ignored) {}
        return null;
    }

    /**
     * Produces a concise, human- & LLM-readable action label (e.g. "Exchange Enhance [ARTS, 0E: Draw+LimitUp]").
     */
    public static String describeCompact(String cardName, AbilityProfile p) {
        String name = (cardName != null && !cardName.trim().isEmpty()) ? cardName.trim() : "Card";
        if (p == null) return name;

        String kind = p.isAssistGrow ? "AssistGrow"
                : (p.isArts ? "ARTS" : (p.isSpell ? "Spell" : "Act"));

        StringBuilder cost = new StringBuilder();
        cost.append(p.enerCost).append("E");
        if (p.coinCost > 0) cost.append("+").append(p.coinCost).append("C");
        if (p.discardCost > 0) cost.append("+Disc").append(p.discardCost);
        if (p.exceedCost > 0) cost.append("+Ex").append(p.exceedCost);
        if (p.hasDownCost) cost.append("+Down");

        List<String> tags = new ArrayList<>();
        if (p.blocksDamageOrAttack) tags.add("BlockDmg");
        if (p.removesOppSigni) {
            if (p.maxTargetPower > 0) tags.add("Rem<=" + (int) p.maxTargetPower);
            else if (p.minTargetPower > 0) tags.add("Rem>=" + (int) p.minTargetPower);
            else tags.add("Rem");
        }
        if (p.drawsOrSearches) tags.add("Draw");
        if (p.isHandCycleLoot) tags.add("Cycle");
        if (p.addsLimitUpper) tags.add("LimitUp");
        if (p.deploysSigni) tags.add("Deploy");
        if (p.rampsEner) tags.add("Ener+");
        if (p.movesEnerToHand && !p.drawsOrSearches) tags.add("Ener->Hand");
        if (p.attachesAcce) tags.add("Acce");
        if (p.recoversTrash) tags.add("Recover");
        if (p.grantsLancer) tags.add(p.lancerPowerCap > 0 ? ("Lancer<=" + (int) p.lancerPowerCap) : "Lancer");
        if (p.grantsAssassin) tags.add("Assassin");
        if (p.grantsDoubleCrush) tags.add("2xCrush");
        if (p.buffsOwnSigni && !p.grantsLancer && !p.grantsAssassin && !p.grantsDoubleCrush) {
            tags.add(p.powerBuffDelta > 0 ? ("+" + (int) p.powerBuffDelta) : "Buff");
        }
        if (p.disruptsOppLrig) tags.add("StopLRIG");
        if (p.healsOrAddsLife) tags.add("Heal");
        if (p.burnsOppEner) tags.add("BurnE");
        if (p.hasRecollect && !p.recollectFulfilled) tags.add("Recollect!");

        String eff = tags.isEmpty() ? "Effect" : String.join("+", tags.subList(0, Math.min(3, tags.size())));
        return name + " [" + kind + ", " + cost + ": " + eff + "]";
    }

    /**
     * Compact role summary for Deck Blueprint entries (no full card text bloat).
     */
    public static String summarizeCardRole(String name, String type, int level, String desc) {
        AbilityProfile p = classifyText(desc, 0, null, 0, 0, 0, false, false, false,
                "ARTS".equalsIgnoreCase(type), "SPELL".equalsIgnoreCase(type), false, true);
        List<String> tags = new ArrayList<>();
        if (name != null && name.toLowerCase().contains("servant")) tags.add("Guard");
        if (p.blocksDamageOrAttack) tags.add("DefBlock");
        if (p.removesOppSigni) tags.add("Rem");
        if (p.drawsOrSearches) tags.add("Draw");
        if (p.isHandCycleLoot) tags.add("Cycle");
        if (p.rampsEner) tags.add("Ener+");
        if (p.deploysSigni) tags.add("Deploy");
        if (p.attachesAcce) tags.add("Acce");
        if (p.addsLimitUpper) tags.add("LimitUp");
        if (p.grantsLancer) tags.add("Lancer");
        if (p.grantsAssassin) tags.add("Assassin");
        if (p.grantsDoubleCrush) tags.add("2xCrush");
        if (p.buffsOwnSigni && !p.grantsLancer && !p.grantsAssassin && !p.grantsDoubleCrush) tags.add("Buff");
        if (p.recoversTrash) tags.add("Recover");
        return tags.isEmpty() ? "" : String.join("/", tags.subList(0, Math.min(3, tags.size())));
    }

    private AiAbilityClassifier() {}
}
