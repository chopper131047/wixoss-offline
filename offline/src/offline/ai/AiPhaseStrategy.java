package offline.ai;

import offline.ai.AiAbilityClassifier.AbilityProfile;
import offline.ai.AiDecisionProvider.AiCardOption;
import offline.ai.AiDecisionProvider.AiFreeAction;
import offline.ai.AiDecisionProvider.FreeActionKind;
import offline.ai.AiMainPhasePlanner.LanePlan;
import offline.ai.AiStateSerializer.AiBoardSnapshot;
import offline.ai.AiStateSerializer.LaneSnapshot;
import open.batoru.catalog.description.DescriptionParser;
import open.batoru.core.Deck.DeckType;
import open.batoru.core.Game;
import open.batoru.core.Game.GamePlayerRole;
import open.batoru.core.gameplay.CardIndex;
import open.batoru.core.gameplay.CutInResponse;
import open.batoru.core.gameplay.GameConst.CardStateFlag;
import open.batoru.core.gameplay.GameConst.GamePhase;
import open.batoru.core.gameplay.GameConst.SIGNIZonePosition;
import open.batoru.core.gameplay.GameRules;
import open.batoru.core.gameplay.control.PlayerControl;
import open.batoru.core.gameplay.control.UtilAbilityAvailableControl;
import open.batoru.core.gameplay.control.UtilCardPlayableControl;
import open.batoru.core.gameplay.control.UtilCardPlayableControl.PlayableResult;
import open.batoru.data.Card;
import open.batoru.data.CardConst.CardType;
import open.batoru.data.CardConst.UseTiming;
import open.batoru.data.ability.Ability;
import open.batoru.data.ability.AbilityCondition.ConditionState;
import open.batoru.data.ability.SpellAbility;
import open.batoru.game.GameField;
import open.batoru.game.PlayerField;
import open.batoru.game.ZoneSIGNI;
import open.batoru.game._3d.Card3D;
import open.batoru.ui.UI;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Generates legal idle-phase free actions using Open!batoru's real rules engine
 * (UtilCardPlayableControl & UtilAbilityAvailableControl) and delegates selection to AiDecisionProvider.
 */
public final class AiPhaseStrategy {

    private final AiDecisionProvider provider;
    private final AiDifficulty difficulty;
    private final AiOverlayResolver overlayResolver;

    /** Tracks turn count to reset per-turn activation counters (prevents infinite 0-cost loops). */
    private int lastTrackedTurn = -1;
    private int mainPhaseActionsThisTurn = 0;
    private final Map<String, Integer> abilityUsesThisTurn = new HashMap<>();

    /** Tracks failed ATTACK_SIGNI / PLAY_SIGNI clicks at the same ActionQueue order (prevents infinite loops). */
    private int lastSigniAttackOrder = -1;
    private final Map<Integer, Integer> signiAttackAttemptsAtOrder = new HashMap<>();
    private int lastMainPlayOrder = -1;
    private final Map<Integer, Integer> playSigniAttemptsAtOrder = new HashMap<>();

    public AiPhaseStrategy(AiDecisionProvider provider, AiDifficulty difficulty, AiOverlayResolver overlayResolver) {
        this.provider = provider;
        this.difficulty = difficulty != null ? difficulty : AiDifficulty.NORMAL;
        this.overlayResolver = overlayResolver;
    }

    /**
     * Executes one free action if it is AI's turn to act (or AI's Cut-In / Defense window).
     * Returns true if an action was initiated.
     */
    public boolean stepIdlePhase(AiBoardSnapshot state) {
        Game game = Game.getCurrentGame();
        if (game == null || game.getGameState() != Game.GameState.IN_PROGRESS) return false;
        GameRules rules = game.getGameRules();
        PlayerControl pc = game.getPlayerControl();
        if (rules == null || pc == null) return false;

        if (state.turnCount != lastTrackedTurn) {
            lastTrackedTurn = state.turnCount;
            mainPhaseActionsThisTurn = 0;
            abilityUsesThisTurn.clear();
        }

        // 0. Check Spell Cut-In Response (opponent cast a spell and AI can respond)
        CutInResponse cutIn = (rules.getEffectProcessor() != null)
                ? rules.getEffectProcessor().getCutInResponse() : null;
        if (cutIn != null && cutIn.isWaitingForOpponentResponse()) {
            // Only pass if WE are the opponent responding to Cut-In (never the Spell/ARTS caster!)
            CardIndex cutSrc = cutIn.getSourceCardIndex();
            if (cutSrc == null || cutSrc.getCurrentOwnerSafe() != game.getPlayerRole()) {
                System.out.println("[AI] Passing Cut-In response");
                pc.onManualPhaseNext();
                return true;
            }
            return false;
        }

        GamePhase phase = state.phase;
        if (phase == null) return false;

        // 1. Opponent's Attack Phase -> ATTACK_DEF (AI's Defense Step: Assist LRIG / ARTS Cut-In!)
        if (!state.ownTurn) {
            if (phase == GamePhase.ATTACK_DEF) {
                return handleDefenseStep(state, pc);
            }
            return false;
        }

        // 2. AI's Own Turn
        switch (phase) {
            case MAIN:
                return handleMainPhase(state, pc);
            case ATTACK_PRE:
                return handleAttackPreStep(state, pc);
            case ATTACK_SIGNI:
                return handleSigniAttackStep(state, pc);
            case ATTACK_LRIG:
                return handleLrigAttackStep(state, pc);
            default:
                return false;
        }
    }

    // ==================== MAIN PHASE ====================

    private boolean handleMainPhase(AiBoardSnapshot state, PlayerControl pc) {
        AiTurnLookahead.getOrComputePlan(state, difficulty);
        List<AiFreeAction> legal = new ArrayList<>();
        legal.add(AiFreeAction.pass("end main phase"));

        // Safety cap to prevent infinite 0-cost loops
        Game curMainGame = Game.getCurrentGame();
        int curMainOrder = (curMainGame != null && curMainGame.getActionQueue() != null)
                ? curMainGame.getActionQueue().getLastProcessedOrder() : -1;
        if (curMainOrder != lastMainPlayOrder) {
            lastMainPlayOrder = curMainOrder;
            playSigniAttemptsAtOrder.clear();
        }
        if (mainPhaseActionsThisTurn < 12) {
            GameField gf = UI.getTabGame().getFieldScene().getGameField();
            PlayerField own = gf.getBottomPlayerField();
            GamePlayerRole myRole = Game.getCurrentGame().getPlayerRole();

            // A. Playable SIGNI & Spells from Hand
            if (own.getHand() != null) {
                List<Card3D> handCards = own.getHand().getZoneCardList();
                List<AiCardOption> playableSigniOpts = new ArrayList<>();
                Map<Integer, Card3D> playableSigniCardMap = new HashMap<>();
                Map<Integer, CardIndex> playableSigniCiMap = new HashMap<>();

                for (int hIdx = 0; hIdx < handCards.size(); hIdx++) {
                    Card3D c3d = handCards.get(hIdx);
                    CardIndex ci = c3d.getCardIndex();
                    if (ci == null || ci.getCardReference() == null) continue;
                    Card ref = ci.getCardReference();
                    PlayableResult pr = UtilCardPlayableControl.isPlayable(myRole, ci, null);
                    if (pr != PlayableResult.OK) continue;

                    if (ref.getType() == CardType.SIGNI) {
                        if (playSigniAttemptsAtOrder.getOrDefault(ci.getId(), 0) >= 2) continue;
                        AiCardOption opt = AiStateSerializer.toCardOption(hIdx, c3d, ci);
                        playableSigniOpts.add(opt);
                        playableSigniCardMap.put(hIdx, c3d);
                        playableSigniCiMap.put(hIdx, ci);
                    } else if (ref.getType() == CardType.SPELL) {
                        SpellAbility spellAb = SpellAbility.findSpellAbility(ci).orElse(null);
                        if (spellAb == null || isAbilityUseful(spellAb, state, false, false)) {
                            AbilityProfile prof = AiAbilityClassifier.classify(spellAb);
                            double score = difficulty.useThreeLanePlanner
                                    ? AiMainPhasePlanner.scoreMainPhaseAbility(state, prof, false, difficulty)
                                    : (state.ownEnerTotal > AiBoardEvaluator.calculateEnerReserve(state, difficulty) ? 28.0 : -10.0);
                            // Never pass deliberately negative-scored Spells (e.g. violating Ener reserve) to LLM
                            boolean allowOption = score > 0.0 || (provider.isLlmHybridMode() && score > -2.0);
                            if (allowOption) {
                                String snippet = AiAbilityClassifier.cleanCardTextForPrompt(
                                        spellAb != null ? AiAbilityClassifier.extractRawDescription(spellAb) : ref.getDescription(), 110);
                                legal.add(new AiFreeAction(FreeActionKind.CAST_SPELL,
                                        AiAbilityClassifier.describeCompact(ref.getName(), prof),
                                        c3d, ci, null, null, score, snippet));
                            }
                        }
                    }
                }

                // Exact 3-lane Limit Knapsack optimizer on NORMAL / HARD
                LanePlan lanePlan = difficulty.useThreeLanePlanner
                        ? AiMainPhasePlanner.computeOptimalLanePlan(state, playableSigniOpts, difficulty)
                        : null;

                for (AiCardOption opt : playableSigniOpts) {
                    Card3D c3d = playableSigniCardMap.get(opt.index);
                    CardIndex ci = playableSigniCiMap.get(opt.index);
                    Card ref = ci.getCardReference();
                    SIGNIZonePosition plannedLane = (lanePlan != null) ? lanePlan.plannedPlays.get(opt.index) : null;

                    for (SIGNIZonePosition lane : SIGNIZonePosition.values()) {
                        if (!UtilCardPlayableControl.isZoneAvailable(myRole, ci, null, lane.location)) continue;
                        double score = AiBoardEvaluator.scoreSigniPlay(state, opt, lane, difficulty);
                        if (lanePlan != null && !lanePlan.plannedPlays.isEmpty()) {
                            if (plannedLane == lane) {
                                score += 45.0; // Strongly prefer moves that assemble the globally optimal 3-lane board
                            } else if (plannedLane != null) {
                                score -= 18.0;
                            } else if (lanePlan.gainOverCurrent > 15.0) {
                                score -= 22.0; // Don't waste Limit on a SIGNI excluded from the optimal 3-lane board
                            }
                        }
                        if (score > 0.0) {
                            String snippet = (opt.hasEnterAbility || opt.hasOnAttackAbility || opt.hasActionAbility)
                                    ? AiAbilityClassifier.cleanCardTextForPrompt(opt.abilitySummary, 95) : "";
                            legal.add(new AiFreeAction(FreeActionKind.PLAY_SIGNI,
                                    ref.getName() + " -> " + lane.name(),
                                    c3d, ci, null, lane, score, snippet));
                        }
                    }
                }
            }

            // B. Available LRIG Deck abilities (Assist LRIG Grow, Piece, ARTS, Key)
            List<Ability> lrigAbilities = UtilAbilityAvailableControl.getAvailableLRIGDeckAbilities(UseTiming.MAIN);
            if (lrigAbilities != null) {
                for (int i = 0; i < lrigAbilities.size(); i++) {
                    Ability ab = lrigAbilities.get(i);
                    if (ab == null || !isAbilityUseful(ab, state, false, false)) continue;
                    String key = "LRIG:" + ab.getSourceCardId() + ":" + ab.getAbilityId();
                    if (abilityUsesThisTurn.getOrDefault(key, 0) >= 2) continue;
                    AbilityProfile prof = AiAbilityClassifier.classify(ab);
                    double score = scoreLrigDeckAbility(state, ab, false);
                    // Never pass through deliberately held/penalized finite LRIG Deck ARTS (e.g. Lv1 patience or Ener reserve);
                    // only allow pass-through for unclassified non-ARTS LRIG Deck pieces/keys.
                    boolean allowOption = score > 0.0 || (!prof.isArts && provider.isLlmHybridMode() && score > -20.0);
                    if (allowOption) {
                        String compact = AiAbilityClassifier.describeCompact(resolveAbilityCardName(ab), prof);
                        String snippet = AiAbilityClassifier.cleanCardTextForPrompt(prof.activeDescription, 110);
                        legal.add(new AiFreeAction(FreeActionKind.USE_LRIG_DECK_ABILITY,
                                compact + " @" + i, null, null, ab, null, score, snippet));
                    }
                }
            }

            // C. Available Action Abilities on own Center LRIG, Assist LRIGs, and SIGNI
            collectFieldActionAbilities(own.getLRIGZone() != null ? own.getLRIGZone().getTopCard() : null, null, state, legal);
            collectFieldActionAbilities(own.getLRIGAssistZoneLeft() != null ? own.getLRIGAssistZoneLeft().getTopCard() : null, null, state, legal);
            collectFieldActionAbilities(own.getLRIGAssistZoneRight() != null ? own.getLRIGAssistZoneRight().getTopCard() : null, null, state, legal);
            for (SIGNIZonePosition pos : SIGNIZonePosition.values()) {
                ZoneSIGNI zs = own.getSIGNIZone(pos);
                collectFieldActionAbilities(zs != null ? zs.getTopCard() : null, state.getOwnLane(pos), state, legal);
            }
        }

        AiFreeAction chosen = provider.chooseFreeAction(state, legal);
        if (chosen != null && chosen.kind == FreeActionKind.PLAY_SIGNI && chosen.cardIndex != null) {
            playSigniAttemptsAtOrder.merge(chosen.cardIndex.getId(), 1, Integer::sum);
        }
        return executeFreeAction(state, chosen, pc, UseTiming.MAIN);
    }

    private void collectFieldActionAbilities(Card3D c3d, LaneSnapshot sourceLane, AiBoardSnapshot state, List<AiFreeAction> legal) {
        if (c3d == null || c3d.getCardIndex() == null) return;
        CardIndex ci = c3d.getCardIndex();
        List<Ability> abs = UtilAbilityAvailableControl.getAvailableActionAbilities(UseTiming.MAIN, ci);
        if (abs == null || abs.isEmpty()) return;

        int reserve = AiBoardEvaluator.calculateEnerReserve(state, difficulty);
        for (int i = 0; i < abs.size(); i++) {
            Ability ab = abs.get(i);
            if (ab == null || !isAbilityUseful(ab, state, false, false)) continue;
            AbilityProfile prof = AiAbilityClassifier.classify(ab);
            String key = "ACT:" + ab.getSourceCardId() + ":" + ab.getAbilityId();
            // Never repeat a non-stackable keyword grant (e.g. Tacos Lancer) twice on the same card!
            int maxUses = prof.isNonStackableKeywordGrant() ? 1 : 2;
            if (abilityUsesThisTurn.getOrDefault(key, 0) >= maxUses) continue;
            double score;
            if (difficulty.useThreeLanePlanner) {
                score = AiMainPhasePlanner.scoreMainPhaseAbility(state, prof, false, sourceLane, difficulty);
            } else {
                score = (state.ownEnerTotal > reserve) ? 24.0 : 12.0;
            }
            // Never pass deliberately negative-scored field abilities (e.g. -5.0 Coin waste) to LLM
            if (score <= 0.0 && !(provider.isLlmHybridMode() && score > -2.0)) continue;
            String name = ci.getCardReference() != null ? ci.getCardReference().getName() : ("Card#" + ci.getId());
            String compact = AiAbilityClassifier.describeCompact(name, prof);
            String snippet = AiAbilityClassifier.cleanCardTextForPrompt(prof.activeDescription, 110);
            legal.add(new AiFreeAction(FreeActionKind.ACTIVATE_FIELD_ABILITY,
                    compact + " @" + i, c3d, ci, ab, null, score, snippet));
        }
    }

    private double scoreLrigDeckAbility(AiBoardSnapshot state, Ability ab, boolean isDefense) {
        if (isDefense) {
            return AiMainPhasePlanner.scoreDefenseAbility(state, AiAbilityClassifier.classify(ab), difficulty);
        }
        if (difficulty == AiDifficulty.EASY) {
            int reserve = AiBoardEvaluator.calculateEnerReserve(state, difficulty);
            return (state.ownEnerTotal >= reserve) ? 14.0 : -10.0;
        }
        return AiMainPhasePlanner.scoreMainPhaseAbility(state, AiAbilityClassifier.classify(ab), true, difficulty);
    }

    // ==================== ATTACK PHASE ====================

    private boolean handleAttackPreStep(AiBoardSnapshot state, PlayerControl pc) {
        AiTurnLookahead.getOrComputePlan(state, difficulty);
        List<AiFreeAction> legal = new ArrayList<>();
        legal.add(AiFreeAction.pass("end attack pre-step"));

        // Use Attack-timing LRIG Deck abilities when pushing damage or lethal on Normal/Hard
        if (difficulty.useLethalAwareness) {
            List<Ability> lrigAbilities = UtilAbilityAvailableControl.getAvailableLRIGDeckAbilities(UseTiming.ATTACK);
            if (lrigAbilities != null) {
                for (int i = 0; i < lrigAbilities.size(); i++) {
                    Ability ab = lrigAbilities.get(i);
                    if (ab == null || !isAbilityUseful(ab, state, false, true)) continue;
                    String key = "LRIG_ATK:" + ab.getSourceCardId() + ":" + ab.getAbilityId();
                    if (abilityUsesThisTurn.getOrDefault(key, 0) >= 1) continue;
                    AbilityProfile prof = AiAbilityClassifier.classify(ab);
                    String cardName = resolveAbilityCardName(ab);
                    double score = AiMainPhasePlanner.scoreAttackPreAbility(state, prof, cardName, difficulty);
                    if (score > 0.0) {
                        String compact = AiAbilityClassifier.describeCompact(cardName, prof);
                        String snippet = AiAbilityClassifier.cleanCardTextForPrompt(prof.activeDescription, 110);
                        legal.add(new AiFreeAction(FreeActionKind.USE_LRIG_DECK_ABILITY,
                                compact + " @" + i, null, null, ab, null, score, snippet));
                    }
                }
            }
        }

        AiFreeAction chosen = provider.chooseFreeAction(state, legal);
        return executeFreeAction(state, chosen, pc, UseTiming.ATTACK);
    }

    private boolean handleDefenseStep(AiBoardSnapshot state, PlayerControl pc) {
        AiTurnLookahead.getOrComputePlan(state, difficulty);
        List<AiFreeAction> legal = new ArrayList<>();
        legal.add(AiFreeAction.pass("end defense step"));

        if (difficulty.useDefensiveCutIn) {
            List<Ability> lrigAbilities = UtilAbilityAvailableControl.getAvailableLRIGDeckAbilities(UseTiming.ATTACK);
            if (lrigAbilities != null) {
                for (int i = 0; i < lrigAbilities.size(); i++) {
                    Ability ab = lrigAbilities.get(i);
                    if (ab == null || !isAbilityUseful(ab, state, true, false)) continue;
                    String key = "LRIG_DEF:" + ab.getSourceCardId() + ":" + ab.getAbilityId();
                    if (abilityUsesThisTurn.getOrDefault(key, 0) >= 1) continue;
                    AbilityProfile prof = AiAbilityClassifier.classify(ab);
                    double score = AiMainPhasePlanner.scoreDefenseAbility(state, prof, difficulty);
                    if (score > 0.0) {
                        String compact = AiAbilityClassifier.describeCompact(resolveAbilityCardName(ab), prof);
                        String snippet = AiAbilityClassifier.cleanCardTextForPrompt(prof.activeDescription, 110);
                        legal.add(new AiFreeAction(FreeActionKind.USE_LRIG_DECK_ABILITY,
                                compact + " @" + i, null, null, ab, null, score, snippet));
                    }
                }
            }
        }

        AiFreeAction chosen = provider.chooseFreeAction(state, legal);
        if (chosen != null && chosen.kind == FreeActionKind.USE_LRIG_DECK_ABILITY && chosen.ability != null) {
            int blocks = AiMainPhasePlanner.estimateGrantedDamageBlocks(AiAbilityClassifier.classify(chosen.ability));
            AiStateSerializer.recordDefenseArtsUsed(state.turnCount, blocks);
        }
        return executeFreeAction(state, chosen, pc, UseTiming.ATTACK);
    }

    private boolean handleSigniAttackStep(AiBoardSnapshot state, PlayerControl pc) {
        List<AiFreeAction> legal = new ArrayList<>();
        legal.add(AiFreeAction.pass("done SIGNI attacks"));

        Game curGame = Game.getCurrentGame();
        int curOrder = (curGame != null && curGame.getActionQueue() != null)
                ? curGame.getActionQueue().getLastProcessedOrder() : -1;
        if (curOrder != lastSigniAttackOrder) {
            lastSigniAttackOrder = curOrder;
            signiAttackAttemptsAtOrder.clear();
        }

        GameField gf = UI.getTabGame().getFieldScene().getGameField();
        PlayerField own = gf.getBottomPlayerField();
        for (SIGNIZonePosition pos : SIGNIZonePosition.values()) {
            ZoneSIGNI zs = own.getSIGNIZone(pos);
            if (zs == null || zs.getTopCard() == null || zs.getTopCard().getCardIndex() == null) continue;
            Card3D c3d = zs.getTopCard();
            CardIndex ci = c3d.getCardIndex();
            if (ci.getIndexedInstance() == null) continue;
            if (ci.getIndexedInstance().isState(CardStateFlag.DOWNED)) continue;
            // If clicking this SIGNI already failed to initiate an attack at this exact ActionQueue order
            // (e.g. blocked by CardRuleCheckType.CAN_ATTACK / Viola / zone lock), skip it so we never loop!
            if (signiAttackAttemptsAtOrder.getOrDefault(ci.getId(), 0) >= 2) continue;

            LaneSnapshot ownLane = state.getOwnLane(pos);
            double score = (ownLane != null)
                    ? AiMainPhasePlanner.scoreSigniAttackOrder(state, ownLane, difficulty)
                    : 50.0;
            if (score <= 0.0) continue;

            String name = ci.getCardReference() != null ? ci.getCardReference().getName() : pos.name();
            legal.add(new AiFreeAction(FreeActionKind.ATTACK_SIGNI, name + " (" + pos.name() + ")", c3d, ci, null, pos, score));
        }

        AiFreeAction chosen = provider.chooseFreeAction(state, legal);
        if (chosen != null && chosen.kind == FreeActionKind.ATTACK_SIGNI && chosen.cardIndex != null) {
            signiAttackAttemptsAtOrder.merge(chosen.cardIndex.getId(), 1, Integer::sum);
        }
        return executeFreeAction(state, chosen, pc, UseTiming.ATTACK);
    }

    private boolean handleLrigAttackStep(AiBoardSnapshot state, PlayerControl pc) {
        GameField gf = UI.getTabGame().getFieldScene().getGameField();
        PlayerField own = gf.getBottomPlayerField();
        Card3D lrig = (own.getLRIGZone() != null) ? own.getLRIGZone().getTopCard() : null;
        if (lrig != null && lrig.getCardIndex() != null && lrig.getCardIndex().getIndexedInstance() != null
                && !lrig.getCardIndex().getIndexedInstance().isState(CardStateFlag.DOWNED)) {
            AiFreeAction atk = new AiFreeAction(FreeActionKind.ATTACK_LRIG, "Center LRIG Attack", lrig, lrig.getCardIndex(), null, null, 100.0);
            return executeFreeAction(state, atk, pc, UseTiming.ATTACK);
        }
        return executeFreeAction(state, AiFreeAction.pass("LRIG already downed"), pc, UseTiming.ATTACK);
    }

    // ==================== Action Execution ====================

    private static String resolveAbilityCardName(Ability ab) {
        CardIndex src = AiAbilityClassifier.resolveSourceCardIndex(ab);
        if (src != null && src.getCardReference() != null && src.getCardReference().getName() != null) {
            return src.getCardReference().getName();
        }
        return ab != null ? ("Card#" + ab.getSourceCardId()) : "Card";
    }

    private boolean executeFreeAction(AiBoardSnapshot state, AiFreeAction action, PlayerControl pc, int timing) {
        if (action != null && action.kind == FreeActionKind.WAIT_ASYNC) {
            return false; // Waiting for background LLM response without blocking JavaFX thread
        }
        if (action == null || action.kind == FreeActionKind.PASS_PHASE) {
            System.out.println("[AI] " + (action != null ? action.label : "PASS"));
            pc.onManualPhaseNext();
            return true;
        }

        if (state != null) {
            AiTurnLookahead.recordActionTaken(state.turnCount, state.ownTurn, action.label);
        }
        System.out.println("[AI] Executing " + action);
        switch (action.kind) {
            case PLAY_SIGNI:
                mainPhaseActionsThisTurn++;
                overlayResolver.setPreferredLane(action.targetLane);
                if (state != null && action.targetLane != null) {
                    String sName = (action.cardIndex != null && action.cardIndex.getCardReference() != null)
                            ? action.cardIndex.getCardReference().getName() : action.label;
                    AiStateSerializer.recordLastEnteredOwnSigni(state.turnCount, action.targetLane, sName);
                }
                pc.onCardClicked(action.card3D);
                return true;

            case CAST_SPELL:
                mainPhaseActionsThisTurn++;
                pc.onCardClicked(action.card3D);
                return true;

            case ATTACK_SIGNI:
            case ATTACK_LRIG:
                pc.onCardClicked(action.card3D);
                return true;

            case ACTIVATE_FIELD_ABILITY:
                mainPhaseActionsThisTurn++;
                recordAbilityUse("ACT:" + action.ability.getSourceCardId() + ":" + action.ability.getAbilityId());
                overlayResolver.setPreferredAbility(action.ability, parseAbilityIndexFromLabel(action.label));
                return invokeShowFieldAbilities(pc, action.cardIndex, timing);

            case USE_LRIG_DECK_ABILITY:
                mainPhaseActionsThisTurn++;
                recordAbilityUse((timing == UseTiming.MAIN ? "LRIG:" : "LRIG_ATK:")
                        + action.ability.getSourceCardId() + ":" + action.ability.getAbilityId());
                recordAbilityUse("LRIG_DEF:" + action.ability.getSourceCardId() + ":" + action.ability.getAbilityId());
                overlayResolver.setPreferredAbility(action.ability, parseAbilityIndexFromLabel(action.label));
                return invokeShowLrigDeckAbilities(pc, timing);

            default:
                pc.onManualPhaseNext();
                return true;
        }
    }

    private static boolean isAbilityUseful(Ability ab, AiBoardSnapshot state, boolean isDefenseStep, boolean isAttackPreStep) {
        if (ab == null) return false;
        if (!isAbilityConditionOk(ab)) return false;
        try {
            boolean hasRec = ab.hasRecollect();
            boolean recOk = hasRec && ab.isRecollectFulfilled();
            String rawDesc = getAbilityRawDescription(ab);
            int ownTrash = getOwnMainTrashCount();
            if (!AiBoardEvaluator.isAbilityUsefulForBoard(
                    state, rawDesc, hasRec, recOk, isDefenseStep, isAttackPreStep, ownTrash)) {
                return false;
            }
            // Conditional under-card power-match Lancer (e.g. WX26-P1-105 Code Eat Sesame Oil @A [G][X]):
            // Only activate when a SIGNI under this card actually matches the facing opponent SIGNI's power!
            String descLow = rawDesc != null ? rawDesc.toLowerCase() : "";
            if (state != null && (descLow.contains("equal to the power of signi under")
                    || descLow.contains("このシグニの下にあるシグニと同じパワー")
                    || descLow.contains("相同力量的精灵"))) {
                CardIndex src = AiAbilityClassifier.resolveSourceCardIndex(ab);
                if (src != null) {
                    SIGNIZonePosition pos = SIGNIZonePosition.getSIGNIPositionByCardLocation(src.getLocation());
                    AiStateSerializer.LaneSnapshot opp = (pos != null) ? state.getOppLane(pos) : null;
                    if (opp == null || !opp.occupied) return false;
                    int underMatches = new open.batoru.core.gameplay.pickers.TargetFilter()
                            .own().SIGNI().under(src)
                            .except(open.batoru.data.CardConst.CardType.SPELL)
                            .withPower(opp.power).getValidTargetsCount(true);
                    if (underMatches <= 0) return false;
                }
            }
            return true;
        } catch (Exception e) {
            return true;
        }
    }

    private static String getAbilityRawDescription(Ability ab) {
        try {
            String cached = ab.getCachedAbilityDescription();
            if (cached != null && !cached.trim().isEmpty()) return cached;
        } catch (Exception ignored) {}
        try {
            String parsed = DescriptionParser.getAbilityDescription(ab);
            if (parsed != null && !parsed.trim().isEmpty()) return parsed;
        } catch (Exception ignored) {}
        try {
            Game g = Game.getCurrentGame();
            CardIndex src = ab.getSourceCardIndex();
            if (src == null && g != null && g.getIndexRegistry() != null) {
                src = g.getIndexRegistry().getIndex(ab.getSourceCardId());
            }
            if (src != null && src.getCardReference() != null && src.getCardReference().getDescription() != null) {
                return src.getCardReference().getDescription();
            }
        } catch (Exception ignored) {}
        return "";
    }

    private static int getOwnMainTrashCount() {
        try {
            PlayerField own = UI.getTabGame().getFieldScene().getGameField().getBottomPlayerField();
            if (own != null && own.getTrashZone(DeckType.MAIN) != null) {
                return own.getTrashZone(DeckType.MAIN).getTotalCards();
            }
        } catch (Exception ignored) {}
        return 0;
    }

    private static boolean isAbilityConditionOk(Ability ab) {
        try {
            Game g = Game.getCurrentGame();
            CardIndex src = (g != null && g.getIndexRegistry() != null)
                    ? g.getIndexRegistry().getIndex(ab.getSourceCardId()) : null;
            ConditionState st = ab.getConditionState(src);
            return st == null || st == ConditionState.OK;
        } catch (Exception e) {
            return true;
        }
    }

    private static int parseAbilityIndexFromLabel(String label) {
        if (label == null) return -1;
        int at = label.lastIndexOf('@');
        if (at < 0 || at + 1 >= label.length()) return -1;
        try {
            return Integer.parseInt(label.substring(at + 1));
        } catch (Exception e) {
            return -1;
        }
    }

    private void recordAbilityUse(String key) {
        abilityUsesThisTurn.merge(key, 1, Integer::sum);
    }

    private static boolean invokeShowFieldAbilities(PlayerControl pc, CardIndex ci, int timing) {
        try {
            Method m = PlayerControl.class.getDeclaredMethod("showAvailableActionAbilities", CardIndex.class, int.class);
            m.setAccessible(true);
            m.invoke(pc, ci, timing);
            return true;
        } catch (Exception e) {
            System.err.println("[AI] showAvailableActionAbilities failed: " + e);
            return false;
        }
    }

    private static boolean invokeShowLrigDeckAbilities(PlayerControl pc, int timing) {
        try {
            Method m = PlayerControl.class.getDeclaredMethod("showAvailableLRIGDeckAbilities", int.class);
            m.setAccessible(true);
            m.invoke(pc, timing);
            return true;
        } catch (Exception e) {
            System.err.println("[AI] showAvailableLRIGDeckAbilities failed: " + e);
            return false;
        }
    }
}
