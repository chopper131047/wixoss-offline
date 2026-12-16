package offline.ai;

import offline.ai.AiDecisionProvider.AiCardOption;
import offline.ai.AiDecisionProvider.AiCatalogOption;
import offline.ai.AiDecisionProvider.AiFreeAction;
import offline.ai.AiDecisionProvider.AiPromptContext;
import offline.ai.AiDecisionProvider.PromptKind;
import offline.ai.AiStateSerializer.AiBoardSnapshot;
import offline.ai.LlmDecisionProvider.LlmChoiceResult;
import offline.common.JsonUtil;
import offline.common.OfflineConfig;
import open.batoru.data.CardConst.CardColor;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Stateless prompt builders, OpenAI/Ollama JSON request builders, and strict JSON response parsers
 * used by {@link LlmDecisionProvider}.
 */
public final class LlmPromptAndProtocol {

    private static final Pattern CHOICE_INT_PATTERN = Pattern.compile("\"choice\"\\s*:\\s*\"?(-?\\d+)\"?");
    private static final Pattern STANCE_STR_PATTERN = Pattern.compile("\"stance\"\\s*:\\s*\"([^\"]+)\"");
    private static final Pattern PLAN_STR_PATTERN = Pattern.compile("\"plan\"\\s*:\\s*\"([^\"]+)\"");
    private static final Pattern REASON_STR_PATTERN = Pattern.compile("\"reason\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"");
    private static final Pattern CHOICES_ARR_PATTERN = Pattern.compile("\"choices\"\\s*:\\s*\\[([^\\]]*)\\]");
    private static final Pattern YES_BOOL_PATTERN = Pattern.compile("\"yes\"\\s*:\\s*(true|false)", Pattern.CASE_INSENSITIVE);
    private static final Pattern ANY_INT_PATTERN = Pattern.compile("-?\\d+");
    private static final Pattern THINK_BLOCK_PATTERN = Pattern.compile("<think>[\\s\\S]*?</think>", Pattern.CASE_INSENSITIVE);
    private static final Pattern OLLAMA_TAG_NAME_PATTERN = Pattern.compile("\"name\"\\s*:\\s*\"([^\"]+)\"");
    private static final Pattern OPENAI_MODEL_ID_PATTERN = Pattern.compile("\"id\"\\s*:\\s*\"([^\"]+)\"");
    private static final Pattern PROMPT_TOKENS_PATTERN = Pattern.compile("\"prompt_tokens\"\\s*:\\s*(\\d+)");
    private static final Pattern COMPLETION_TOKENS_PATTERN = Pattern.compile("\"completion_tokens\"\\s*:\\s*(\\d+)");

    private LlmPromptAndProtocol() {}

    // ==================== Prompt Builders ====================

    public static String buildFreeActionPrompt(AiBoardSnapshot state, List<AiFreeAction> legal, AiDifficulty diff, boolean isLocal) {
        StringBuilder sb = new StringBuilder(1280);
        if (state != null) {
            appendPlaybookHeader(sb, state);
            appendSummaryLine(sb, state);

            // 2-Turn Strategic Lookahead + Cross-Click Turn Memory
            AiTurnLookahead.TurnPlan activePlan = AiTurnLookahead.getActivePlan(state);
            List<AiTurnLookahead.StanceRollout> rollouts = (activePlan != null && !activePlan.candidates.isEmpty())
                    ? activePlan.candidates
                    : AiTurnLookahead.evaluateStances(state, diff != null ? diff : AiDifficulty.HARD);
            if (!rollouts.isEmpty()) {
                sb.append("2-TURN LOOKAHEAD:\n").append(AiTurnLookahead.formatCandidatesForPrompt(rollouts));
            }
            if (activePlan != null) {
                sb.append("ACTIVE_PLAN: [").append(activePlan.stance.name())
                  .append(", reserve=").append(activePlan.targetEnerReserve).append("E] ")
                  .append(activePlan.rationale).append("\n");
                if (!activePlan.actionsTaken.isEmpty()) {
                    sb.append("DONE_SO_FAR: ").append(String.join(" -> ", activePlan.actionsTaken)).append("\n");
                }
            }
            appendCompactBoardLines(sb, state);
        }
        int snippetCap = isLocal ? 90 : 140;
        sb.append("OPTIONS:\n");
        for (int i = 0; i < legal.size(); i++) {
            AiFreeAction a = legal.get(i);
            sb.append(i).append(": ").append(a.kind.name()).append(" - ").append(a.label)
              .append(" (heuristic=").append(String.format("%.1f", a.heuristicScore)).append(")");
            if (a.effectSnippet != null && !a.effectSnippet.isEmpty()) {
                sb.append(" :: ").append(truncate(a.effectSnippet, snippetCap));
            }
            sb.append("\n");
        }
        sb.append("Reply ONLY JSON: {\"choice\": <index>, \"stance\": \"ALL_IN_LETHAL|TEMPO_PRESSURE|GROW_RAMP|CONSERVE_DEFENSE\", \"plan\": \"<max 8 words>\", \"reason\": \"<short tactical reason>\"}");
        return sb.toString();
    }

    public static String buildCardChoicePrompt(AiBoardSnapshot state, AiPromptContext ctx,
                                               List<AiCardOption> candidates, int minPicks, int maxPicks, boolean isLocal) {
        StringBuilder sb = new StringBuilder(1024);
        if (state != null) {
            appendPlaybookHeader(sb, state);
            appendSummaryLine(sb, state);
            if (ctx == null || ctx.kind != PromptKind.MULLIGAN) {
                appendCompactBoardLines(sb, state);
            }
        }
        String kindName = ctx != null ? ctx.kind.name() : "CARD";
        sb.append("PROMPT: ").append(kindName)
          .append(" | Pick ").append(minPicks).append("..").append(maxPicks).append(" card(s)");
        if (ctx != null && ctx.targetHint != null) sb.append(" [Hint=").append(ctx.targetHint.name()).append("]");
        if (ctx != null && !ctx.title.isEmpty()) sb.append(" | Title: ").append(truncate(ctx.title, 60));
        if (ctx != null && !ctx.description.isEmpty()) {
            sb.append("\nEFFECT: ").append(AiAbilityClassifier.cleanCardTextForPrompt(ctx.description, 150));
        }
        if (ctx != null && ctx.kind == PromptKind.MULLIGAN) {
            sb.append("\nNOTE: MULLIGAN - put ONLY BAD/UNPLAYABLE cards to RETURN/REDRAW in choices (e.g. Lv3 SIGNI or dead Spells). "
                    + "DO NOT include Lv1 SIGNI, GUARD/Servants, or mulliganKeep cards in choices - leave them OUT to KEEP them! "
                    + "Return {\"choices\": []} if your hand is already playable.");
        } else if (ctx != null && ctx.kind == PromptKind.ENER_CHARGE) {
            sb.append("\nNOTE: Select 0 or 1 card to move from HAND to Ener Zone (removes it from hand; keep your GUARD/Servant). Prefer higher (heuristic=...) options.");
        } else if (ctx != null && ctx.kind == PromptKind.DISCARD) {
            sb.append("\nNOTE: Keep your last GUARD/Servant in HAND to block LRIG attacks (do not discard it unless forced). Prefer higher (heuristic=...) options.");
        }
        sb.append("\nOPTIONS:\n");
        int textCap = isLocal ? 75 : 120;
        int limit = Math.min(candidates.size(), isLocal ? 12 : 18);
        for (int i = 0; i < limit; i++) {
            AiCardOption c = candidates.get(i);
            sb.append(i).append(": ").append(c.name)
              .append(" [").append(c.isOwnCard ? "OWN" : "OPP").append(" ").append(c.cardType);
            if (c.level > 0) sb.append(" Lv").append(c.level);
            if (c.power > 0) sb.append(" ").append((int) c.power);
            if (c.primaryColor != null && !"COLORLESS".equals(c.primaryColor)) sb.append(" ").append(c.primaryColor);
            if (c.isServant) sb.append(" GUARD");
            if (c.location != null) sb.append(" @").append(c.location.name());
            sb.append("]");
            if (ctx != null) {
                double hScore = HeuristicDecisionProvider.scoreCardOption(state, ctx, c);
                sb.append(" (heuristic=").append(String.format("%.1f", hScore)).append(")");
            }
            String cleanText = AiAbilityClassifier.cleanCardTextForPrompt(c.abilitySummary, textCap);
            if (!cleanText.isEmpty()) sb.append(" :: ").append(cleanText);
            sb.append("\n");
        }
        sb.append("Reply ONLY JSON: {\"choices\": [<").append(minPicks).append("..").append(maxPicks).append(" indices>], \"reason\": \"<short reason>\"}");
        return sb.toString();
    }

    public static String buildModeChoicePrompt(AiBoardSnapshot state, AiPromptContext ctx,
                                               List<String> enabledModes, int minPicks, int maxPicks) {
        StringBuilder sb = new StringBuilder(768);
        if (state != null) {
            appendPlaybookHeader(sb, state);
            appendSummaryLine(sb, state);
            appendCompactBoardLines(sb, state);
        }
        sb.append("PROMPT: MODE_CHOICE | Pick ").append(minPicks).append("..").append(maxPicks).append(" mode(s)");
        if (ctx != null && !ctx.title.isEmpty()) sb.append(" | ").append(truncate(ctx.title, 60));
        sb.append("\nMODES:\n");
        for (int i = 0; i < enabledModes.size(); i++) {
            sb.append(i).append(": ").append(AiAbilityClassifier.cleanCardTextForPrompt(enabledModes.get(i), 150)).append("\n");
        }
        sb.append("Reply ONLY JSON: {\"choices\": [<").append(minPicks).append("..").append(maxPicks).append(" indices>], \"reason\": \"<short reason>\"}");
        return sb.toString();
    }

    public static String buildCatalogChoicePrompt(AiBoardSnapshot state, AiPromptContext ctx,
                                                  List<AiCatalogOption> options, int minPicks) {
        StringBuilder sb = new StringBuilder(768);
        if (state != null) {
            appendPlaybookHeader(sb, state);
            appendSummaryLine(sb, state);
            appendCompactBoardLines(sb, state);
        }
        sb.append("PROMPT: CATALOG_CRAFT | Pick ").append(minPicks).append(" card(s)");
        if (ctx != null && !ctx.description.isEmpty()) {
            sb.append(" | ").append(AiAbilityClassifier.cleanCardTextForPrompt(ctx.description, 120));
        }
        sb.append("\nOPTIONS:\n");
        int limit = Math.min(options.size(), 12);
        for (int i = 0; i < limit; i++) {
            AiCatalogOption o = options.get(i);
            sb.append(i).append(": ").append(o.name);
            if (o.level > 0) sb.append(" (Lv").append(o.level).append(",").append((int) o.power).append(")");
            String cleanText = AiAbilityClassifier.cleanCardTextForPrompt(o.description, 110);
            if (!cleanText.isEmpty()) sb.append(" :: ").append(cleanText);
            sb.append("\n");
        }
        sb.append("Reply ONLY JSON: {\"choices\": [<").append(minPicks).append(" index(es)>], \"reason\": \"<short reason>\"}");
        return sb.toString();
    }

    public static String buildYesNoPrompt(AiBoardSnapshot state, AiPromptContext ctx) {
        StringBuilder sb = new StringBuilder(640);
        if (state != null) {
            appendPlaybookHeader(sb, state);
            appendSummaryLine(sb, state);
            appendCompactBoardLines(sb, state);
        }
        sb.append("PROMPT: OPTIONAL_ABILITY_YES_NO");
        if (ctx != null && !ctx.title.isEmpty()) sb.append(" | ").append(truncate(ctx.title, 60));
        if (ctx != null && !ctx.description.isEmpty()) {
            sb.append("\nEFFECT: ").append(AiAbilityClassifier.cleanCardTextForPrompt(ctx.description, 200));
        }
        sb.append("\nReply ONLY JSON: {\"yes\": true|false, \"reason\": \"<short reason>\"}");
        return sb.toString();
    }

    private static void appendPlaybookHeader(StringBuilder sb, AiBoardSnapshot state) {
        if (state.deckPlaybook != null) {
            String block = state.deckPlaybook.toCompactPromptBlock();
            if (!block.isEmpty()) {
                sb.append(block).append("\n");
                return;
            }
        }
        if (state.deckBlueprintSummary != null && !state.deckBlueprintSummary.isEmpty()) {
            sb.append("DECK_BLUEPRINT: ").append(state.deckBlueprintSummary).append("\n");
        }
    }

    private static void appendSummaryLine(StringBuilder sb, AiBoardSnapshot state) {
        sb.append("SUMMARY: T").append(state.turnCount)
          .append(" ").append(state.phase != null ? state.phase.name() : "?")
          .append(" | Life ").append(state.ownLifeCloth).append(" vs ").append(state.oppLifeCloth)
          .append(" | Ener ").append(state.ownEnerTotal)
          .append(" (nextGrow=").append(state.nextGrowEnerCost)
          .append(", defArts=").append(state.ownDefenseArtsRemaining)
          .append(", minDefE=").append(state.cheapestDefenseArtsCost).append(")")
          .append(" | LRIG Lv").append(state.ownLrigLevel).append(" vs Lv").append(state.oppLrigLevel)
          .append(" | SIGNI ").append(state.countOwnSigni()).append("/3 vs ").append(state.countOppSigni()).append("/3")
          .append(" | Hand ").append(state.ownHandCount).append(" (Guards=").append(state.ownServantsInHand).append(")")
          .append(" | Trash ").append(state.ownTrashCount).append("/").append(state.oppTrashCount);
        if (state.ownEnerByColor != null && !state.ownEnerByColor.isEmpty()) {
            sb.append(" | EnerColors=");
            int cIdx = 0;
            for (Map.Entry<CardColor, Integer> e : state.ownEnerByColor.entrySet()) {
                if (e.getValue() == null || e.getValue() <= 0) continue;
                if (cIdx > 0) sb.append(",");
                sb.append(shortColor(e.getKey())).append(e.getValue());
                cIdx++;
            }
        }
        sb.append("\n");
    }

    private static String shortColor(CardColor c) {
        if (c == null) return "X";
        switch (c) {
            case WHITE: return "W";
            case RED: return "R";
            case BLUE: return "B";
            case GREEN: return "G";
            case BLACK: return "K";
            default: return "X";
        }
    }

    private static void appendCompactBoardLines(StringBuilder sb, AiBoardSnapshot s) {
        sb.append("OWN_BOARD: ");
        appendLanesCompact(sb, s.ownLanes);
        sb.append("\nOPP_BOARD: ");
        appendLanesCompact(sb, s.oppLanes);
        if (s.ownHandCards != null && !s.ownHandCards.isEmpty()) {
            sb.append("\nHAND: ");
            int limit = Math.min(8, s.ownHandCards.size());
            for (int i = 0; i < limit; i++) {
                AiCardOption hc = s.ownHandCards.get(i);
                if (i > 0) sb.append(", ");
                sb.append(hc.name);
                if (hc.level > 0) sb.append("(Lv").append(hc.level).append(",").append((int) hc.power).append(hc.isServant ? ",GUARD" : "").append(")");
                else if (hc.isServant) sb.append("(GUARD)");
            }
        }
        if (s.ownLrigDeckArts != null && !s.ownLrigDeckArts.isEmpty()) {
            sb.append("\nLRIG_ARTS: ");
            int limit = Math.min(6, s.ownLrigDeckArts.size());
            for (int i = 0; i < limit; i++) {
                AiStateSerializer.LrigDeckArtsInfo art = s.ownLrigDeckArts.get(i);
                if (i > 0) sb.append(", ");
                sb.append(art.compactLabel);
            }
        }
        sb.append("\n");
    }

    private static void appendLanesCompact(StringBuilder sb, List<AiStateSerializer.LaneSnapshot> lanes) {
        if (lanes == null || lanes.isEmpty()) {
            sb.append("empty");
            return;
        }
        int shown = 0;
        for (AiStateSerializer.LaneSnapshot ls : lanes) {
            if (ls == null || !ls.occupied) continue;
            if (shown > 0) sb.append("; ");
            sb.append(ls.pos != null ? ls.pos.name() : "?").append("=").append(ls.name)
              .append("(Lv").append(ls.level).append(",").append((int) ls.power)
              .append(ls.downed ? ",DOWN" : ",UP");
            if (ls.hasAssassin) sb.append(",ASSASSIN");
            if (ls.hasLancer || ls.hasSLancer) sb.append(",LANCER");
            if (ls.crushDamage >= 2) sb.append(",DC");
            sb.append(")");
            shown++;
        }
        if (shown == 0) sb.append("empty");
    }

    // ==================== Endpoint & Request JSON Builders ====================

    public static boolean isOllamaEndpoint(String endpointUrl) {
        if (endpointUrl == null) return false;
        String low = endpointUrl.trim().toLowerCase();
        return low.contains(":11434") || low.contains(":11435") || low.contains("ollama");
    }

    public static boolean isNvidiaEndpoint(String endpointUrl) {
        if (endpointUrl == null) return false;
        return endpointUrl.trim().toLowerCase(Locale.ROOT).contains("nvidia.com");
    }

    public static String deriveOllamaTagsUrl(String endpointUrl) {
        if (endpointUrl == null || endpointUrl.trim().isEmpty()) {
            return "http://localhost:11434/api/tags";
        }
        try {
            URI u = URI.create(endpointUrl.trim());
            String scheme = u.getScheme() != null ? u.getScheme() : "http";
            String host = u.getHost() != null ? u.getHost() : "localhost";
            int port = u.getPort();
            return scheme + "://" + host + (port > 0 ? ":" + port : "") + "/api/tags";
        } catch (Exception e) {
            return "http://localhost:11434/api/tags";
        }
    }

    public static List<String> parseOllamaTagsModels(String jsonBody) {
        List<String> models = new ArrayList<>();
        if (jsonBody == null || jsonBody.isEmpty()) return models;
        Matcher m = OLLAMA_TAG_NAME_PATTERN.matcher(jsonBody);
        while (m.find()) {
            String name = m.group(1);
            if (name != null && !name.trim().isEmpty() && !models.contains(name)) {
                models.add(name);
            }
        }
        return models;
    }

    /** Derives the OpenAI-compatible {@code /models} URL from a {@code /chat/completions} endpoint. */
    public static String deriveModelsUrl(String endpointUrl) {
        if (endpointUrl == null || endpointUrl.trim().isEmpty()) return "";
        String trimmed = endpointUrl.trim();
        int idx = trimmed.indexOf("/chat/completions");
        if (idx >= 0) {
            return trimmed.substring(0, idx) + "/models";
        }
        return trimmed.endsWith("/") ? (trimmed + "models") : (trimmed + "/models");
    }

    /** Parses model IDs from an OpenAI-compatible {@code GET /v1/models} JSON response. */
    public static List<String> parseOpenAiModelsList(String jsonBody) {
        List<String> models = new ArrayList<>();
        if (jsonBody == null || jsonBody.isEmpty()) return models;
        Matcher m = OPENAI_MODEL_ID_PATTERN.matcher(jsonBody);
        while (m.find()) {
            String id = m.group(1).trim();
            if (!id.isEmpty() && !models.contains(id)) {
                models.add(id);
            }
        }
        java.util.Collections.sort(models);
        return models;
    }

    public static String buildChatCompletionRequestJson(String model, String systemPrompt, String userPrompt) {
        return buildChatCompletionRequestJson(OfflineConfig.DEFAULT_LLM_ENDPOINT, model, systemPrompt, userPrompt);
    }

    public static String buildChatCompletionRequestJson(String endpointUrl, String model, String systemPrompt, String userPrompt) {
        return buildChatCompletionRequestJson(endpointUrl, model, systemPrompt, userPrompt, OfflineConfig.shouldThinkInGame());
    }

    public static String buildChatCompletionRequestJson(String endpointUrl, String model, String systemPrompt, String userPrompt, boolean enableThink) {
        String schema = "{\"type\":\"json_schema\",\"json_schema\":{\"name\":\"wixoss_move\",\"strict\":true,"
                + "\"schema\":{\"type\":\"object\",\"properties\":{\"choice\":{\"type\":\"integer\"},"
                + "\"stance\":{\"type\":\"string\",\"enum\":[\"ALL_IN_LETHAL\",\"TEMPO_PRESSURE\",\"GROW_RAMP\",\"CONSERVE_DEFENSE\"]},"
                + "\"plan\":{\"type\":\"string\"},"
                + "\"reason\":{\"type\":\"string\"}},\"required\":[\"choice\",\"stance\",\"plan\",\"reason\"],\"additionalProperties\":false}}}";
        return buildCompletionEnvelope(endpointUrl, model, systemPrompt, userPrompt, 256, schema, enableThink);
    }

    public static String buildMultiChoiceRequestJson(String endpointUrl, String model, String systemPrompt, String userPrompt) {
        return buildMultiChoiceRequestJson(endpointUrl, model, systemPrompt, userPrompt, OfflineConfig.shouldThinkInGame());
    }

    public static String buildMultiChoiceRequestJson(String endpointUrl, String model, String systemPrompt, String userPrompt, boolean enableThink) {
        String schema = "{\"type\":\"json_schema\",\"json_schema\":{\"name\":\"wixoss_choices\",\"strict\":true,"
                + "\"schema\":{\"type\":\"object\",\"properties\":{\"choices\":{\"type\":\"array\",\"items\":{\"type\":\"integer\"}},"
                + "\"reason\":{\"type\":\"string\"}},"
                + "\"required\":[\"choices\",\"reason\"],\"additionalProperties\":false}}}";
        return buildCompletionEnvelope(endpointUrl, model, systemPrompt, userPrompt, 320, schema, enableThink);
    }

    public static String buildYesNoRequestJson(String endpointUrl, String model, String systemPrompt, String userPrompt) {
        return buildYesNoRequestJson(endpointUrl, model, systemPrompt, userPrompt, OfflineConfig.shouldThinkInGame());
    }

    public static String buildYesNoRequestJson(String endpointUrl, String model, String systemPrompt, String userPrompt, boolean enableThink) {
        String schema = "{\"type\":\"json_schema\",\"json_schema\":{\"name\":\"wixoss_yesno\",\"strict\":true,"
                + "\"schema\":{\"type\":\"object\",\"properties\":{\"yes\":{\"type\":\"boolean\"},"
                + "\"reason\":{\"type\":\"string\"}},"
                + "\"required\":[\"yes\",\"reason\"],\"additionalProperties\":false}}}";
        return buildCompletionEnvelope(endpointUrl, model, systemPrompt, userPrompt, 192, schema, enableThink);
    }

    private static String buildCompletionEnvelope(String endpointUrl, String model, String systemPrompt,
                                                  String userPrompt, int maxTokens, String ollamaJsonSchema, boolean enableThink) {
        int effectiveMaxTokens = enableThink ? Math.max(maxTokens, 512) : maxTokens;
        StringBuilder sb = new StringBuilder(512);
        sb.append("{\"model\":\"").append(JsonUtil.escape(model)).append("\",")
          .append("\"temperature\":0.1,")
          .append("\"max_tokens\":").append(effectiveMaxTokens).append(",");
        if (isOllamaEndpoint(endpointUrl)) {
            sb.append("\"response_format\":").append(ollamaJsonSchema).append(",");
            if (enableThink) {
                sb.append("\"think\":true,\"reasoning_effort\":\"low\",\"keep_alive\":\"15m\",");
            } else {
                sb.append("\"think\":false,\"reasoning_effort\":\"none\",\"keep_alive\":\"15m\",");
            }
        } else {
            sb.append("\"response_format\":{\"type\":\"json_object\"},");
            if (isNvidiaEndpoint(endpointUrl)) {
                sb.append("\"chat_template_kwargs\":{\"enable_thinking\":").append(enableThink).append("},");
            }
        }
        sb.append("\"messages\":[")
          .append("{\"role\":\"system\",\"content\":\"").append(JsonUtil.escape(systemPrompt)).append("\"},")
          .append("{\"role\":\"user\",\"content\":\"").append(JsonUtil.escape(userPrompt)).append("\"}")
          .append("]}");
        return sb.toString();
    }

    // ==================== Response Parsers ====================

    public static String extractAssistantContent(String jsonBody) {
        if (jsonBody == null || jsonBody.isEmpty()) return "";
        String content = extractJsonStringField(jsonBody, "\"content\"");
        if (content != null && !content.isEmpty()) {
            return content;
        }
        String reasoning = extractJsonStringField(jsonBody, "\"reasoning_content\"");
        if (reasoning != null && !reasoning.isEmpty()) {
            return reasoning;
        }
        return jsonBody.contains("\"content\"") ? "" : jsonBody;
    }

    private static String extractJsonStringField(String jsonBody, String quotedKey) {
        int keyIdx = jsonBody.indexOf(quotedKey);
        if (keyIdx < 0) return null;
        int colon = jsonBody.indexOf(':', keyIdx + quotedKey.length());
        if (colon < 0) return null;
        int pos = colon + 1;
        while (pos < jsonBody.length() && Character.isWhitespace(jsonBody.charAt(pos))) {
            pos++;
        }
        // Only parse if the JSON value is actually a string (never skip past null to grab another key like "refusal")
        if (pos >= jsonBody.length() || jsonBody.charAt(pos) != '"') {
            return null;
        }

        StringBuilder out = new StringBuilder();
        boolean escaped = false;
        for (int i = pos + 1; i < jsonBody.length(); i++) {
            char ch = jsonBody.charAt(i);
            if (escaped) {
                switch (ch) {
                    case 'n': out.append('\n'); break;
                    case 'r': out.append('\r'); break;
                    case 't': out.append('\t'); break;
                    case '"': out.append('"'); break;
                    case '\\': out.append('\\'); break;
                    default: out.append(ch); break;
                }
                escaped = false;
            } else if (ch == '\\') {
                escaped = true;
            } else if (ch == '"') {
                break;
            } else {
                out.append(ch);
            }
        }
        return out.toString();
    }

    public static LlmChoiceResult parseChoiceWithPlan(String content, int maxExclusive) {
        int idx = parseSingleChoiceIndex(content, maxExclusive);
        if (idx < 0) return null;
        String cleaned = THINK_BLOCK_PATTERN.matcher(content).replaceAll("").trim();
        AiTurnLookahead.StrategicStance stance = null;
        Matcher sm = STANCE_STR_PATTERN.matcher(cleaned);
        if (sm.find()) {
            stance = AiTurnLookahead.parseStance(sm.group(1));
        }
        String plan = "";
        Matcher pm = PLAN_STR_PATTERN.matcher(cleaned);
        if (pm.find()) {
            plan = truncate(pm.group(1).trim(), 90);
        }
        String reason = parseReason(cleaned);
        return new LlmChoiceResult(idx, stance, plan, reason);
    }

    /** Extracts optional {@code "reason"} string from an LLM JSON reply, stripping any {@code <think>} block. */
    public static String parseReason(String content) {
        if (content == null || content.isEmpty()) return "";
        String cleaned = THINK_BLOCK_PATTERN.matcher(content).replaceAll("").trim();
        Matcher rm = REASON_STR_PATTERN.matcher(cleaned);
        if (!rm.find()) return "";
        String raw = rm.group(1)
                .replace("\\\"", "\"")
                .replace("\\\\", "\\")
                .replace("\\n", " ")
                .trim();
        return truncate(raw, 140);
    }

    public static int parseSingleChoiceIndex(String content, int maxExclusive) {
        if (content == null || content.isEmpty() || maxExclusive <= 0) return -1;
        String cleaned = THINK_BLOCK_PATTERN.matcher(content).replaceAll("").trim();
        Matcher m = CHOICE_INT_PATTERN.matcher(cleaned);
        if (m.find()) {
            try {
                int v = Integer.parseInt(m.group(1));
                return (v >= 0 && v < maxExclusive) ? v : -1;
            } catch (NumberFormatException ignored) {}
        }
        if (cleaned.matches("^-?\\d+$")) {
            try {
                int v = Integer.parseInt(cleaned);
                return (v >= 0 && v < maxExclusive) ? v : -1;
            } catch (NumberFormatException ignored) {}
        }
        return -1;
    }

    public static List<Integer> parseMultiChoiceIndices(String content, int maxExclusive, int minPicks, int maxPicks) {
        List<Integer> parsed = parseMultiChoiceIndicesAllowEmpty(content, maxExclusive, minPicks, maxPicks);
        return parsed != null ? parsed : new ArrayList<>();
    }

    /**
     * Parses {"choices": [...]} distinguishing a valid empty selection [] (when minPicks==0,
     * e.g. keep entire opening hand on Mulligan) from a parse failure (returns null).
     */
    public static List<Integer> parseMultiChoiceIndicesAllowEmpty(String content, int maxExclusive, int minPicks, int maxPicks) {
        if (content == null || content.isEmpty() || maxExclusive <= 0 || maxPicks < 0) return null;
        String cleaned = THINK_BLOCK_PATTERN.matcher(content).replaceAll("").trim();
        Matcher m = CHOICES_ARR_PATTERN.matcher(cleaned);
        if (!m.find()) return null;
        List<Integer> out = new ArrayList<>();
        Matcher nums = ANY_INT_PATTERN.matcher(m.group(1));
        while (nums.find() && out.size() < maxPicks) {
            try {
                int v = Integer.parseInt(nums.group());
                if (v >= 0 && v < maxExclusive && !out.contains(v)) {
                    out.add(v);
                }
            } catch (NumberFormatException ignored) {}
        }
        if (out.size() < minPicks) {
            return null;
        }
        return out;
    }

    public static Boolean parseYesNoChoice(String content) {
        if (content == null || content.trim().isEmpty()) return null;
        String cleaned = THINK_BLOCK_PATTERN.matcher(content).replaceAll("").trim();
        Matcher m = YES_BOOL_PATTERN.matcher(cleaned);
        if (m.find()) {
            return Boolean.parseBoolean(m.group(1).toLowerCase(Locale.ROOT));
        }
        String low = cleaned.toLowerCase(Locale.ROOT);
        if ("true".equals(low) || "yes".equals(low)) return Boolean.TRUE;
        if ("false".equals(low) || "no".equals(low)) return Boolean.FALSE;
        return null;
    }

    /** Extracts compact token usage string (e.g. "470+45tok") from OpenAI/Ollama JSON response. */
    public static String parseTokenUsage(String jsonBody) {
        if (jsonBody == null || jsonBody.isEmpty()) return "";
        Matcher pm = PROMPT_TOKENS_PATTERN.matcher(jsonBody);
        Matcher cm = COMPLETION_TOKENS_PATTERN.matcher(jsonBody);
        if (pm.find() && cm.find()) {
            return pm.group(1) + "+" + cm.group(1) + "tok";
        }
        if (cm.find()) {
            return cm.group(1) + "tok";
        }
        return "";
    }

    public static String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max) + "...";
    }
}
