package offline.ai;

import javafx.scene.Node;
import javafx.scene.control.Button;
import javafx.scene.control.CheckBox;
import javafx.scene.input.MouseButton;
import javafx.scene.input.MouseEvent;
import javafx.scene.layout.HBox;
import javafx.scene.layout.VBox;
import offline.ai.AiDecisionProvider.AiCardOption;
import offline.ai.AiDecisionProvider.AiPromptContext;
import offline.ai.AiDecisionProvider.AiZoneOption;
import offline.ai.AiDecisionProvider.PromptKind;
import offline.ai.AiStateSerializer.AiBoardSnapshot;
import offline.ai.AiStateSerializer.LaneSnapshot;
import open.batoru.core.Deck.DeckType;
import open.batoru.core.Game;
import open.batoru.core.gameplay.CardIndex;
import open.batoru.core.gameplay.GameConst.SIGNIZonePosition;
import open.batoru.core.gameplay.control.PlayerControl;
import open.batoru.core.gameplay.pickers.CardPicker;
import open.batoru.core.gameplay.pickers.ConditionHandler;
import open.batoru.core.gameplay.pickers.EnerColorPicker;
import open.batoru.core.gameplay.pickers.PickValidator;
import open.batoru.core.gameplay.pickers.Picker;
import open.batoru.core.gameplay.pickers.TargetFilter.TargetHint;
import open.batoru.core.gameplay.pickers.ZonePicker;
import open.batoru.data.Card;
import open.batoru.data.CardConst.CardColor;
import open.batoru.data.ability.Ability;
import open.batoru.game.FieldZone;
import open.batoru.game.FieldZoneEnerGroup;
import open.batoru.game.GameField;
import open.batoru.game.PlayerField;
import open.batoru.game.ZoneSIGNI;
import open.batoru.game._3d.Card3D;
import open.batoru.game._3d.EnerColor;
import open.batoru.game.overlay.window.OverlayWindow;
import open.batoru.game.overlay.window.OverlayWindowCard;
import open.batoru.game.overlay.window.OverlayWindowCardCatalog;
import open.batoru.game.overlay.window.OverlayWindowCardList;
import open.batoru.game.overlay.window.OverlayWindowChoice;
import open.batoru.game.overlay.window.OverlayWindowChoiceByRef;
import open.batoru.game.overlay.window.OverlayWindowChoiceCost;
import open.batoru.game.overlay.window.OverlayWindowChoiceDistribute;
import open.batoru.game.overlay.window.OverlayWindowChoiceEffect;
import open.batoru.game.overlay.window.OverlayWindowChoiceMode;
import open.batoru.game.overlay.window.OverlayWindowEffectActivateAction;
import open.batoru.game.overlay.window.OverlayWindowEffectDecideLifeBurst;
import open.batoru.game.overlay.window.OverlayWindowEffectReorder;
import open.batoru.game.overlay.window.OverlayWindowEnerCost;
import open.batoru.game.overlay.window.OverlayWindowFreeChoiceNumber;
import open.batoru.game.overlay.window.OverlayWindowGrow;
import open.batoru.game.overlay.window.OverlayWindowWarnConfirmation;
import open.batoru.ui.UI;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

/**
 * Resolves all active OverlayWindows and Pickers for the AI player via AiDecisionProvider.
 */
public final class AiOverlayResolver {

    private final AiDecisionProvider provider;
    private volatile SIGNIZonePosition preferredLane = null;
    private volatile Ability preferredAbility = null;
    private volatile int preferredAbilityIndex = -1;

    public AiOverlayResolver(AiDecisionProvider provider) {
        this.provider = provider;
    }

    public void setPreferredLane(SIGNIZonePosition lane) {
        this.preferredLane = lane;
    }

    public void setPreferredAbility(Ability ability, int index) {
        this.preferredAbility = ability;
        this.preferredAbilityIndex = index;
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
                    out.add(w);
                }
            }
            return out;
        } catch (Exception e) {
            return Collections.emptyList();
        }
    }

    /**
     * Attempts to resolve the top displayed OverlayWindow or active standalone Picker.
     * Returns true if an action was taken.
     */
    public boolean resolveIfPresent(AiBoardSnapshot state) {
        List<OverlayWindow> windows = getDisplayedWindows();
        PlayerControl pc = getPlayerControl();
        Picker<?> activePicker = (pc != null) ? pc.getCurrentPicker() : null;

        // 1. Handle top visible OverlayWindow (prefer WarnConfirmation if stacked on top)
        if (!windows.isEmpty()) {
            OverlayWindow target = windows.get(windows.size() - 1);
            for (OverlayWindow w : windows) {
                if (w instanceof OverlayWindowWarnConfirmation) {
                    target = w;
                    break;
                }
            }
            if (target.isLocked()) return false;
            return handleWindow(target, activePicker, state);
        }

        // 2. Handle standalone Picker without an OverlayWindow (e.g., ControlPutSIGNIOnFieldProcedure ZonePicker)
        if (activePicker != null && !isPickerLocked(activePicker)) {
            if (activePicker instanceof ZonePicker) {
                return handleZonePicker((ZonePicker) activePicker, null, state);
            }
        }
        return false;
    }

    private boolean handleWindow(OverlayWindow w, Picker<?> activePicker, AiBoardSnapshot state) {
        String title = safeStr(w.getTitle());
        String desc = readDescriptionText(w);

        if (w instanceof OverlayWindowWarnConfirmation) {
            return handleWarnConfirmation((OverlayWindowWarnConfirmation) w, state, title, desc);
        }
        if (w instanceof OverlayWindowGrow) {
            return handleEnerCostWindow((OverlayWindowGrow) w, activePicker, state, true);
        }
        if (w instanceof OverlayWindowEnerCost) {
            return handleEnerCostWindow((OverlayWindowEnerCost) w, activePicker, state, false);
        }
        if (w instanceof OverlayWindowChoice) {
            return handleYesNoWindow((OverlayWindowChoice) w, state, title, desc);
        }
        if (w instanceof OverlayWindowChoiceByRef) {
            return handleChoiceByRef((OverlayWindowChoiceByRef) w, state, title, desc);
        }
        if (w instanceof OverlayWindowChoiceCost) {
            return handleChoiceCost((OverlayWindowChoiceCost) w, state, title, desc);
        }
        if (w instanceof OverlayWindowChoiceMode) {
            return handleChoiceMode((OverlayWindowChoiceMode) w, state, title, desc);
        }
        if (w instanceof OverlayWindowCardCatalog) {
            return handleCardCatalog((OverlayWindowCardCatalog) w, state, title, desc);
        }
        if (w instanceof OverlayWindowEffectDecideLifeBurst) {
            return handleLifeBurst((OverlayWindowEffectDecideLifeBurst) w);
        }
        if (w instanceof OverlayWindowEffectReorder) {
            return fireConfirmIfEnabled(w, "EffectReorder");
        }
        if (w instanceof OverlayWindowEffectActivateAction) {
            return handleActivateActionWindow((OverlayWindowEffectActivateAction) w);
        }
        if (w instanceof OverlayWindowChoiceEffect) {
            return handleChoiceEffect((OverlayWindowChoiceEffect) w);
        }
        if (w instanceof OverlayWindowCardList) {
            return handleCardListWindow((OverlayWindowCardList) w, state, title, desc);
        }
        if (w instanceof OverlayWindowCard) {
            return handleCardWindow((OverlayWindowCard) w, activePicker, state, title, desc);
        }
        if (w instanceof OverlayWindowFreeChoiceNumber) {
            return fireConfirmIfEnabled(w, "FreeChoiceNumber");
        }
        if (w instanceof OverlayWindowChoiceDistribute) {
            return fireConfirmIfEnabled(w, "ChoiceDistribute");
        }

        // Generic fallback: if confirm button is enabled, fire it; else fire first enabled button
        if (fireConfirmIfEnabled(w, w.getClass().getSimpleName())) return true;
        return fireFirstEnabledButton(w);
    }

    // ==================== Specific Window Handlers ====================

    private boolean handleWarnConfirmation(OverlayWindowWarnConfirmation w, AiBoardSnapshot state, String title, String desc) {
        AiPromptContext ctx = new AiPromptContext(PromptKind.CHOICE_YES_NO, "warn " + title, desc, null, true);
        boolean yes = provider.chooseYesNo(state, ctx);
        Button btn = yes ? w.getConfirmButton() : (w.getTotalButtons() > 0 ? w.getButton(0) : w.getConfirmButton());
        if (btn != null && !btn.isDisabled()) {
            log("WarnConfirmation -> " + (yes ? "YES" : "NO"));
            btn.fire();
            return true;
        }
        return fireConfirmIfEnabled(w, "WarnConfirmation");
    }

    private boolean handleYesNoWindow(OverlayWindowChoice w, AiBoardSnapshot state, String title, String desc) {
        PromptKind kind = (state != null && state.guardStep) ? PromptKind.GUARD_YES_NO : PromptKind.CHOICE_YES_NO;
        AiPromptContext ctx = new AiPromptContext(kind, title, desc, null, true);
        boolean yes = provider.chooseYesNo(state, ctx);
        Button btnYes = getField(w, "buttonYes", Button.class);
        Button btnNo = getField(w, "buttonNo", Button.class);
        Button target = yes ? (btnYes != null ? btnYes : w.getConfirmButton())
                            : (btnNo != null ? btnNo : (w.getTotalButtons() > 0 ? w.getButton(0) : w.getConfirmButton()));
        if (target != null && !target.isDisabled()) {
            log("Choice (" + kind + ") -> " + (yes ? "YES" : "NO"));
            target.fire();
            return true;
        }
        return fireConfirmIfEnabled(w, "OverlayWindowChoice");
    }

    private boolean handleChoiceByRef(OverlayWindowChoiceByRef w, AiBoardSnapshot state, String title, String desc) {
        AiPromptContext ctx = new AiPromptContext(PromptKind.CHOICE_YES_NO, title, desc, null, true);
        boolean yes = provider.chooseYesNo(state, ctx);
        if (yes && fireConfirmIfEnabled(w, "ChoiceByRef(YES)")) return true;
        return fireFirstEnabledButton(w);
    }

    private boolean handleChoiceCost(OverlayWindowChoiceCost w, AiBoardSnapshot state, String title, String desc) {
        List<Integer> payable = w.getDataPayableCostLists();
        boolean canSkip = w.getConfirmButton() != null && !w.getConfirmButton().isDisabled() && w.getConfirmButton().isVisible();
        PromptKind kind = (state != null && state.guardStep) ? PromptKind.GUARD_COST : PromptKind.CHOICE_COST;
        AiPromptContext ctx = new AiPromptContext(kind, title, desc, null, canSkip);

        int chosenId = provider.chooseCostIndex(state, ctx, payable != null ? payable : Collections.emptyList(), canSkip);
        if (chosenId >= 0 && w.getOnCostChosenHandler() != null) {
            log("ChoiceCost (" + kind + ") -> costId=" + chosenId);
            w.getOnCostChosenHandler().handle(chosenId);
            return true;
        }
        if (fireConfirmIfEnabled(w, "ChoiceCost(skip)")) return true;
        if (payable != null && !payable.isEmpty() && w.getOnCostChosenHandler() != null) {
            w.getOnCostChosenHandler().handle(payable.get(0));
            return true;
        }
        return fireFirstEnabledButton(w);
    }

    private boolean handleChoiceMode(OverlayWindowChoiceMode w, AiBoardSnapshot state, String title, String desc) {
        Integer minObj = getField(w, "minPicks", Integer.class);
        Integer maxObj = getField(w, "maxPicks", Integer.class);
        int minPicks = minObj != null ? minObj : 1;
        int maxPicks = maxObj != null ? maxObj : minPicks;

        List<CheckBox> enabledBoxes = new ArrayList<>();
        List<String> labels = new ArrayList<>();
        collectCheckBoxes(w.getContentNode(), enabledBoxes, labels);

        AiPromptContext ctx = new AiPromptContext(PromptKind.CHOICE_MODE, title, desc, null, minPicks == 0);
        List<Integer> picks = provider.chooseModeIndices(state, ctx, labels, minPicks, maxPicks);
        for (int idx : picks) {
            if (idx >= 0 && idx < enabledBoxes.size()) {
                CheckBox cb = enabledBoxes.get(idx);
                if (!cb.isSelected()) {
                    cb.fire();
                }
            }
        }
        if (fireConfirmIfEnabled(w, "ChoiceMode")) return true;
        // Fallback: click first unchecked enabled boxes until confirm enables
        for (CheckBox cb : enabledBoxes) {
            if (!cb.isSelected()) {
                cb.fire();
                if (fireConfirmIfEnabled(w, "ChoiceMode(fallback)")) return true;
            }
        }
        return fireFirstEnabledButton(w);
    }

    private boolean handleCardCatalog(OverlayWindowCardCatalog w, AiBoardSnapshot state, String title, String desc) {
        List<Card> list = w.getSortingList();
        Integer minObj = getField(w, "minPicks", Integer.class);
        int minPicks = minObj != null ? Math.max(1, minObj) : 1;
        if (list == null || list.isEmpty()) return fireConfirmIfEnabled(w, "CardCatalog(empty)");

        List<String> imgSets = new ArrayList<>(list.size());
        for (Card c : list) {
            if (c != null && c.getImageSets() != null) {
                imgSets.add(c.getImageSets().getPrimaryImageSet());
            }
        }
        AiPromptContext ctx = new AiPromptContext(PromptKind.CATALOG_CRAFT, title, desc, null, false);
        List<Integer> chosen = provider.chooseCatalogIndices(state, ctx, imgSets, minPicks);
        List<String> fakeArgs = new ArrayList<>();
        for (int idx : chosen) {
            if (idx >= 0 && idx < imgSets.size()) {
                fakeArgs.add(imgSets.get(idx));
            }
        }
        if (fakeArgs.isEmpty() && !imgSets.isEmpty()) fakeArgs.add(imgSets.get(0));
        log("CardCatalog -> " + fakeArgs);
        w.forceFakeChoice(fakeArgs);
        return true;
    }

    private boolean handleLifeBurst(OverlayWindowEffectDecideLifeBurst w) {
        // Click any clickable LifeBurstEntry nodes if confirm is disabled, then confirm
        List<CheckBox> boxes = new ArrayList<>();
        collectCheckBoxes(w.getContentNode(), boxes, new ArrayList<>());
        for (CheckBox cb : boxes) {
            if (!cb.isSelected()) cb.fire();
        }
        if (fireConfirmIfEnabled(w, "LifeBurst")) return true;
        return fireFirstEnabledButton(w);
    }

    private boolean handleActivateActionWindow(OverlayWindowEffectActivateAction w) {
        Ability desired = this.preferredAbility;
        int idxHint = this.preferredAbilityIndex;
        this.preferredAbility = null;
        this.preferredAbilityIndex = -1;
        if (desired != null && w.getOnAbilityChosenHandler() != null) {
            int chosenIdx = (idxHint >= 0) ? idxHint : findAbilityIndexInWindow(w, desired);
            log("ActivateActionWindow -> " + desired.getClass().getSimpleName() + " (idx=" + chosenIdx + ")");
            w.getOnAbilityChosenHandler().handle(chosenIdx);
            return true;
        }
        // Fallback: close/cancel if no desired ability was queued
        return fireFirstEnabledButton(w);
    }

    @SuppressWarnings("unchecked")
    private static int findAbilityIndexInWindow(OverlayWindowEffectActivateAction w, Ability desired) {
        try {
            for (Field f : w.getClass().getDeclaredFields()) {
                if (List.class.isAssignableFrom(f.getType())) {
                    f.setAccessible(true);
                    Object v = f.get(w);
                    if (v instanceof List) {
                        List<?> list = (List<?>) v;
                        for (int i = 0; i < list.size(); i++) {
                            if (list.get(i) == desired) return i;
                        }
                    }
                }
            }
        } catch (Exception ignored) {}
        return 0;
    }

    private boolean handleChoiceEffect(OverlayWindowChoiceEffect w) {
        if (fireConfirmIfEnabled(w, "ChoiceEffect")) return true;
        return fireFirstEnabledButton(w);
    }

    @SuppressWarnings("unchecked")
    private boolean handleEnerCostWindow(OverlayWindowEnerCost w, Picker<?> activePicker, AiBoardSnapshot state, boolean isGrow) {
        // 1. If confirm button is ALREADY enabled (0-cost grow or coin-cost grow), confirm right away!
        if (w.getConfirmButton() != null && !w.getConfirmButton().isDisabled()) {
            log((isGrow ? "Grow" : "EnerPay") + " -> 0-cost/ready confirm");
            w.getConfirmButton().fire();
            return true;
        }

        // 2. Solve Ener payment via EnerColorPicker
        EnerColorPicker enerPicker = (activePicker instanceof EnerColorPicker) ? (EnerColorPicker) activePicker : null;
        List<FieldZoneEnerGroup> groups = getField(w, "listEnerGroups", List.class);
        if (enerPicker != null && groups != null && !groups.isEmpty()) {
            // Sort ener groups: prefer paying surplus colors (not Center LRIG color unless needed)
            CardColor lrigColor = AiBoardEvaluator.parseColor(state.ownLrigColor);
            List<FieldZoneEnerGroup> ordered = new ArrayList<>(groups);
            ordered.sort(Comparator.comparingInt(g -> {
                CardColor c = getPrimaryEnerGroupColor(g);
                if (c == CardColor.COLORLESS) return 0;
                if (c != lrigColor) return 1;
                return 2;
            }));

            // Pass 1: try picking colored ener icons first (satisfies specific color requirements)
            for (int pass = 0; pass < 2; pass++) {
                for (FieldZoneEnerGroup grp : ordered) {
                    if (w.getConfirmButton() != null && !w.getConfirmButton().isDisabled()) break;
                    if (grp.getSelectedEnerColor() != null) continue;
                    List<EnerColor> colors = grp.getEnerColorsList();
                    if (colors == null) continue;
                    for (EnerColor ec : colors) {
                        if (ec == null || ec.isLocked()) continue;
                        boolean isColorless = (ec.getColor() == CardColor.COLORLESS);
                        if (pass == 0 && isColorless) continue;
                        enerPicker.pick(ec);
                        if (grp.getSelectedEnerColor() != null) break;
                    }
                }
            }

            if (w.getConfirmButton() != null && !w.getConfirmButton().isDisabled()) {
                log((isGrow ? "Grow" : "EnerPay") + " -> paid Ener & confirm");
                w.getConfirmButton().fire();
                return true;
            }
        }

        // 3. Cannot pay -> skip Grow if possible
        if (isGrow && w instanceof OverlayWindowGrow) {
            Button skip = ((OverlayWindowGrow) w).getSkipButton();
            if (skip != null && !skip.isDisabled()) {
                log("Grow -> skip (insufficient Ener)");
                skip.fire();
                return true;
            }
        }
        return fireFirstEnabledButton(w);
    }

    @SuppressWarnings("unchecked")
    private boolean handleCardListWindow(OverlayWindowCardList w, AiBoardSnapshot state, String title, String desc) {
        List<Card3D> listCards = getField(w, "listCards", List.class);
        PickValidator<Card3D> validator = getField(w, "validator", PickValidator.class);
        ConditionHandler<CardIndex> condition = getField(w, "condition", ConditionHandler.class);
        Integer minObj = getField(w, "minPicks", Integer.class);
        Integer maxObj = getField(w, "maxPicks", Integer.class);
        int minPicks = minObj != null ? minObj : 0;
        int maxPicks = maxObj != null ? maxObj : 1;

        if (listCards == null || listCards.isEmpty()) {
            return fireConfirmIfEnabled(w, "CardList(empty)");
        }

        List<AiCardOption> validOpts = new ArrayList<>();
        List<Card3D> validCards = new ArrayList<>();
        for (Card3D c3d : listCards) {
            if (c3d == null) continue;
            if (!passesCardFilter(c3d, validator, condition)) continue;
            int idx = validCards.size();
            validCards.add(c3d);
            validOpts.add(AiStateSerializer.toCardOption(idx, c3d, c3d.getCardIndex()));
        }

        PromptKind kind = inferPromptKind(title, desc, PromptKind.SEARCH_DECK);
        AiPromptContext ctx = new AiPromptContext(kind, title, desc, inferTargetHint(title, desc), minPicks == 0);
        List<Integer> chosen = provider.chooseCardIndices(state, ctx, validOpts, minPicks, maxPicks);

        // Toggle chosen CardEntry nodes inside content HBox (or via picker)
        HBox contentBox = getField(w, "content", HBox.class);
        List<Card3D> chosenCards = new ArrayList<>();
        for (int idx : chosen) {
            if (idx >= 0 && idx < validCards.size()) {
                chosenCards.add(validCards.get(idx));
            }
        }

        if (contentBox != null && !chosenCards.isEmpty()) {
            for (Node n : contentBox.getChildren()) {
                Card3D entryCard = getField(n, "card3D", Card3D.class);
                if (entryCard == null) entryCard = getField(n, "card", Card3D.class);
                if (entryCard != null && chosenCards.contains(entryCard)) {
                    fireClick(n);
                }
            }
        } else if (w.getPicker() != null) {
            for (Card3D c3d : chosenCards) {
                w.getPicker().pick(c3d);
            }
        }

        if (fireConfirmIfEnabled(w, "CardList(" + chosenCards.size() + ")")) return true;

        // Fallback: if confirm still disabled, click valid entries until enabled
        if (contentBox != null) {
            for (Node n : contentBox.getChildren()) {
                if (w.getConfirmButton() != null && !w.getConfirmButton().isDisabled()) break;
                fireClick(n);
            }
        }
        return fireConfirmIfEnabled(w, "CardList(fallback)");
    }

    private boolean handleCardWindow(OverlayWindowCard w, Picker<?> activePicker, AiBoardSnapshot state, String title, String desc) {
        if (activePicker instanceof ZonePicker) {
            return handleZonePicker((ZonePicker) activePicker, w, state);
        }
        if (activePicker instanceof CardPicker) {
            return handleCardPicker((CardPicker) activePicker, w, state, title, desc);
        }
        return fireConfirmIfEnabled(w, "OverlayWindowCard(noPicker)");
    }

    private boolean handleCardPicker(CardPicker picker, OverlayWindow w, AiBoardSnapshot state, String title, String desc) {
        int minPicks = getPickerInt(picker, "minPicks", 0);
        int maxPicks = getPickerInt(picker, "maxPicks", 1);
        PickValidator<Card3D> validator = picker.getValidator();
        ConditionHandler<CardIndex> condition = picker.getCondition();

        List<Card3D> allCards = collectAllFieldAndHandCards();
        List<Card3D> validCards = new ArrayList<>();
        List<AiCardOption> validOpts = new ArrayList<>();
        for (Card3D c3d : allCards) {
            if (c3d == null) continue;
            if (!passesCardFilter(c3d, validator, condition)) continue;
            int idx = validCards.size();
            validCards.add(c3d);
            validOpts.add(AiStateSerializer.toCardOption(idx, c3d, c3d.getCardIndex()));
        }

        PromptKind kind = inferPromptKind(title, desc, PromptKind.TARGET_CARD);
        AiPromptContext ctx = new AiPromptContext(kind, title, desc, inferTargetHint(title, desc), minPicks == 0);
        List<Integer> chosen = provider.chooseCardIndices(state, ctx, validOpts, minPicks, maxPicks);

        log("CardPicker (" + kind + ", valid=" + validCards.size() + ", min=" + minPicks + ", max=" + maxPicks + ") -> picking " + chosen.size());
        for (int idx : chosen) {
            if (w != null && (!w.isVisible() || w.isLocked())) break;
            if (idx >= 0 && idx < validCards.size()) {
                picker.pick(validCards.get(idx));
            }
        }

        // Note: some pickers auto-confirm on pick; only fire confirm if window is still visible & enabled
        if (w != null && w.isVisible() && !w.isLocked()) {
            if (fireConfirmIfEnabled(w, "CardPicker")) return true;
            // Fallback: pick additional valid cards until confirm enables
            for (Card3D c3d : validCards) {
                if (!w.isVisible() || (w.getConfirmButton() != null && !w.getConfirmButton().isDisabled())) break;
                picker.pick(c3d);
            }
            return fireConfirmIfEnabled(w, "CardPicker(fallback)");
        }
        return true;
    }

    private boolean handleZonePicker(ZonePicker picker, OverlayWindow w, AiBoardSnapshot state) {
        int minPicks = getPickerInt(picker, "minPicks", 1);
        int maxPicks = getPickerInt(picker, "maxPicks", 1);
        ConditionHandler<FieldZone> cond = picker.getCondition();

        List<FieldZone> allZones = collectAllSigniZones();
        List<FieldZone> validZones = new ArrayList<>();
        List<AiZoneOption> validOpts = new ArrayList<>();
        for (FieldZone fz : allZones) {
            if (fz == null) continue;
            if (cond != null) {
                try {
                    if (!cond.isValid(Collections.singletonList(fz))) continue;
                } catch (Exception e) {
                    continue;
                }
            }
            int idx = validZones.size();
            validZones.add(fz);
            boolean own = !fz.isFlipped();
            SIGNIZonePosition pos = SIGNIZonePosition.getSIGNIPositionByCardLocation(fz.getZoneLocation());
            LaneSnapshot ownL = pos != null ? state.getOwnLane(pos) : null;
            LaneSnapshot oppL = pos != null ? state.getOppLane(pos) : null;
            validOpts.add(new AiZoneOption(idx, fz, pos, own,
                    fz.getTopCard() != null,
                    ownL != null ? ownL.power : 0,
                    oppL != null && oppL.occupied,
                    oppL != null ? oppL.power : 0));
        }

        if (validZones.isEmpty()) {
            return w != null && fireConfirmIfEnabled(w, "ZonePicker(empty)");
        }

        // Honor preferredLane from AiPhaseStrategy if it is among valid zones
        SIGNIZonePosition pref = this.preferredLane;
        this.preferredLane = null;
        FieldZone chosenZone = null;
        if (pref != null) {
            for (AiZoneOption opt : validOpts) {
                if (opt.isOwnZone && opt.position == pref) {
                    chosenZone = opt.zone;
                    break;
                }
            }
        }

        if (chosenZone != null) {
            log("ZonePicker -> preferred lane " + pref);
            picker.pick(chosenZone);
        } else {
            AiPromptContext ctx = new AiPromptContext(PromptKind.TARGET_ZONE, "Zone", "", null, minPicks == 0);
            List<Integer> picks = provider.chooseZoneIndices(state, ctx, validOpts, minPicks, maxPicks);
            for (int idx : picks) {
                if (idx >= 0 && idx < validZones.size()) {
                    picker.pick(validZones.get(idx));
                }
            }
        }

        if (w != null && w.isVisible() && !w.isLocked()) {
            return fireConfirmIfEnabled(w, "ZonePicker");
        }
        return true;
    }

    // ==================== Helpers ====================

    private static List<Card3D> collectAllFieldAndHandCards() {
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
            if (zs != null && zs.getTopCard() != null) out.add(zs.getTopCard());
        }
        if (pf.getLRIGZone() != null && pf.getLRIGZone().getTopCard() != null) out.add(pf.getLRIGZone().getTopCard());
        if (pf.getLRIGAssistZoneLeft() != null && pf.getLRIGAssistZoneLeft().getTopCard() != null) out.add(pf.getLRIGAssistZoneLeft().getTopCard());
        if (pf.getLRIGAssistZoneRight() != null && pf.getLRIGAssistZoneRight().getTopCard() != null) out.add(pf.getLRIGAssistZoneRight().getTopCard());
        if (pf.getEnerZone() != null) out.addAll(pf.getEnerZone().getZoneCardList());
        if (pf.getLookZone() != null) out.addAll(pf.getLookZone().getZoneCardList());
        if (pf.getRevealZone() != null) out.addAll(pf.getRevealZone().getZoneCardList());
        if (pf.getTrashZone(DeckType.MAIN) != null) out.addAll(pf.getTrashZone(DeckType.MAIN).getZoneCardList());
        if (pf.getLifeClothZone() != null) out.addAll(pf.getLifeClothZone().getZoneCardList());
    }

    private static List<FieldZone> collectAllSigniZones() {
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

    private static boolean passesCardFilter(Card3D c3d, PickValidator<Card3D> validator, ConditionHandler<CardIndex> condition) {
        try {
            if (validator != null && !validator.isPickValid(c3d)) return false;
            if (condition != null) {
                CardIndex ci = c3d.getCardIndex();
                if (ci == null || !condition.isValid(Collections.singletonList(ci))) return false;
            }
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private static PromptKind inferPromptKind(String title, String desc, PromptKind fallback) {
        String combined = (title + " " + desc).toLowerCase();
        if (combined.contains("mulligan") || combined.contains("redraw") || combined.contains("replace")) return PromptKind.MULLIGAN;
        if (combined.contains("ener charge") || combined.contains("put into ener") || combined.contains("ener zone")) return PromptKind.ENER_CHARGE;
        if (combined.contains("discard")) return PromptKind.DISCARD;
        if (combined.contains("exceed")) return PromptKind.EXCEED;
        if (combined.contains("search")) return PromptKind.SEARCH_DECK;
        if (combined.contains("guard")) return PromptKind.GUARD_YES_NO;
        return fallback;
    }

    private static TargetHint inferTargetHint(String title, String desc) {
        String s = (title + " " + desc).toLowerCase();
        if (s.contains("banish")) return TargetHint.BANISH;
        if (s.contains("freeze")) return TargetHint.FREEZE;
        if (s.contains("down")) return TargetHint.DOWN;
        if (s.contains("trash")) return TargetHint.TRASH;
        if (s.contains("hand")) return TargetHint.HAND;
        if (s.contains("field") || s.contains("put") && s.contains("signi")) return TargetHint.FIELD;
        if (s.contains("attach") || s.contains("acce")) return TargetHint.ATTACH;
        if (s.contains("power")) return s.contains("-") ? TargetHint.MINUS : TargetHint.PLUS;
        return null;
    }

    private static CardColor getPrimaryEnerGroupColor(FieldZoneEnerGroup g) {
        if (g == null || g.getEnerColorsList() == null || g.getEnerColorsList().isEmpty()) return CardColor.COLORLESS;
        for (EnerColor ec : g.getEnerColorsList()) {
            if (ec != null && ec.getColor() != null && ec.getColor() != CardColor.COLORLESS) {
                return ec.getColor();
            }
        }
        return CardColor.COLORLESS;
    }

    private static void collectCheckBoxes(Node node, List<CheckBox> outBoxes, List<String> outLabels) {
        if (node == null) return;
        if (node instanceof CheckBox) {
            CheckBox cb = (CheckBox) node;
            if (!cb.isDisabled()) {
                outBoxes.add(cb);
                outLabels.add(cb.getText() != null ? cb.getText() : ("Mode " + outBoxes.size()));
            }
            return;
        }
        if (node instanceof javafx.scene.Parent) {
            for (Node child : ((javafx.scene.Parent) node).getChildrenUnmodifiable()) {
                collectCheckBoxes(child, outBoxes, outLabels);
            }
        }
    }

    private static void fireClick(Node n) {
        if (n == null) return;
        MouseEvent evt = new MouseEvent(MouseEvent.MOUSE_CLICKED, 1, 1, 1, 1,
                MouseButton.PRIMARY, 1, false, false, false, false,
                true, false, false, true, false, true, null);
        n.fireEvent(evt);
    }

    private static boolean fireConfirmIfEnabled(OverlayWindow w, String tag) {
        if (w == null) return false;
        Button b = w.getConfirmButton();
        if (b != null && !b.isDisabled() && b.isVisible()) {
            log("Confirm -> " + tag);
            b.fire();
            return true;
        }
        return false;
    }

    private static boolean fireFirstEnabledButton(OverlayWindow w) {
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

    private static PlayerControl getPlayerControl() {
        Game g = Game.getCurrentGame();
        return g != null ? g.getPlayerControl() : null;
    }

    private static boolean isPickerLocked(Picker<?> p) {
        Boolean b = getField(p, "isLocked", Boolean.class);
        return Boolean.TRUE.equals(b);
    }

    private static int getPickerInt(Picker<?> p, String fieldName, int def) {
        Integer v = getField(p, fieldName, Integer.class);
        return v != null ? v : def;
    }

    private static String readDescriptionText(OverlayWindow w) {
        try {
            javafx.scene.text.Text t = getField(w, "textDescription", javafx.scene.text.Text.class);
            return (t != null && t.getText() != null) ? t.getText() : "";
        } catch (Exception e) {
            return "";
        }
    }

    @SuppressWarnings("unchecked")
    private static <T> T getField(Object obj, String name, Class<T> type) {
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

    private static String safeStr(String s) {
        return s != null ? s : "";
    }

    private static void log(String msg) {
        System.out.println("[AI] " + msg);
    }
}
