package offline.ai;

import javafx.scene.Node;
import javafx.scene.control.Button;
import javafx.scene.control.CheckBox;
import javafx.scene.control.ListView;
import javafx.scene.control.RadioButton;
import javafx.scene.layout.HBox;
import javafx.scene.layout.VBox;
import offline.ai.AiDecisionProvider.AiCardOption;
import offline.ai.AiDecisionProvider.AiCatalogOption;
import offline.ai.AiDecisionProvider.AiPromptContext;
import offline.ai.AiDecisionProvider.AiZoneOption;
import offline.ai.AiDecisionProvider.PromptKind;
import offline.ai.AiStateSerializer.AiBoardSnapshot;
import offline.ai.AiStateSerializer.LaneSnapshot;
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
import open.batoru.data.ability.AbilityConst.ChoiceLogic;
import open.batoru.game.FieldZone;
import open.batoru.game.FieldZoneEnerGroup;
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

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

import static offline.ai.AiOverlayUiHelper.*;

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

    public static String describeActiveUiState(PlayerControl pc, boolean pcLocked, boolean aqBusy) {
        return AiOverlayUiHelper.describeActiveUiState(pc, pcLocked, aqBusy);
    }

    public static List<OverlayWindow> getDisplayedWindows() {
        return AiOverlayUiHelper.getDisplayedWindows();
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
            // Note: OverlayWindow.displayedWindows is a HashMap (unordered).
            // Prioritize WarnConfirmation first, then active OverlayWindowCard over companion OverlayWindowCardList (e.g. "under..." Acce/Charm viewer).
            OverlayWindow target = windows.get(windows.size() - 1);
            for (OverlayWindow w : windows) {
                if (w instanceof OverlayWindowWarnConfirmation) {
                    target = w;
                    break;
                }
                if (w instanceof OverlayWindowCard && !(target instanceof OverlayWindowCard)) {
                    target = w;
                }
            }
            // Note: OverlayWindowChoice.lockOptions() calls setLocked(true) and then re-enables ONLY buttonNo
            // (or confirmButton) when an optional cost cannot be paid privately. Allow handling if an enabled visible button exists!
            if (isWindowLockedForInput(target)) return false;
            return handleWindow(target, activePicker, state);
        }

        // 2. Handle standalone Picker without an OverlayWindow
        //    (e.g., ControlPutSIGNIOnFieldProcedure ZonePicker, or ActionManualTargetCard with AUTO_CONFIRM_TARGETS=1)
        if (activePicker != null && !isPickerLocked(activePicker)) {
            if (activePicker instanceof ZonePicker) {
                return handleZonePicker((ZonePicker) activePicker, null, state);
            }
            if (activePicker instanceof CardPicker) {
                return handleCardPicker((CardPicker) activePicker, null, state, "", "");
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
            return handleEffectReorder((OverlayWindowEffectReorder) w);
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
        Button noBtn = null;
        for (int i = 0; i < w.getTotalButtons(); i++) {
            Button b = w.getButton(i);
            if (b != null && b != w.getConfirmButton()) {
                noBtn = b;
                break;
            }
        }
        Button btn = yes ? w.getConfirmButton() : (noBtn != null ? noBtn : w.getConfirmButton());
        if (isClickableButton(btn)) {
            log("WarnConfirmation -> " + (yes ? "YES" : "NO"));
            btn.fire();
            return true;
        }
        return fireConfirmIfEnabled(w, "WarnConfirmation");
    }

    private boolean handleYesNoWindow(OverlayWindowChoice w, AiBoardSnapshot state, String title, String desc) {
        String effectiveDesc = (desc != null && !desc.isEmpty()) ? desc : extractNodeText(w.getContentNode());
        effectiveDesc = enrichWithResolvingAbilityDesc(effectiveDesc);
        PromptKind kind = (state != null && state.guardStep) ? PromptKind.GUARD_YES_NO : PromptKind.CHOICE_YES_NO;
        boolean costRed = (kind != PromptKind.GUARD_YES_NO) && looksLikeCostReductionPrompt(title, effectiveDesc, w.getAlias());
        AiPromptContext ctx = new AiPromptContext(kind, title, effectiveDesc, null, true, costRed);
        Boolean yesObj = provider.chooseYesNoAsync(state, ctx);
        if (yesObj == null) return false; // Waiting for async LLM response
        boolean yes = yesObj;
        Button btnYes = getField(w, "buttonYes", Button.class);
        Button btnNo = getField(w, "buttonNo", Button.class);

        // Standard Yes/No prompt
        if (btnYes != null || btnNo != null) {
            Button primary = yes ? btnYes : btnNo;
            Button alternate = yes ? btnNo : btnYes;
            if (isClickableButton(primary)) {
                String titleTag = shortSnippet(title, 36);
                log("Choice (" + kind + (titleTag.isEmpty() ? "" : ", \"" + titleTag + "\"") + ") -> " + (yes ? "YES" : "NO"));
                primary.fire();
                return true;
            }
            // e.g. OverlayWindowChoice.lockOptions() disables Yes and only leaves No enabled
            if (isClickableButton(alternate)) {
                String titleTag = shortSnippet(title, 36);
                log("Choice (" + kind + ", locked-fallback" + (titleTag.isEmpty() ? "" : ", \"" + titleTag + "\"") + ") -> " + (yes ? "NO" : "YES"));
                alternate.fire();
                return true;
            }
        }
        // Custom multi-option ActionManualChoice (buttonYes/buttonNo are null, confirmButton at index 0 is hidden)
        if (fireConfirmIfEnabled(w, "OverlayWindowChoice")) return true;
        return fireFirstEnabledButton(w);
    }

    private boolean handleChoiceByRef(OverlayWindowChoiceByRef w, AiBoardSnapshot state, String title, String desc) {
        String effectiveDesc = (desc != null && !desc.isEmpty()) ? desc : extractNodeText(w.getContentNode());
        AiPromptContext ctx = new AiPromptContext(PromptKind.CHOICE_YES_NO, title, effectiveDesc, null, true);
        Boolean yesObj = provider.chooseYesNoAsync(state, ctx);
        if (yesObj == null) return false; // Waiting for async LLM response
        boolean yes = yesObj;
        // OverlayWindowChoiceByRef hides buttonConfirm (index 0) and places option buttons at 1..N-1
        List<Button> visibleOptions = new ArrayList<>();
        for (int i = 0; i < w.getTotalButtons(); i++) {
            Button b = w.getButton(i);
            if (isClickableButton(b)) visibleOptions.add(b);
        }
        if (!visibleOptions.isEmpty()) {
            Button target = (yes || visibleOptions.size() < 2) ? visibleOptions.get(0) : visibleOptions.get(1);
            log("ChoiceByRef -> " + target.getText());
            target.fire();
            return true;
        }
        if (fireConfirmIfEnabled(w, "ChoiceByRef")) return true;
        return fireFirstEnabledButton(w);
    }

    private boolean handleChoiceCost(OverlayWindowChoiceCost w, AiBoardSnapshot state, String title, String desc) {
        List<Integer> payable = w.getDataPayableCostLists();
        boolean canSkip = w.getConfirmButton() != null && !w.getConfirmButton().isDisabled() && w.getConfirmButton().isVisible();
        PromptKind kind = (state != null && state.guardStep) ? PromptKind.GUARD_COST : PromptKind.CHOICE_COST;
        String effectiveDesc = (desc != null && !desc.isEmpty()) ? desc : extractNodeText(w.getContentNode());
        boolean costRed = canSkip && (kind != PromptKind.GUARD_COST)
                && looksLikeCostReductionPrompt(title, effectiveDesc, w.getAlias());
        AiPromptContext ctx = new AiPromptContext(kind, title, effectiveDesc, null, canSkip, costRed);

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
        HBox additionalCostRow = getField(w, "contentAdditionalCost", HBox.class);

        // In Open!batoru, OverlayWindowChoiceMode adds each mode as a clickable HBox inside getContentNode()
        // (disabled modes have opacity 0.75 and onMouseClicked == null; contentAdditionalCost also has no click handler).
        List<HBox> enabledRows = new ArrayList<>();
        List<String> labels = new ArrayList<>();
        if (w.getContentNode() != null) {
            for (Node child : w.getContentNode().getChildren()) {
                if (child instanceof HBox && child != additionalCostRow && child.getOnMouseClicked() != null) {
                    HBox row = (HBox) child;
                    enabledRows.add(row);
                    String rowText = extractNodeText(row);
                    labels.add(!rowText.isEmpty() ? rowText : ("Mode " + enabledRows.size()));
                }
            }
        }

        if (enabledRows.isEmpty()) {
            if (fireConfirmIfEnabled(w, "ChoiceMode(noRows)")) return true;
            return fireFirstEnabledButton(w);
        }

        AiPromptContext ctx = new AiPromptContext(PromptKind.CHOICE_MODE, title, desc, null, minPicks == 0);
        List<Integer> picks = provider.chooseModeIndices(state, ctx, labels, minPicks, maxPicks);
        if (picks == null) return false; // Waiting for async LLM response
        log("ChoiceMode (enabled=" + enabledRows.size() + ", min=" + minPicks + ", max=" + maxPicks
                + ") -> picking " + formatPickedModeLabels(labels, picks));

        List<HBox> clickedRows = new ArrayList<>();
        for (int idx : picks) {
            if (!w.isVisible() || w.isLocked()) return true; // minPicks==1 && maxPicks==1 auto-confirms on click!
            if (idx >= 0 && idx < enabledRows.size()) {
                HBox row = enabledRows.get(idx);
                if (!clickedRows.contains(row)) {
                    fireClick(row);
                    clickedRows.add(row);
                }
            }
        }

        if (!w.isVisible() || w.isLocked()) return true;
        if (fireConfirmIfEnabled(w, "ChoiceMode")) return true;

        // If additional mode cost (ModalChoiceSupport) made confirm disabled, unclick excess modes back down to minPicks
        for (int i = clickedRows.size() - 1; i >= minPicks && i >= 0; i--) {
            if (!w.isVisible() || w.isLocked()) return true;
            if (isClickableButton(w.getConfirmButton())) break;
            fireClick(clickedRows.get(i));
            clickedRows.remove(i);
        }
        if (!w.isVisible() || w.isLocked()) return true;
        if (fireConfirmIfEnabled(w, "ChoiceMode(trimCost)")) return true;

        // If still under minPicks, click remaining unclicked enabled rows until confirm enables or auto-confirms
        for (HBox row : enabledRows) {
            if (!w.isVisible() || w.isLocked()) return true;
            if (isClickableButton(w.getConfirmButton())) break;
            if (!clickedRows.contains(row)) {
                fireClick(row);
                clickedRows.add(row);
            }
        }
        if (!w.isVisible() || w.isLocked()) return true;
        if (fireConfirmIfEnabled(w, "ChoiceMode(fillMin)")) return true;

        // Repeatable modal choices (choiceRepeatTracker != null): if fewer unique rows than minPicks, click enabled CheckBoxes
        List<CheckBox> repeatBoxes = new ArrayList<>();
        collectCheckBoxes(w.getContentNode(), repeatBoxes, new ArrayList<>());
        for (CheckBox cb : repeatBoxes) {
            if (!w.isVisible() || w.isLocked()) return true;
            if (isClickableButton(w.getConfirmButton())) break;
            if (!cb.isSelected()) {
                cb.fire();
            }
        }
        if (!w.isVisible() || w.isLocked()) return true;
        if (fireConfirmIfEnabled(w, "ChoiceMode(repeat)")) return true;
        return fireFirstEnabledButton(w);
    }

    @SuppressWarnings("unchecked")
    private boolean handleCardCatalog(OverlayWindowCardCatalog w, AiBoardSnapshot state, String title, String desc) {
        List<Card> list = w.getSortingList();
        if (list == null || list.isEmpty()) {
            ListView<Card> lv = getField(w, "listView", ListView.class);
            if (lv != null && lv.getItems() != null && !lv.getItems().isEmpty()) {
                list = new ArrayList<>(lv.getItems());
            }
        }
        Integer minObj = getField(w, "minPicks", Integer.class);
        int minPicks = minObj != null ? Math.max(1, minObj) : 1;
        if (list == null || list.isEmpty()) return fireConfirmIfEnabled(w, "CardCatalog(empty)");

        List<AiCatalogOption> catalogOpts = new ArrayList<>(list.size());
        for (Card c : list) {
            if (c != null && c.getImageSets() != null) {
                String primarySet = c.getImageSets().getPrimaryImageSet();
                String name = c.getName() != null ? c.getName() : "";
                String rawDesc = c.getDescription() != null ? c.getDescription() : "";
                String cleanDesc = c.getCleanDescription() != null ? c.getCleanDescription() : "";
                String combinedDesc = rawDesc.isEmpty() ? cleanDesc : rawDesc;
                double pwr = c.getPower() != null ? c.getPower() : 0.0;
                catalogOpts.add(new AiCatalogOption(catalogOpts.size(), primarySet, name, combinedDesc, c.getLevel(), pwr));
            }
        }
        AiPromptContext ctx = new AiPromptContext(PromptKind.CATALOG_CRAFT, title, desc, null, false);
        List<Integer> chosen = provider.chooseCatalogOptions(state, ctx, catalogOpts, minPicks);
        if (chosen == null) return false; // Waiting for async LLM response
        List<String> fakeArgs = new ArrayList<>();
        List<String> chosenNames = new ArrayList<>();
        for (int idx : chosen) {
            if (idx >= 0 && idx < catalogOpts.size()) {
                AiCatalogOption opt = catalogOpts.get(idx);
                fakeArgs.add(opt.imageSet);
                chosenNames.add(opt.imageSet + (opt.name.isEmpty() ? "" : " (" + opt.name + ")"));
            }
        }
        if (fakeArgs.isEmpty() && !catalogOpts.isEmpty()) {
            AiCatalogOption first = catalogOpts.get(0);
            fakeArgs.add(first.imageSet);
            chosenNames.add(first.imageSet);
        }
        AiStateSerializer.clearPendingAttachTarget();
        log("CardCatalog -> " + chosenNames);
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

    private boolean handleEffectReorder(OverlayWindowEffectReorder w) {
        // Mode 1: REORDER_AT_ONCE=1 -> Confirm button is visible & enabled
        if (fireConfirmIfEnabled(w, "EffectReorder")) return true;

        // Mode 2: REORDER_AT_ONCE=0 (default) -> Confirm button is hidden; pick highest-priority effect HBox
        VBox scrollContent = getField(w, "scrollContent", VBox.class);
        if (scrollContent != null) {
            Node bestChild = null;
            double bestScore = Double.NEGATIVE_INFINITY;
            for (Node child : scrollContent.getChildren()) {
                if (child != null && child.getOnMouseClicked() != null) {
                    double s = AiBoardEvaluator.scoreReorderEntry(extractNodeText(child));
                    if (s > bestScore) {
                        bestScore = s;
                        bestChild = child;
                    }
                }
            }
            if (bestChild != null) {
                log("EffectReorder -> clicking best effect entry (score=" + (int) bestScore + ")");
                fireClick(bestChild);
                return true;
            }
        }
        // Fallback: fire hidden confirm button directly if enabled (keeps current order)
        Button confirm = w.getConfirmButton();
        if (confirm != null && !confirm.isDisabled()) {
            log("EffectReorder -> firing confirm directly");
            confirm.fire();
            return true;
        }
        return fireFirstEnabledButton(w);
    }

    private boolean handleChoiceEffect(OverlayWindowChoiceEffect w) {
        // OverlayWindowEffectUseOverride hides Confirm button when mandatory (canSkip=false);
        // invoking the handler directly resolves both mandatory and optional overrides cleanly.
        if (w.getOnAbilityChosenHandler() != null) {
            log("ChoiceEffect (" + w.getClass().getSimpleName() + ") -> idx=0");
            w.getOnAbilityChosenHandler().handle(0);
            return true;
        }
        if (fireConfirmIfEnabled(w, "ChoiceEffect")) return true;
        return fireFirstEnabledButton(w);
    }

    @SuppressWarnings("unchecked")
    private boolean handleEnerCostWindow(OverlayWindowEnerCost w, Picker<?> activePicker, AiBoardSnapshot state, boolean isGrow) {
        // 0. When Grow has no higher-level LRIG candidate (cardIndexNextLRIG == null, e.g. already Lv3 with ARTS left),
        // ActionManualGrow calls window.hideConfirmButton() while leaving buttonConfirm enabled!
        // Firing a hidden confirm button sends "!2" and crashes ActionGrow with NPE; we MUST click Skip.
        if (isGrow && w instanceof OverlayWindowGrow
                && (w.getConfirmButton() == null || !w.getConfirmButton().isVisible())) {
            Button skip = ((OverlayWindowGrow) w).getSkipButton();
            if (isClickableButton(skip)) {
                log("Grow -> skip (no next LRIG / confirm hidden)");
                skip.fire();
                return true;
            }
        }

        // 1. If confirm button is ALREADY visible & enabled (0-cost grow or coin-cost grow), confirm right away!
        if (isClickableButton(w.getConfirmButton())) {
            log((isGrow ? "Grow" : "EnerPay") + " -> 0-cost/ready confirm");
            w.getConfirmButton().fire();
            return true;
        }

        // 2. Solve Ener payment via EnerColorPicker (supporting multiple cost options via listRadioButtons + multi-color backtracking)
        EnerColorPicker enerPicker = (activePicker instanceof EnerColorPicker) ? (EnerColorPicker) activePicker : null;
        List<RadioButton> radioButtons = getField(w, "listRadioButtons", List.class);
        int totalOptions = (radioButtons != null && !radioButtons.isEmpty()) ? radioButtons.size() : 1;

        for (int optIdx = 0; optIdx < totalOptions; optIdx++) {
            if (radioButtons != null && !radioButtons.isEmpty()) {
                RadioButton rb = radioButtons.get(optIdx);
                if (rb == null || rb.isDisabled()) continue;
                if (!rb.isSelected()) {
                    rb.setSelected(true);
                }
                if (isClickableButton(w.getConfirmButton())) {
                    log((isGrow ? "Grow" : "EnerPay") + " -> option#" + optIdx + " ready confirm");
                    w.getConfirmButton().fire();
                    return true;
                }
            }

            List<FieldZoneEnerGroup> groups = getField(w, "listEnerGroups", List.class);
            if (enerPicker != null && groups != null && !groups.isEmpty()) {
                // Sort ener groups: pay Colorless first (0), surplus non-LRIG colors (1), LRIG color (2),
                // and protect critical colors needed for next Center LRIG Grow last (3)!
                CardColor lrigColor = AiBoardEvaluator.parseColor(state.ownLrigColor);
                List<FieldZoneEnerGroup> ordered = new ArrayList<>(groups);
                ordered.sort(Comparator.comparingInt(g -> {
                    CardColor c = getPrimaryEnerGroupColor(g);
                    if (c == CardColor.COLORLESS) return 0;
                    if (!isGrow && state != null && state.nextGrowColorNeeds != null) {
                        int need = state.nextGrowColorNeeds.getOrDefault(c, 0);
                        int have = state.ownEnerByColor.getOrDefault(c, 0);
                        if (need > 0 && have <= need) return 3;
                    }
                    if (c != lrigColor) return 1;
                    return 2;
                }));

                // Greedy pass: try colored ener icons first, then colorless
                clearEnerSelections(enerPicker, ordered);
                for (int pass = 0; pass < 2; pass++) {
                    for (FieldZoneEnerGroup grp : ordered) {
                        if (isClickableButton(w.getConfirmButton())) break;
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

                if (isClickableButton(w.getConfirmButton())) {
                    log((isGrow ? "Grow" : "EnerPay") + " -> paid Ener & confirm");
                    w.getConfirmButton().fire();
                    return true;
                }

                // Backtracking fallback for tricky multi-color Ener combinations (e.g. Servant/Multi-ener)
                clearEnerSelections(enerPicker, ordered);
                int[] budget = new int[]{200};
                if (solveEnerBacktrack(w, enerPicker, ordered, 0, budget)) {
                    log((isGrow ? "Grow" : "EnerPay") + " -> paid Ener (backtrack) & confirm");
                    w.getConfirmButton().fire();
                    return true;
                }
                clearEnerSelections(enerPicker, ordered);
            }
        }

        // 3. Cannot pay -> skip Grow if possible
        if (isGrow && w instanceof OverlayWindowGrow) {
            Button skip = ((OverlayWindowGrow) w).getSkipButton();
            if (isClickableButton(skip)) {
                log("Grow -> skip (insufficient Ener)");
                skip.fire();
                return true;
            }
        }
        return fireFirstEnabledButton(w);
    }

    private static void clearEnerSelections(EnerColorPicker enerPicker, List<FieldZoneEnerGroup> groups) {
        if (enerPicker == null || groups == null) return;
        for (FieldZoneEnerGroup grp : groups) {
            EnerColor sel = grp.getSelectedEnerColor();
            if (sel != null) {
                enerPicker.pick(sel);
            }
        }
    }

    private static boolean solveEnerBacktrack(OverlayWindowEnerCost w, EnerColorPicker enerPicker,
                                              List<FieldZoneEnerGroup> groups, int idx, int[] budget) {
        if (isClickableButton(w.getConfirmButton())) return true;
        if (idx >= groups.size() || budget[0] <= 0) return false;
        budget[0]--;

        FieldZoneEnerGroup grp = groups.get(idx);
        List<EnerColor> colors = grp.getEnerColorsList();
        if (colors != null) {
            for (EnerColor ec : colors) {
                if (ec == null || ec.isLocked()) continue;
                enerPicker.pick(ec);
                if (grp.getSelectedEnerColor() != null) {
                    if (solveEnerBacktrack(w, enerPicker, groups, idx + 1, budget)) return true;
                    // Backtrack: unpick this group
                    EnerColor cur = grp.getSelectedEnerColor();
                    if (cur != null) enerPicker.pick(cur);
                }
            }
        }
        // Also try skipping this ener group (e.g. if a later group has the exact needed color)
        return solveEnerBacktrack(w, enerPicker, groups, idx + 1, budget);
    }

    @SuppressWarnings("unchecked")
    private boolean handleCardListWindow(OverlayWindowCardList w, AiBoardSnapshot state, String title, String desc) {
        List<Card3D> listCards = getField(w, "listCards", List.class);
        PickValidator<Card3D> validator = getField(w, "validator", PickValidator.class);
        ConditionHandler<CardIndex> condition = getField(w, "condition", ConditionHandler.class);
        Integer minObj = getField(w, "minPicks", Integer.class);
        Integer maxObj = getField(w, "maxPicks", Integer.class);
        ChoiceLogic choiceLogic = getField(w, "choiceLogic", ChoiceLogic.class);
        int minPicks = minObj != null ? minObj : 0;
        int maxPicks = maxObj != null ? maxObj : 1;

        if (listCards == null || listCards.isEmpty()) {
            return fireConfirmIfEnabled(w, "CardList(empty)");
        }

        List<Card3D> validCards = collectValidCandidates(listCards, validator, condition, minPicks);
        List<AiCardOption> validOpts = new ArrayList<>(validCards.size());
        for (int i = 0; i < validCards.size(); i++) {
            Card3D c3d = validCards.get(i);
            validOpts.add(AiStateSerializer.toCardOption(i, c3d, c3d.getCardIndex()));
        }

        PromptKind kind = refinePromptKind(inferPromptKind(title, desc, PromptKind.SEARCH_DECK), validOpts);
        TargetHint liveHint = getActiveActionTargetHint();
        TargetHint hint = (liveHint != null) ? liveHint : refineTargetHint(inferTargetHint(title, desc), title, desc, validOpts);
        AiPromptContext ctx = new AiPromptContext(kind, title, desc, hint, minPicks == 0);
        List<Integer> rawChosen = provider.chooseCardIndices(state, ctx, validOpts, minPicks, maxPicks);
        if (rawChosen == null) return false; // Waiting for async LLM response
        List<Integer> chosen = adjustForChoiceLogic(
                rawChosen, validCards.size(), minPicks, maxPicks, choiceLogic);
        log("CardList (" + kind + (hint != null ? ", hint=" + hint : "") + ", valid=" + validCards.size()
                + ", min=" + minPicks + ", max=" + maxPicks + ") -> picking " + formatPickedCardNames(validOpts, chosen));

        // Toggle chosen CardEntry nodes inside content HBox (or via picker)
        HBox contentBox = getField(w, "content", HBox.class);
        List<Card3D> chosenCards = new ArrayList<>();
        for (int idx : chosen) {
            if (idx >= 0 && idx < validCards.size()) {
                chosenCards.add(validCards.get(idx));
                recordAttachTargetIfOwnSigni(state, hint, validOpts.get(idx));
            }
        }

        if (contentBox != null && !chosenCards.isEmpty()) {
            for (Node n : contentBox.getChildren()) {
                if (!w.isVisible() || w.isLocked()) return true;
                Card3D entryCard = getCardEntryCard(n);
                if (entryCard != null && chosenCards.contains(entryCard) && !w.getPickedList().contains(entryCard)) {
                    fireClick(n);
                    recordDefenseTargetIfOpponentCard(state, entryCard);
                }
            }
        } else if (w.getPicker() != null) {
            for (Card3D c3d : chosenCards) {
                if (!w.isVisible() || w.isLocked()) return true;
                if (!w.getPicker().getPickedList().contains(c3d)) {
                    w.getPicker().pick(c3d);
                    recordDefenseTargetIfOpponentCard(state, c3d);
                }
            }
        }

        if (!w.isVisible() || w.isLocked()) return true;
        if (fireConfirmIfEnabled(w, "CardList(" + chosenCards.size() + ")")) return true;

        // Multi-card group condition fallback: find a valid subset of size minPicks (or maxPicks for BOOLEAN)
        if (condition != null && contentBox != null) {
            int targetSize = (choiceLogic == ChoiceLogic.BOOLEAN && maxPicks > 0) ? maxPicks : Math.max(1, minPicks);
            List<Card3D> subset = findValidCardSubset(validCards, condition, targetSize);
            if (subset != null && !subset.isEmpty()) {
                clearCardListSelections(w, contentBox);
                for (Node n : contentBox.getChildren()) {
                    if (!w.isVisible() || w.isLocked()) return true;
                    Card3D ec = getCardEntryCard(n);
                    if (ec != null && subset.contains(ec) && !w.getPickedList().contains(ec)) {
                        fireClick(n);
                    }
                }
                if (!w.isVisible() || w.isLocked()) return true;
                if (fireConfirmIfEnabled(w, "CardList(subset)")) return true;
            }
        }

        // Additional-cost / excess-pick trim fallback (e.g. search with extra Ener cost per card)
        if (contentBox != null && w.getPickedCount() > minPicks) {
            List<Card3D> currentlyPicked = new ArrayList<>(w.getPickedList());
            for (int i = currentlyPicked.size() - 1; i >= minPicks; i--) {
                if (!w.isVisible() || w.isLocked()) return true;
                if (isClickableButton(w.getConfirmButton())) break;
                clickCardEntryForCard(contentBox, currentlyPicked.get(i));
            }
            if (!w.isVisible() || w.isLocked()) return true;
            if (fireConfirmIfEnabled(w, "CardList(trim)")) return true;
        }

        // Under-pick fallback: click ONLY unpicked valid entries until confirm enables
        if (contentBox != null) {
            for (Node n : contentBox.getChildren()) {
                if (!w.isVisible() || w.isLocked()) return true;
                if (isClickableButton(w.getConfirmButton())) break;
                Card3D ec = getCardEntryCard(n);
                if (ec != null && validCards.contains(ec) && !w.getPickedList().contains(ec)) {
                    fireClick(n);
                }
            }
            if (!w.isVisible() || w.isLocked()) return true;
            if (fireConfirmIfEnabled(w, "CardList(fallback)")) return true;
        }

        // Last resort when optional (minPicks == 0): clear all picks and Skip/Confirm
        if (minPicks == 0 && contentBox != null && w.getPickedCount() > 0) {
            clearCardListSelections(w, contentBox);
        }
        return fireConfirmIfEnabled(w, "CardList(skipFallback)");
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
        ChoiceLogic choiceLogic = (w != null) ? getField(w, "choiceLogic", ChoiceLogic.class) : null;

        List<Card3D> allCards = collectAllFieldAndHandCards();
        List<Card3D> validCards = collectValidCandidates(allCards, validator, condition, minPicks);
        List<AiCardOption> validOpts = new ArrayList<>(validCards.size());
        for (int i = 0; i < validCards.size(); i++) {
            Card3D c3d = validCards.get(i);
            validOpts.add(AiStateSerializer.toCardOption(i, c3d, c3d.getCardIndex()));
        }

        String enrichedDesc = enrichWithResolvingAbilityDesc(desc);
        PromptKind kind = refinePromptKind(inferPromptKind(title, enrichedDesc, PromptKind.TARGET_CARD), validOpts);
        TargetHint liveHint = getActiveActionTargetHint();
        TargetHint hint = isRiseBasePicker(title, enrichedDesc, validOpts)
                ? TargetHint.RISE
                : ((liveHint != null) ? liveHint : refineTargetHint(inferTargetHint(title, enrichedDesc), title, enrichedDesc, validOpts));
        AiPromptContext ctx = new AiPromptContext(kind, title, enrichedDesc, hint, minPicks == 0);
        List<Integer> rawChosen = provider.chooseCardIndices(state, ctx, validOpts, minPicks, maxPicks);
        if (rawChosen == null) return false; // Waiting for async LLM response
        List<Integer> chosen = adjustForChoiceLogic(
                rawChosen, validCards.size(), minPicks, maxPicks, choiceLogic);
        log("CardList (" + kind + (hint != null ? ", hint=" + hint : "") + ", valid=" + validCards.size()
                + ", min=" + minPicks + ", max=" + maxPicks + ") -> picking " + formatPickedCardNames(validOpts, chosen));

        log("CardPicker (" + kind + (hint != null ? ", hint=" + hint : "") + ", valid=" + validCards.size()
                + ", min=" + minPicks + ", max=" + maxPicks + ") -> picking " + formatPickedCardNames(validOpts, chosen));
        for (int idx : chosen) {
            if (w != null && (!w.isVisible() || w.isLocked())) break;
            if (isPickerLocked(picker)) break;
            if (idx >= 0 && idx < validCards.size()) {
                Card3D c3d = validCards.get(idx);
                if (!picker.getPickedList().contains(c3d)) {
                    picker.pick(c3d);
                    recordDefenseTargetIfOpponent(state, validOpts.get(idx), c3d);
                    recordAttachTargetIfOwnSigni(state, hint, validOpts.get(idx));
                }
            }
        }

        // Note: some pickers auto-confirm on pick; only fire confirm if window is still visible & enabled
        if (w != null && w.isVisible() && !w.isLocked()) {
            if (fireConfirmIfEnabled(w, "CardPicker")) return true;

            // Multi-card group condition fallback (e.g. "choose 2 cards with different colors / total level <= N")
            if (condition != null) {
                int targetSize = (choiceLogic == ChoiceLogic.BOOLEAN && maxPicks > 0) ? maxPicks : Math.max(1, minPicks);
                List<Card3D> subset = findValidCardSubset(validCards, condition, targetSize);
                if (subset != null && !subset.isEmpty()) {
                    clearCardPickerSelections(picker);
                    for (Card3D c3d : subset) {
                        if (!w.isVisible() || w.isLocked() || isPickerLocked(picker)) break;
                        if (!picker.getPickedList().contains(c3d)) picker.pick(c3d);
                    }
                    if (!w.isVisible() || w.isLocked()) return true;
                    if (fireConfirmIfEnabled(w, "CardPicker(subset)")) return true;
                }
            }

            // Under-pick fallback: pick ONLY unpicked valid cards until confirm enables
            for (Card3D c3d : validCards) {
                if (!w.isVisible() || w.isLocked() || isClickableButton(w.getConfirmButton())) break;
                if (!picker.getPickedList().contains(c3d)) {
                    picker.pick(c3d);
                }
            }
            if (!w.isVisible() || w.isLocked()) return true;
            if (fireConfirmIfEnabled(w, "CardPicker(fallback)")) return true;

            // Last resort when optional (minPicks == 0): clear all picks and Skip/Confirm
            if (minPicks == 0 && picker.getPickedCount() > 0) {
                clearCardPickerSelections(picker);
                return fireConfirmIfEnabled(w, "CardPicker(skipFallback)");
            }
            return false;
        }
        return true;
    }

    @SuppressWarnings("unchecked")
    private boolean handleZonePicker(ZonePicker picker, OverlayWindow w, AiBoardSnapshot state) {
        int minPicks = getPickerInt(picker, "minPicks", 1);
        int maxPicks = getPickerInt(picker, "maxPicks", 1);
        PickValidator<FieldZone> validator = getField(picker, "validator", PickValidator.class);
        ConditionHandler<FieldZone> cond = picker.getCondition();

        List<FieldZone> allZones = collectAllSigniZones();
        List<FieldZone> validZones = new ArrayList<>();
        List<AiZoneOption> validOpts = new ArrayList<>();
        for (FieldZone fz : allZones) {
            if (fz == null) continue;
            if (validator != null) {
                try {
                    if (!validator.isPickValid(fz)) continue;
                } catch (Exception e) {
                    continue;
                }
            }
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
            LaneSnapshot ownL;
            LaneSnapshot oppL;
            if (own) {
                ownL = (pos != null) ? state.getOwnLane(pos) : null;
                oppL = (pos != null) ? state.getOppLane(pos) : null;
            } else {
                // For opponent's SIGNI zone at pos, the SIGNI IN this zone is oppL(pos),
                // and our facing lane is ownL(opposite(pos))!
                oppL = null;
                if (pos != null && state != null) {
                    for (LaneSnapshot l : state.oppLanes) {
                        if (l.pos == pos) { oppL = l; break; }
                    }
                }
                SIGNIZonePosition facingOwnPos = SIGNIZonePosition.getOppositeSIGNIPosition(pos);
                ownL = (facingOwnPos != null && state != null) ? state.getOwnLane(facingOwnPos) : null;
            }
            double curPower = own ? (ownL != null ? ownL.power : 0) : (oppL != null ? oppL.power : 0);
            boolean facingOccupied = own ? (oppL != null && oppL.occupied) : (ownL != null && ownL.occupied);
            double facingPower = own ? (oppL != null ? oppL.power : 0) : (ownL != null ? ownL.power : 0);
            validOpts.add(new AiZoneOption(idx, fz, pos, own,
                    fz.getTopCard() != null,
                    curPower,
                    facingOccupied,
                    facingPower));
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
            log("ZonePicker (valid=" + validZones.size() + ") -> preferred lane " + pref);
            picker.pick(chosenZone);
        } else {
            // If this ZonePicker was opened by an intentional PLAY_SIGNI (pref != null), always pick >= 1 valid zone
            // instead of picking 0 and cancelling into an infinite PLAY_SIGNI retry loop!
            int effMin = (pref != null && !validOpts.isEmpty()) ? Math.max(1, minPicks) : minPicks;
            AiPromptContext ctx = new AiPromptContext(PromptKind.TARGET_ZONE, "Zone", "", null, effMin == 0);
            List<Integer> picks = provider.chooseZoneIndices(state, ctx, validOpts, effMin, maxPicks);
            StringBuilder pickedNames = new StringBuilder();
            for (int idx : picks) {
                if (isPickerLocked(picker)) break;
                if (idx >= 0 && idx < validZones.size()) {
                    AiZoneOption zOpt = validOpts.get(idx);
                    picker.pick(validZones.get(idx));
                    if (!zOpt.isOwnZone && zOpt.position != null && state != null) {
                        AiStateSerializer.recordLockedOppSigniZone(state.turnCount, zOpt.position);
                    }
                    if (pickedNames.length() > 0) pickedNames.append(',');
                    pickedNames.append(zOpt.isOwnZone ? "OWN:" : "OPP:").append(zOpt.position);
                }
            }
            log("ZonePicker (valid=" + validZones.size() + ", min=" + minPicks + ") -> picking " + picks.size()
                    + (pickedNames.length() > 0 ? " [" + pickedNames + "]" : ""));
        }

        // Safety fallback: if validator/picker still needs more picks, pick remaining valid zones
        if (!isPickerLocked(picker) && picker.getPickedCount() < minPicks) {
            for (FieldZone fz : validZones) {
                if (isPickerLocked(picker) || picker.getPickedCount() >= minPicks) break;
                if (!picker.getPickedList().contains(fz)) {
                    picker.pick(fz);
                }
            }
        }

        if (w != null && w.isVisible() && !w.isLocked()) {
            return fireConfirmIfEnabled(w, "ZonePicker");
        }
        return true;
    }

    private static String shortSnippet(String s, int maxLen) {
        if (s == null) return "";
        String clean = s.replaceAll("\\s+", " ").trim();
        return (clean.length() > maxLen) ? clean.substring(0, maxLen) + "..." : clean;
    }

    private static String formatPickedCardNames(List<AiCardOption> validOpts, List<Integer> chosen) {
        if (chosen == null || chosen.isEmpty()) return "0 []";
        StringBuilder sb = new StringBuilder();
        sb.append(chosen.size()).append(" [");
        for (int i = 0; i < chosen.size(); i++) {
            if (i > 0) sb.append(", ");
            int idx = chosen.get(i);
            if (validOpts != null && idx >= 0 && idx < validOpts.size()) {
                AiCardOption opt = validOpts.get(idx);
                String name = (opt.name != null && !opt.name.isEmpty()) ? opt.name : ("#" + idx);
                sb.append(name);
                if (opt.location != null) sb.append(" (").append(opt.location.name()).append(")");
            } else {
                sb.append("#").append(idx);
            }
        }
        return sb.append("]").toString();
    }

    private static String formatPickedModeLabels(List<String> labels, List<Integer> picks) {
        if (picks == null || picks.isEmpty()) return "[]";
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < picks.size(); i++) {
            if (i > 0) sb.append(", ");
            int idx = picks.get(i);
            sb.append(idx);
            if (labels != null && idx >= 0 && idx < labels.size()) {
                String lbl = shortSnippet(labels.get(idx), 45);
                if (!lbl.isEmpty()) sb.append(": \"").append(lbl).append("\"");
            }
        }
        return sb.append("]").toString();
    }
}
