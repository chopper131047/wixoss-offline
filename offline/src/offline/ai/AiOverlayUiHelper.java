package offline.ai;

import javafx.scene.Node;
import javafx.scene.Parent;
import javafx.scene.control.Button;
import javafx.scene.control.CheckBox;
import javafx.scene.control.Labeled;
import javafx.scene.control.ScrollPane;
import javafx.scene.input.MouseButton;
import javafx.scene.input.MouseEvent;
import javafx.scene.layout.HBox;
import javafx.scene.text.Text;
import offline.ai.AiDecisionProvider.AiCardOption;
import offline.ai.AiDecisionProvider.PromptKind;
import offline.ai.AiStateSerializer.AiBoardSnapshot;
import open.batoru.core.Deck.DeckType;
import open.batoru.core.Game;
import open.batoru.core.gameplay.CardIndex;
import open.batoru.core.gameplay.EffectBucket;
import open.batoru.core.gameplay.GameConst.CardLocation;
import open.batoru.core.gameplay.GameConst.GamePhase;
import open.batoru.core.gameplay.GameConst.SIGNIZonePosition;
import open.batoru.core.gameplay.control.PlayerControl;
import open.batoru.core.gameplay.pickers.CardPicker;
import open.batoru.core.gameplay.pickers.ConditionHandler;
import open.batoru.core.gameplay.pickers.PickValidator;
import open.batoru.core.gameplay.pickers.Picker;
import open.batoru.core.gameplay.pickers.TargetFilter;
import open.batoru.core.gameplay.pickers.TargetFilter.TargetHint;
import open.batoru.data.Card;
import open.batoru.data.CardConst.CardColor;
import open.batoru.data.ability.Ability;
import open.batoru.data.ability.AbilityConst.ChoiceLogic;
import open.batoru.game.FieldZone;
import open.batoru.game.FieldZoneEnerGroup;
import open.batoru.game.GameField;
import open.batoru.game.PlayerField;
import open.batoru.game.ZoneSIGNI;
import open.batoru.game._3d.Card3D;
import open.batoru.game._3d.EnerColor;
import open.batoru.game.overlay.window.OverlayWindow;
import open.batoru.game.overlay.window.OverlayWindowCardList;
import open.batoru.game.overlay.window.OverlayWindowChoice;
import open.batoru.game.overlay.window.OverlayWindowEffectReorder;
import open.batoru.ui.UI;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Set;

/**
 * Stateless JavaFX UI inspection, candidate filtering, subset search, prompt/target inference,
 * and reflection helpers used by {@link AiOverlayResolver}.
 */
public final class AiOverlayUiHelper {

    private AiOverlayUiHelper() {}

    // ==================== Window Discovery & Diagnostics ====================

    @SuppressWarnings("unchecked")
    public static String describeActiveUiState(PlayerControl pc, boolean pcLocked, boolean aqBusy) {
        try {
            Field f = OverlayWindow.class.getDeclaredField("displayedWindows");
            f.setAccessible(true);
            Map<String, OverlayWindow> map = (Map<String, OverlayWindow>) f.get(null);
            Picker<?> picker = (pc != null) ? pc.getCurrentPicker() : null;
            List<OverlayWindow> actionable = getDisplayedWindows();
            if (actionable.isEmpty() && picker == null) return null;

            StringBuilder sb = new StringBuilder();
            sb.append("pcLocked=").append(pcLocked).append(", aqBusy=").append(aqBusy);
            sb.append(", picker=").append(picker != null
                    ? (picker.getClass().getSimpleName() + "(locked=" + isPickerLocked(picker) + ")") : "null");
            sb.append(", rawWindows=[");
            if (map != null) {
                boolean first = true;
                for (Map.Entry<String, OverlayWindow> e : map.entrySet()) {
                    if (!first) sb.append("; ");
                    first = false;
                    OverlayWindow w = e.getValue();
                    if (w == null) {
                        sb.append(e.getKey()).append("=null");
                        continue;
                    }
                    Boolean isInfo = getField(w, "isInformationWindow", Boolean.class);
                    sb.append(e.getKey()).append(":").append(w.getClass().getSimpleName())
                      .append("(vis=").append(w.isVisible())
                      .append(",locked=").append(w.isLocked())
                      .append(",info=").append(isInfo)
                      .append(",btns=").append(w.getTotalButtons()).append("{");
                    for (int i = 0; i < w.getTotalButtons(); i++) {
                        try {
                            Button b = w.getButton(i);
                            if (i > 0) sb.append(",");
                            sb.append(i).append(":").append(b.getText())
                              .append("(v=").append(b.isVisible()).append(",d=").append(b.isDisabled()).append(")");
                        } catch (Exception ex) {
                            sb.append(i).append(":err");
                        }
                    }
                    sb.append("})");
                }
            }
            sb.append("]");
            return sb.toString();
        } catch (Exception e) {
            return "diag-error: " + e;
        }
    }

    @SuppressWarnings("unchecked")
    public static List<OverlayWindow> getDisplayedWindows() {
        try {
            Field f = OverlayWindow.class.getDeclaredField("displayedWindows");
            f.setAccessible(true);
            Map<String, OverlayWindow> map = (Map<String, OverlayWindow>) f.get(null);
            if (map == null || map.isEmpty()) return Collections.emptyList();
            List<OverlayWindow> out = new ArrayList<>();
            for (OverlayWindow w : map.values()) {
                if (w != null && w.isVisible()) {
                    // Skip pure information-only windows and picker-linked companion OverlayWindowCardList
                    // (e.g. ActionManualTargetCard from Looked/Trash opens BOTH OverlayWindowCard + companion OverlayWindowCardList)
                    Boolean isInfo = getField(w, "isInformationWindow", Boolean.class);
                    if (Boolean.TRUE.equals(isInfo)) continue;
                    if (w instanceof OverlayWindowCardList && ((OverlayWindowCardList) w).getPicker() != null) continue;
                    out.add(w);
                }
            }
            return out;
        } catch (Exception e) {
            return Collections.emptyList();
        }
    }

    // ==================== Candidate Filtering & Subset Search ====================

    static List<Card3D> collectValidCandidates(List<Card3D> source, PickValidator<Card3D> validator,
                                               ConditionHandler<CardIndex> condition, int minPicks) {
        List<Card3D> byValidator = new ArrayList<>();
        for (Card3D c3d : source) {
            if (c3d == null) continue;
            if (passesValidatorOnly(c3d, validator)) {
                byValidator.add(c3d);
            }
        }
        if (condition == null) return byValidator;

        // First try applying condition per single card; if that leaves enough cards, use it.
        // If condition is a multi-card group check (e.g. list.size() == 2 && different colors),
        // single-card check rejects everyone -> keep validator-passing candidates for subset selection!
        List<Card3D> byBoth = new ArrayList<>();
        for (Card3D c3d : byValidator) {
            if (passesConditionSingle(c3d, condition)) {
                byBoth.add(c3d);
            }
        }
        int needed = Math.max(1, minPicks);
        return (byBoth.size() >= needed) ? byBoth : byValidator;
    }

    static List<Integer> adjustForChoiceLogic(List<Integer> chosen, int validCount,
                                              int minPicks, int maxPicks, ChoiceLogic logic) {
        if (logic != ChoiceLogic.BOOLEAN || minPicks > 0 || maxPicks <= 1) {
            return chosen;
        }
        if (chosen.isEmpty() || chosen.size() == maxPicks) {
            return chosen;
        }
        // ChoiceLogic.BOOLEAN with minPicks==0 allows ONLY 0 or maxPicks (half-picking disables Confirm!)
        if (validCount < maxPicks) {
            return Collections.emptyList();
        }
        List<Integer> padded = new ArrayList<>(chosen);
        for (int i = 0; i < validCount && padded.size() < maxPicks; i++) {
            if (!padded.contains(i)) padded.add(i);
        }
        return padded;
    }

    static List<Card3D> findValidCardSubset(List<Card3D> candidates, ConditionHandler<CardIndex> condition, int size) {
        if (candidates == null || condition == null || size <= 0 || candidates.size() < size) return null;
        // For pairs (size <= 2, e.g. One Form Divided into Many Guard from 23+ Ener cards), search ALL candidates!
        // For size >= 3, prioritize distinct cards (Guard, colors, levels) into the first 24 candidates.
        List<Card3D> ordered = (size <= 2 || candidates.size() <= 24) ? candidates : prioritizeDiverseCandidates(candidates);
        int limit = (size <= 2) ? ordered.size() : Math.min(ordered.size(), 24);
        List<Card3D> current = new ArrayList<>(size);
        List<CardIndex> currentIdx = new ArrayList<>(size);
        int[] checks = new int[]{size <= 2 ? 2500 : 1200};
        if (searchSubset(ordered, limit, size, 0, condition, current, currentIdx, checks)) {
            return current;
        }
        return null;
    }

    /** Brings Guard cards and distinct colors/levels to the front so bounded subset search never misses them. */
    private static List<Card3D> prioritizeDiverseCandidates(List<Card3D> candidates) {
        List<Card3D> front = new ArrayList<>();
        List<Card3D> rest = new ArrayList<>();
        Set<String> seenKeys = new HashSet<>();
        for (Card3D c3d : candidates) {
            if (c3d == null || c3d.getCardIndex() == null || c3d.getCardIndex().getCardReference() == null) {
                rest.add(c3d);
                continue;
            }
            Card ref = c3d.getCardIndex().getCardReference();
            String key = (ref.canGuard() ? "G:" : "") + (ref.getColor() != null ? ref.getColor().toString() : "X") + ":" + ref.getLevel();
            if (ref.canGuard() || seenKeys.add(key)) {
                front.add(c3d);
            } else {
                rest.add(c3d);
            }
        }
        front.addAll(rest);
        return front;
    }

    private static boolean searchSubset(List<Card3D> candidates, int limit, int targetSize, int start,
                                        ConditionHandler<CardIndex> condition,
                                        List<Card3D> cur, List<CardIndex> curIdx, int[] checks) {
        if (cur.size() == targetSize) {
            checks[0]--;
            try {
                return condition.isValid(curIdx);
            } catch (Exception e) {
                return false;
            }
        }
        if (checks[0] <= 0) return false;
        for (int i = start; i < limit && (limit - i) >= (targetSize - cur.size()); i++) {
            Card3D c3d = candidates.get(i);
            CardIndex ci = c3d.getCardIndex();
            if (ci == null) continue;
            cur.add(c3d);
            curIdx.add(ci);
            if (searchSubset(candidates, limit, targetSize, i + 1, condition, cur, curIdx, checks)) {
                return true;
            }
            cur.remove(cur.size() - 1);
            curIdx.remove(curIdx.size() - 1);
            if (checks[0] <= 0) return false;
        }
        return false;
    }

    static Card3D getCardEntryCard(Node n) {
        Card3D entryCard = getField(n, "card3D", Card3D.class);
        if (entryCard == null) entryCard = getField(n, "card", Card3D.class);
        return entryCard;
    }

    static void clickCardEntryForCard(HBox contentBox, Card3D card) {
        if (contentBox == null || card == null) return;
        for (Node n : contentBox.getChildren()) {
            if (getCardEntryCard(n) == card) {
                fireClick(n);
                return;
            }
        }
    }

    static void clearCardListSelections(OverlayWindowCardList w, HBox contentBox) {
        if (w == null || contentBox == null) return;
        for (Card3D c : new ArrayList<>(w.getPickedList())) {
            clickCardEntryForCard(contentBox, c);
        }
    }

    static void clearCardPickerSelections(CardPicker picker) {
        if (picker == null) return;
        for (Card3D c : new ArrayList<>(picker.getPickedList())) {
            picker.pick(c);
        }
    }

    private static boolean passesValidatorOnly(Card3D c3d, PickValidator<Card3D> validator) {
        try {
            return validator == null || validator.isPickValid(c3d);
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean passesConditionSingle(Card3D c3d, ConditionHandler<CardIndex> condition) {
        try {
            if (condition == null) return true;
            CardIndex ci = c3d.getCardIndex();
            return ci != null && condition.isValid(Collections.singletonList(ci));
        } catch (Exception e) {
            return false;
        }
    }

    // ==================== Field Collectors & Target Tracking ====================

    static List<Card3D> collectAllFieldAndHandCards() {
        List<Card3D> out = new ArrayList<>();
        try {
            GameField gf = UI.getTabGame().getFieldScene().getGameField();
            collectPlayerCards(gf.getBottomPlayerField(), out);
            collectPlayerCards(gf.getTopPlayerField(), out);
        } catch (Exception ignored) {}
        return out;
    }

    private static void collectPlayerCards(PlayerField pf, List<Card3D> out) {
        if (pf == null) return;
        if (pf.getHand() != null) out.addAll(pf.getHand().getZoneCardList());
        for (SIGNIZonePosition pos : SIGNIZonePosition.values()) {
            ZoneSIGNI zs = pf.getSIGNIZone(pos);
            if (zs != null) out.addAll(zs.getZoneCardList());
        }
        if (pf.getLRIGZone() != null) out.addAll(pf.getLRIGZone().getZoneCardList());
        if (pf.getLRIGAssistZoneLeft() != null) out.addAll(pf.getLRIGAssistZoneLeft().getZoneCardList());
        if (pf.getLRIGAssistZoneRight() != null) out.addAll(pf.getLRIGAssistZoneRight().getZoneCardList());
        if (pf.getEnerZone() != null) out.addAll(pf.getEnerZone().getZoneCardList());
        if (pf.getLookZone() != null) out.addAll(pf.getLookZone().getZoneCardList());
        if (pf.getRevealZone() != null) out.addAll(pf.getRevealZone().getZoneCardList());
        if (pf.getTrashZone(DeckType.MAIN) != null) out.addAll(pf.getTrashZone(DeckType.MAIN).getZoneCardList());
        if (pf.getTrashZone(DeckType.LRIG) != null) out.addAll(pf.getTrashZone(DeckType.LRIG).getZoneCardList());
        if (pf.getLifeClothZone() != null) out.addAll(pf.getLifeClothZone().getZoneCardList());
    }

    static List<FieldZone> collectAllSigniZones() {
        List<FieldZone> out = new ArrayList<>(6);
        try {
            GameField gf = UI.getTabGame().getFieldScene().getGameField();
            for (SIGNIZonePosition pos : SIGNIZonePosition.values()) {
                out.add(gf.getBottomPlayerField().getSIGNIZone(pos));
            }
            for (SIGNIZonePosition pos : SIGNIZonePosition.values()) {
                out.add(gf.getTopPlayerField().getSIGNIZone(pos));
            }
        } catch (Exception ignored) {}
        return out;
    }

    static void recordDefenseTargetIfOpponent(AiBoardSnapshot state, AiCardOption opt, Card3D c3d) {
        if (state == null || opt == null || opt.isOwnCard) return;
        if (!state.ownTurn || state.phase == GamePhase.ATTACK_DEF) {
            if (c3d != null && c3d.getCardIndex() != null) {
                AiStateSerializer.recordNeutralizedOppCard(state.turnCount, c3d.getCardIndex().getId());
            }
        }
    }

    static void recordDefenseTargetIfOpponentCard(AiBoardSnapshot state, Card3D c3d) {
        if (state == null || c3d == null || c3d.getCardIndex() == null) return;
        if (!state.ownTurn || state.phase == GamePhase.ATTACK_DEF) {
            AiCardOption opt = AiStateSerializer.toCardOption(0, c3d, c3d.getCardIndex());
            if (!opt.isOwnCard) {
                AiStateSerializer.recordNeutralizedOppCard(state.turnCount, c3d.getCardIndex().getId());
            }
        }
    }

    static void recordAttachTargetIfOwnSigni(AiBoardSnapshot state, TargetHint hint, AiCardOption opt) {
        if (hint != TargetHint.ATTACH || opt == null || !opt.isOwnCard) return;
        if (opt.location == CardLocation.SIGNI_LEFT
                || opt.location == CardLocation.SIGNI_CENTER
                || opt.location == CardLocation.SIGNI_RIGHT) {
            AiStateSerializer.recordPendingAttachTarget(state, opt);
        } else {
            // Step 2 (choosing the Acce card itself from LRIG Deck / Deck / Hand / Trash) completed
            AiStateSerializer.clearPendingAttachTarget();
        }
    }

    // ==================== Prompt & Target Hint Inference ====================

    static PromptKind inferPromptKind(String title, String desc, PromptKind fallback) {
        String combined = (title + " " + desc).toLowerCase();
        if (combined.contains("mulligan") || combined.contains("redraw") || combined.contains("replace")) return PromptKind.MULLIGAN;
        if (combined.contains("ener charge") || combined.contains("put into ener") || combined.contains("ener zone")) return PromptKind.ENER_CHARGE;
        if (combined.contains("search") || combined.contains("look at") || combined.contains("add") && combined.contains("to your hand")) return PromptKind.SEARCH_DECK;
        if (combined.contains("discard")) return PromptKind.DISCARD;
        if (combined.contains("exceed")) return PromptKind.EXCEED;
        if (combined.contains("guard")) return PromptKind.GUARD_YES_NO;
        return fallback;
    }

    static String enrichWithResolvingAbilityDesc(String desc) {
        String base = desc != null ? desc : "";
        try {
            Ability ab = EffectBucket.getCurrentResolvingAbility();
            if (ab == null) ab = EffectBucket.getLastAbility();
            if (ab != null) {
                String abDesc = AiAbilityClassifier.extractRawDescription(ab);
                if (abDesc != null && !abDesc.isEmpty() && !base.contains(abDesc)) {
                    return base.isEmpty() ? abDesc : (base + " | " + abDesc);
                }
            }
        } catch (Exception ignored) {}
        return base;
    }

    public static boolean isRiseBasePicker(String title, String desc, List<AiCardOption> validOpts) {
        if (validOpts == null || validOpts.isEmpty()) return false;
        for (AiCardOption o : validOpts) {
            if (!o.isOwnCard || !AiBoardEvaluator.isSigniFieldLocation(o.location)) {
                return false;
            }
        }
        String s = ((title != null ? title : "") + " " + (desc != null ? desc : "")).toLowerCase();
        if (s.contains("rise") || s.contains("ライズ")) {
            return true;
        }
        try {
            Game g = Game.getCurrentGame();
            if (g != null && g.getActionQueue() != null) {
                @SuppressWarnings("unchecked")
                NavigableMap<Integer, Object> waiting = getField(g.getActionQueue(), "waitingActions", NavigableMap.class);
                if (waiting != null && !waiting.isEmpty()) {
                    Object activeAction = waiting.firstEntry().getValue();
                    if (activeAction != null && activeAction.getClass().getSimpleName().contains("PutOnFieldSIGNI")) {
                        return true;
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    @SuppressWarnings("unchecked")
    static TargetHint getActiveActionTargetHint() {
        try {
            Game g = Game.getCurrentGame();
            if (g == null || g.getActionQueue() == null) return null;
            NavigableMap<Integer, Object> waiting = getField(g.getActionQueue(), "waitingActions", NavigableMap.class);
            if (waiting == null || waiting.isEmpty()) return null;
            Object activeAction = waiting.firstEntry().getValue();
            if (activeAction == null) return null;
            TargetFilter tf = getField(activeAction, "filter", TargetFilter.class);
            return (tf != null) ? tf.getHintTargetType() : null;
        } catch (Exception ignored) {
            return null;
        }
    }

    static TargetHint inferTargetHint(String title, String desc) {
        String s = (title + " " + desc).toLowerCase();
        // Putting cards under a SIGNI (e.g. WX26-P1-105 Code Eat Sesame Oil: "put them under this SIGNI")
        if (s.contains("under this signi") || s.contains("put them under") || s.contains("put it under")
                || s.contains("の下に置") || s.contains("放置到这只精灵的下面") || s.contains("放到这只精灵的下面")) {
            return TargetHint.UNDER;
        }
        // Hand-to-deck return (e.g. WX25-P1-046 Exchange Enhance: "from your hand on the bottom of your deck")
        if ((s.contains("from your hand") || s.contains("手札から") || s.contains("从你的手牌"))
                && (s.contains("bottom") || s.contains("一番下") || s.contains("最下面"))) {
            return TargetHint.BOTTOM;
        }
        // Bug 2.1 fix: prioritize explicit hand/deck pickup phrases BEFORE trash/discard/down/bottom
        if (s.contains("to your hand") || s.contains("to the hand") || s.contains("手札に加え") || s.contains("加入手牌")) {
            return TargetHint.HAND;
        }
        if (s.contains("bottom of your deck") || s.contains("on the bottom") || s.contains("一番下に置") || s.contains("牌组最下面")) {
            return TargetHint.BOTTOM;
        }
        if (s.contains("attach") || s.contains("acce") || s.contains("アクセ") || s.contains("附属")) return TargetHint.ATTACH;
        if (s.contains("banish") || s.contains("バニッシュ")) return TargetHint.BANISH;
        if (s.contains("freeze") || s.contains("凍結")) return TargetHint.FREEZE;
        if (s.contains("down") || s.contains("ダウン")) return TargetHint.DOWN;
        if (s.contains("trash") || s.contains("トラッシュ")) return TargetHint.TRASH;
        if (s.contains("hand") || s.contains("手札")) return TargetHint.HAND;
        if (s.contains("field") || (s.contains("put") && s.contains("signi")) || s.contains("場に出す")) return TargetHint.FIELD;
        if (s.contains("rise") || s.contains("ライズ")) return TargetHint.RISE;
        if (s.contains("power")) return s.contains("-") ? TargetHint.MINUS : TargetHint.PLUS;
        return null;
    }

    static PromptKind refinePromptKind(PromptKind kind, List<AiCardOption> validOpts) {
        if (validOpts == null || validOpts.isEmpty()) return kind;
        boolean allLookedOrDeck = true;
        for (AiCardOption o : validOpts) {
            if (o.location != CardLocation.LOOKED && o.location != CardLocation.DECK_MAIN) {
                allLookedOrDeck = false;
                break;
            }
        }
        if (allLookedOrDeck && kind == PromptKind.DISCARD) {
            return PromptKind.SEARCH_DECK;
        }
        return kind;
    }

    static TargetHint refineTargetHint(TargetHint hint, String title, String desc, List<AiCardOption> validOpts) {
        if (validOpts == null || validOpts.isEmpty()) return hint;
        boolean allLookedOrDeck = true;
        for (AiCardOption o : validOpts) {
            if (o.location != CardLocation.LOOKED && o.location != CardLocation.DECK_MAIN) {
                allLookedOrDeck = false;
                break;
            }
        }
        if (allLookedOrDeck && (hint == null || hint == TargetHint.TRASH || hint == TargetHint.DISCARD)) {
            String s = ((title != null ? title : "") + " " + (desc != null ? desc : "")).toLowerCase();
            if (s.contains("hand") || s.contains("reveal") || s.contains("add") || s.contains("手札") || s.contains("公開") || s.isEmpty()) {
                return TargetHint.HAND;
            }
        }
        // If all valid targets are in HAND and prompt says bottom/deck/order (e.g. Exchange Enhance returnToDeckOrdered), use TargetHint.BOTTOM
        boolean allHand = true;
        boolean allTrash = true;
        for (AiCardOption o : validOpts) {
            if (o.location != CardLocation.HAND) allHand = false;
            if (o.location != CardLocation.TRASH) allTrash = false;
        }
        if (allHand) {
            String s = ((title != null ? title : "") + " " + (desc != null ? desc : "")).toLowerCase();
            if (s.contains("bottom") || s.contains("deck") || s.contains("order")
                    || s.contains("一番下") || s.contains("デッキ") || s.contains("順番")
                    || s.contains("最下面") || s.contains("顺序")) {
                return TargetHint.BOTTOM;
            }
        }
        if (allTrash) {
            String s = ((title != null ? title : "") + " " + (desc != null ? desc : "")).toLowerCase();
            if (s.contains("under") || s.contains("の下に") || s.contains("下面")) {
                return TargetHint.UNDER;
            }
        }
        return hint;
    }

    /**
     * Bug 2.2 fix: detects optional Bet / Cost-Reduction prompts (UI_GAME_WINDOW_PAY_TITLE_REDUCTION
     * and UI_GAME_WINDOW_PAY_TITLE_BET across EN/JP/ES/ZH) such as WX26-P1-003 Heated Headlong Rush,
     * without matching generic "Multiple costs available" or "Pay additional cost?" prompts.
     */
    static boolean looksLikeCostReductionPrompt(String title, String desc, String alias) {
        String combined = ((title != null ? title : "") + " "
                + (desc != null ? desc : "") + " "
                + (alias != null ? alias : "")).toLowerCase();
        boolean mentionsBetOrReduce = combined.contains("reduction") || combined.contains("reduce")
                || combined.contains("use bet") || combined.contains("bet?") || combined.contains("apostar")
                || combined.contains("reductor") || combined.contains("ベット")
                || combined.contains("軽減") || combined.contains("减免") || combined.contains("下注");
        if (!mentionsBetOrReduce) return false;
        // If description explicitly grants a non-reduction bonus effect (e.g. "if you bet, draw/banish"), allow Bet!
        boolean hasExtraBetEffect = (combined.contains("if you bet") || combined.contains("ベットしていた場合"))
                && !combined.contains("reduce") && !combined.contains("reduction")
                && !combined.contains("軽減") && !combined.contains("減") && !combined.contains("减");
        return !hasExtraBetEffect;
    }

    // ==================== JavaFX & Reflection Helpers ====================

    static CardColor getPrimaryEnerGroupColor(FieldZoneEnerGroup g) {
        if (g == null || g.getEnerColorsList() == null || g.getEnerColorsList().isEmpty()) return CardColor.COLORLESS;
        for (EnerColor ec : g.getEnerColorsList()) {
            if (ec != null && ec.getColor() != null && ec.getColor() != CardColor.COLORLESS) {
                return ec.getColor();
            }
        }
        return CardColor.COLORLESS;
    }

    static String extractNodeText(Node node) {
        if (node == null) return "";
        StringBuilder sb = new StringBuilder();
        collectNodeText(node, sb);
        return sb.toString().trim();
    }

    private static void collectNodeText(Node node, StringBuilder sb) {
        if (node == null) return;
        if (node instanceof Text) {
            String t = ((Text) node).getText();
            if (t != null && !t.isEmpty()) {
                if (sb.length() > 0) sb.append(' ');
                sb.append(t.trim());
            }
            return;
        }
        if (node instanceof Labeled) {
            String t = ((Labeled) node).getText();
            if (t != null && !t.isEmpty()) {
                if (sb.length() > 0) sb.append(' ');
                sb.append(t.trim());
            }
            return;
        }
        if (node instanceof ScrollPane) {
            collectNodeText(((ScrollPane) node).getContent(), sb);
            return;
        }
        if (node instanceof Parent) {
            for (Node child : ((Parent) node).getChildrenUnmodifiable()) {
                collectNodeText(child, sb);
            }
        }
    }

    static void collectCheckBoxes(Node node, List<CheckBox> outBoxes, List<String> outLabels) {
        if (node == null) return;
        if (node instanceof CheckBox) {
            CheckBox cb = (CheckBox) node;
            if (!cb.isDisabled()) {
                outBoxes.add(cb);
                outLabels.add(cb.getText() != null ? cb.getText() : ("Mode " + outBoxes.size()));
            }
            return;
        }
        if (node instanceof ScrollPane) {
            collectCheckBoxes(((ScrollPane) node).getContent(), outBoxes, outLabels);
            return;
        }
        if (node instanceof Parent) {
            for (Node child : ((Parent) node).getChildrenUnmodifiable()) {
                collectCheckBoxes(child, outBoxes, outLabels);
            }
        }
    }

    static void fireClick(Node n) {
        if (n == null) return;
        MouseEvent evt = new MouseEvent(MouseEvent.MOUSE_CLICKED, 1, 1, 1, 1,
                MouseButton.PRIMARY, 1, false, false, false, false,
                true, false, false, true, false, true, null);
        n.fireEvent(evt);
    }

    static boolean isClickableButton(Button b) {
        return b != null && b.isVisible() && !b.isDisabled();
    }

    static boolean hasAnyClickableButton(OverlayWindow w) {
        if (w == null) return false;
        for (int i = 0; i < w.getTotalButtons(); i++) {
            try {
                if (isClickableButton(w.getButton(i))) return true;
            } catch (Exception ignored) {}
        }
        return isClickableButton(w.getConfirmButton());
    }

    static boolean isWindowLockedForInput(OverlayWindow w) {
        if (w == null) return true;
        if (w instanceof OverlayWindowEffectReorder) {
            Boolean subLocked = getField(w, "isLocked", Boolean.class);
            if (Boolean.TRUE.equals(subLocked)) return true;
        }
        if (!w.isLocked()) return false;
        // OverlayWindowChoice.lockOptions() sets isLocked=true while keeping buttonNo (or confirmButton) enabled
        if (w instanceof OverlayWindowChoice && hasAnyClickableButton(w)) {
            return false;
        }
        return true;
    }

    static boolean fireConfirmIfEnabled(OverlayWindow w, String tag) {
        if (w == null) return false;
        Button b = w.getConfirmButton();
        if (b != null && !b.isDisabled() && b.isVisible()) {
            log("Confirm -> " + tag);
            b.fire();
            return true;
        }
        return false;
    }

    static boolean fireFirstEnabledButton(OverlayWindow w) {
        if (w == null) return false;
        for (int i = 0; i < w.getTotalButtons(); i++) {
            Button b = w.getButton(i);
            if (b != null && !b.isDisabled() && b.isVisible()) {
                log("FallbackButton[" + i + "] -> " + w.getClass().getSimpleName());
                b.fire();
                return true;
            }
        }
        return fireConfirmIfEnabled(w, "FallbackConfirm");
    }

    static PlayerControl getPlayerControl() {
        Game g = Game.getCurrentGame();
        return g != null ? g.getPlayerControl() : null;
    }

    static boolean isPickerLocked(Picker<?> p) {
        Boolean b = getField(p, "isLocked", Boolean.class);
        return Boolean.TRUE.equals(b);
    }

    static int getPickerInt(Picker<?> p, String fieldName, int def) {
        Integer v = getField(p, fieldName, Integer.class);
        return v != null ? v : def;
    }

    static String readDescriptionText(OverlayWindow w) {
        try {
            Text t = getField(w, "textDescription", Text.class);
            return (t != null && t.getText() != null) ? t.getText() : "";
        } catch (Exception e) {
            return "";
        }
    }

    @SuppressWarnings("unchecked")
    static <T> T getField(Object obj, String name, Class<T> type) {
        Class<?> cls = obj.getClass();
        while (cls != null) {
            try {
                Field f = cls.getDeclaredField(name);
                f.setAccessible(true);
                Object v = f.get(obj);
                if (v != null && type.isInstance(v)) return (T) v;
                return null;
            } catch (NoSuchFieldException e) {
                cls = cls.getSuperclass();
            } catch (Exception e) {
                return null;
            }
        }
        return null;
    }

    static String safeStr(String s) {
        return s != null ? s : "";
    }

    static void log(String msg) {
        System.out.println("[AI] " + msg);
    }
}
