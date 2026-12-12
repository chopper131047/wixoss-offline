package offline.ai;

import javafx.scene.Node;
import javafx.scene.control.Button;
import javafx.scene.control.CheckBox;
import javafx.scene.control.ListView;
import javafx.scene.control.RadioButton;
import javafx.scene.input.MouseButton;
import javafx.scene.input.MouseEvent;
import javafx.scene.layout.HBox;
import javafx.scene.layout.VBox;
import offline.ai.AiDecisionProvider.AiCardOption;
import offline.ai.AiDecisionProvider.AiCatalogOption;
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
import open.batoru.data.ability.AbilityConst.ChoiceLogic;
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
import java.util.HashSet;
import java.util.Set;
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
                log("Choice (" + kind + ") -> " + (yes ? "YES" : "NO"));
                primary.fire();
                return true;
            }
            // e.g. OverlayWindowChoice.lockOptions() disables Yes and only leaves No enabled
            if (isClickableButton(alternate)) {
                log("Choice (" + kind + ", locked-fallback) -> " + (yes ? "NO" : "YES"));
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
        log("ChoiceMode (enabled=" + enabledRows.size() + ", min=" + minPicks + ", max=" + maxPicks + ") -> picking " + picks);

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
        TargetHint hint = (liveHint != null) ? liveHint : refineTargetHint(inferTargetHint(title, enrichedDesc), title, enrichedDesc, validOpts);
        AiPromptContext ctx = new AiPromptContext(kind, title, enrichedDesc, hint, minPicks == 0);
        List<Integer> rawChosen = provider.chooseCardIndices(state, ctx, validOpts, minPicks, maxPicks);
        if (rawChosen == null) return false; // Waiting for async LLM response
        List<Integer> chosen = adjustForChoiceLogic(
                rawChosen, validCards.size(), minPicks, maxPicks, choiceLogic);

        log("CardPicker (" + kind + ", valid=" + validCards.size() + ", min=" + minPicks + ", max=" + maxPicks + ") -> picking " + chosen.size());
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

    private static List<Card3D> collectValidCandidates(List<Card3D> source, PickValidator<Card3D> validator,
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

    private static List<Integer> adjustForChoiceLogic(List<Integer> chosen, int validCount,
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

    private static List<Card3D> findValidCardSubset(List<Card3D> candidates, ConditionHandler<CardIndex> condition, int size) {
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

    private static Card3D getCardEntryCard(Node n) {
        Card3D entryCard = getField(n, "card3D", Card3D.class);
        if (entryCard == null) entryCard = getField(n, "card", Card3D.class);
        return entryCard;
    }

    private static void clickCardEntryForCard(HBox contentBox, Card3D card) {
        if (contentBox == null || card == null) return;
        for (Node n : contentBox.getChildren()) {
            if (getCardEntryCard(n) == card) {
                fireClick(n);
                return;
            }
        }
    }

    private static void clearCardListSelections(OverlayWindowCardList w, HBox contentBox) {
        if (w == null || contentBox == null) return;
        for (Card3D c : new ArrayList<>(w.getPickedList())) {
            clickCardEntryForCard(contentBox, c);
        }
    }

    private static void clearCardPickerSelections(CardPicker picker) {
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

    private static void recordDefenseTargetIfOpponent(AiBoardSnapshot state, AiCardOption opt, Card3D c3d) {
        if (state == null || opt == null || opt.isOwnCard) return;
        if (!state.ownTurn || state.phase == open.batoru.core.gameplay.GameConst.GamePhase.ATTACK_DEF) {
            if (c3d != null && c3d.getCardIndex() != null) {
                AiStateSerializer.recordNeutralizedOppCard(state.turnCount, c3d.getCardIndex().getId());
            }
        }
    }

    private static void recordDefenseTargetIfOpponentCard(AiBoardSnapshot state, Card3D c3d) {
        if (state == null || c3d == null || c3d.getCardIndex() == null) return;
        if (!state.ownTurn || state.phase == open.batoru.core.gameplay.GameConst.GamePhase.ATTACK_DEF) {
            AiCardOption opt = AiStateSerializer.toCardOption(0, c3d, c3d.getCardIndex());
            if (!opt.isOwnCard) {
                AiStateSerializer.recordNeutralizedOppCard(state.turnCount, c3d.getCardIndex().getId());
            }
        }
    }

    private static void recordAttachTargetIfOwnSigni(AiBoardSnapshot state, TargetHint hint, AiCardOption opt) {
        if (hint != TargetHint.ATTACH || opt == null || !opt.isOwnCard) return;
        if (opt.location == open.batoru.core.gameplay.GameConst.CardLocation.SIGNI_LEFT
                || opt.location == open.batoru.core.gameplay.GameConst.CardLocation.SIGNI_CENTER
                || opt.location == open.batoru.core.gameplay.GameConst.CardLocation.SIGNI_RIGHT) {
            AiStateSerializer.recordPendingAttachTarget(state, opt);
        } else {
            // Step 2 (choosing the Acce card itself from LRIG Deck / Deck / Hand / Trash) completed
            AiStateSerializer.clearPendingAttachTarget();
        }
    }

    private static PromptKind inferPromptKind(String title, String desc, PromptKind fallback) {
        String combined = (title + " " + desc).toLowerCase();
        if (combined.contains("mulligan") || combined.contains("redraw") || combined.contains("replace")) return PromptKind.MULLIGAN;
        if (combined.contains("ener charge") || combined.contains("put into ener") || combined.contains("ener zone")) return PromptKind.ENER_CHARGE;
        if (combined.contains("search") || combined.contains("look at") || combined.contains("add") && combined.contains("to your hand")) return PromptKind.SEARCH_DECK;
        if (combined.contains("discard")) return PromptKind.DISCARD;
        if (combined.contains("exceed")) return PromptKind.EXCEED;
        if (combined.contains("guard")) return PromptKind.GUARD_YES_NO;
        return fallback;
    }

    private static String enrichWithResolvingAbilityDesc(String desc) {
        String base = desc != null ? desc : "";
        try {
            Ability ab = open.batoru.core.gameplay.EffectBucket.getCurrentResolvingAbility();
            if (ab == null) ab = open.batoru.core.gameplay.EffectBucket.getLastAbility();
            if (ab != null) {
                String abDesc = AiAbilityClassifier.extractRawDescription(ab);
                if (abDesc != null && !abDesc.isEmpty() && !base.contains(abDesc)) {
                    return base.isEmpty() ? abDesc : (base + " | " + abDesc);
                }
            }
        } catch (Exception ignored) {}
        return base;
    }

    @SuppressWarnings("unchecked")
    private static TargetHint getActiveActionTargetHint() {
        try {
            Game g = Game.getCurrentGame();
            if (g == null || g.getActionQueue() == null) return null;
            java.util.NavigableMap<Integer, Object> waiting = getField(g.getActionQueue(), "waitingActions", java.util.NavigableMap.class);
            if (waiting == null || waiting.isEmpty()) return null;
            Object activeAction = waiting.firstEntry().getValue();
            if (activeAction == null) return null;
            open.batoru.core.gameplay.pickers.TargetFilter tf = getField(activeAction, "filter", open.batoru.core.gameplay.pickers.TargetFilter.class);
            return (tf != null) ? tf.getHintTargetType() : null;
        } catch (Exception ignored) {
            return null;
        }
    }

    private static TargetHint inferTargetHint(String title, String desc) {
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
        if (s.contains("power")) return s.contains("-") ? TargetHint.MINUS : TargetHint.PLUS;
        return null;
    }

    private static PromptKind refinePromptKind(PromptKind kind, List<AiCardOption> validOpts) {
        if (validOpts == null || validOpts.isEmpty()) return kind;
        boolean allLookedOrDeck = true;
        for (AiCardOption o : validOpts) {
            if (o.location != open.batoru.core.gameplay.GameConst.CardLocation.LOOKED
                    && o.location != open.batoru.core.gameplay.GameConst.CardLocation.DECK_MAIN) {
                allLookedOrDeck = false;
                break;
            }
        }
        if (allLookedOrDeck && kind == PromptKind.DISCARD) {
            return PromptKind.SEARCH_DECK;
        }
        return kind;
    }

    private static TargetHint refineTargetHint(TargetHint hint, String title, String desc, List<AiCardOption> validOpts) {
        if (validOpts == null || validOpts.isEmpty()) return hint;
        boolean allLookedOrDeck = true;
        for (AiCardOption o : validOpts) {
            if (o.location != open.batoru.core.gameplay.GameConst.CardLocation.LOOKED
                    && o.location != open.batoru.core.gameplay.GameConst.CardLocation.DECK_MAIN) {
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
            if (o.location != open.batoru.core.gameplay.GameConst.CardLocation.HAND) allHand = false;
            if (o.location != open.batoru.core.gameplay.GameConst.CardLocation.TRASH) allTrash = false;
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

    private static CardColor getPrimaryEnerGroupColor(FieldZoneEnerGroup g) {
        if (g == null || g.getEnerColorsList() == null || g.getEnerColorsList().isEmpty()) return CardColor.COLORLESS;
        for (EnerColor ec : g.getEnerColorsList()) {
            if (ec != null && ec.getColor() != null && ec.getColor() != CardColor.COLORLESS) {
                return ec.getColor();
            }
        }
        return CardColor.COLORLESS;
    }

    private static String extractNodeText(Node node) {
        if (node == null) return "";
        StringBuilder sb = new StringBuilder();
        collectNodeText(node, sb);
        return sb.toString().trim();
    }

    private static void collectNodeText(Node node, StringBuilder sb) {
        if (node == null) return;
        if (node instanceof javafx.scene.text.Text) {
            String t = ((javafx.scene.text.Text) node).getText();
            if (t != null && !t.isEmpty()) {
                if (sb.length() > 0) sb.append(' ');
                sb.append(t.trim());
            }
            return;
        }
        if (node instanceof javafx.scene.control.Labeled) {
            String t = ((javafx.scene.control.Labeled) node).getText();
            if (t != null && !t.isEmpty()) {
                if (sb.length() > 0) sb.append(' ');
                sb.append(t.trim());
            }
            return;
        }
        if (node instanceof javafx.scene.control.ScrollPane) {
            collectNodeText(((javafx.scene.control.ScrollPane) node).getContent(), sb);
            return;
        }
        if (node instanceof javafx.scene.Parent) {
            for (Node child : ((javafx.scene.Parent) node).getChildrenUnmodifiable()) {
                collectNodeText(child, sb);
            }
        }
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
        if (node instanceof javafx.scene.control.ScrollPane) {
            collectCheckBoxes(((javafx.scene.control.ScrollPane) node).getContent(), outBoxes, outLabels);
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

    private static boolean isClickableButton(Button b) {
        return b != null && b.isVisible() && !b.isDisabled();
    }

    private static boolean hasAnyClickableButton(OverlayWindow w) {
        if (w == null) return false;
        for (int i = 0; i < w.getTotalButtons(); i++) {
            try {
                if (isClickableButton(w.getButton(i))) return true;
            } catch (Exception ignored) {}
        }
        return isClickableButton(w.getConfirmButton());
    }

    private static boolean isWindowLockedForInput(OverlayWindow w) {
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
