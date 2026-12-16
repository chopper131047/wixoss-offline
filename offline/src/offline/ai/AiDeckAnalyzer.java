package offline.ai;

import offline.ai.AiDeckPlaybook.ArtsTimingRole;
import offline.ai.AiDeckPlaybook.DeckMechanic;
import offline.ai.AiDeckPlaybook.PlaybookSource;
import offline.common.JsonUtil;
import offline.common.OfflineConfig;
import offline.server.DeckFileLoader;
import open.batoru.data.Card;
import open.batoru.data.CardConst.CardColor;
import open.batoru.data.CardConst.CardType;
import open.batoru.data.CardConst.UseTiming;
import open.batoru.data.CardLoader;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Automatic 2-Stage Deck Analyzer & Disk Cache (offline/cache/playbooks/<sha256>.json).
 *
 * Stage 1 (Static, <5ms, 100% offline):
 *   Reads all unique cards in the .deck via CardLoader, detects mechanics (#F Song Fragment,
 *   Trash Synergy, Freeze, Hand Disruption, Acce, Rise, Recollect, Coin, Power Minus, Bounce,
 *   Ener Ramp, Under-Stack, Exceed, Life Crush), dominant classes, ARTS timings, and Ener targets.
 *
 * Stage 2 (1-Shot LLM Synthesis, cached permanently per deck SHA-256):
 *   Sends the deduplicated cardlist (~16-22 unique cards) with clean English text to the configured
 *   LLM once, merges the resulting strategic playbook with Stage 1, and saves to disk cache so
 *   repeat matches load in 0ms.
 */
public final class AiDeckAnalyzer {

    public static final Path CACHE_DIR = Path.of("offline", "cache", "playbooks");

    private static final String ANALYSIS_SYSTEM_PROMPT =
            "You are a competitive WIXOSS TCG deck strategist. Analyze the provided decklist (LRIG, ARTS/Piece, and Main Deck) "
                    + "and output a compact JSON tactical playbook so an AI can play this deck immediately. "
                    + "Strict rules: mulliganKeep = 2-4 MAIN DECK Lv1-Lv2 card names ONLY (no LRIG, ARTS, or Lv3); "
                    + "enerPriority = 2-4 MAIN DECK card names ONLY (e.g. #F Song Fragment or Ener fodder; NEVER LRIG/ARTS/Servant); "
                    + "keyCards = 3-5 MAIN DECK boss/engine card names ONLY (no LRIG/ARTS); "
                    + "artsTiming = map ONLY LRIG DECK ARTS/Piece names to MAIN_EARLY|MAIN_MID|ATTACK_FINISHER|DEFENSE_SAVE. "
                    + "Reply ONLY with valid JSON matching the schema.";

    public static String computeDeckHash(List<String> mainSets, List<String> lrigSets) {
        List<String> m = new ArrayList<>(mainSets != null ? mainSets : Collections.emptyList());
        List<String> l = new ArrayList<>(lrigSets != null ? lrigSets : Collections.emptyList());
        Collections.sort(m);
        Collections.sort(l);
        String payload = String.join(",", m) + "|" + String.join(",", l);
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] dig = md.digest(payload.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(16);
            for (int i = 0; i < 8; i++) {
                hex.append(String.format("%02x", dig[i]));
            }
            return hex.toString();
        } catch (Exception e) {
            return Integer.toHexString(payload.hashCode());
        }
    }

    public static Path getCacheFile(String deckHash) {
        return CACHE_DIR.resolve((deckHash != null && !deckHash.isEmpty() ? deckHash : "unknown") + ".json");
    }

    public static AiDeckPlaybook loadCachedPlaybook(String deckHash) {
        if (deckHash == null || deckHash.isEmpty()) return null;
        try {
            Path p = getCacheFile(deckHash);
            if (!Files.exists(p)) return null;
            String content = Files.readString(p, StandardCharsets.UTF_8);
            return AiDeckPlaybook.fromJson(content);
        } catch (Exception e) {
            return null;
        }
    }

    public static void savePlaybookCache(AiDeckPlaybook playbook) {
        if (playbook == null || playbook.deckHash.isEmpty()) return;
        try {
            Files.createDirectories(CACHE_DIR);
            Files.writeString(getCacheFile(playbook.deckHash), playbook.toJson(), StandardCharsets.UTF_8);
        } catch (Exception e) {
            System.err.println("[AI-PLAYBOOK] Failed to save cache: " + e.getMessage());
        }
    }

    /**
     * Checks whether a deck already has an LLM-synthesized playbook cached on disk (0ms).
     */
    public static AiDeckPlaybook getCachedLlmPlaybookForDeckFile(Path deckPath) {
        try {
            if (deckPath == null || !Files.exists(deckPath)) return null;
            DeckFileLoader.ParsedDeck parsed = DeckFileLoader.loadDeck(deckPath);
            if (parsed == null) return null;
            String hash = computeDeckHash(parsed.mainDeck, parsed.lrigDeck);
            AiDeckPlaybook cached = loadCachedPlaybook(hash);
            if (cached != null && cached.source == PlaybookSource.LLM_SYNTHESIZED) {
                return cached;
            }
        } catch (Exception ignored) {}
        return null;
    }

    /**
     * Stage 1: Deterministic Static Deck Analyzer (<5ms, 100% offline).
     */
    public static AiDeckPlaybook analyzeStatic(List<String> mainSets, List<String> lrigSets) {
        String hash = computeDeckHash(mainSets, lrigSets);
        if ((mainSets == null || mainSets.isEmpty()) && (lrigSets == null || lrigSets.isEmpty())) {
            return new AiDeckPlaybook(hash, "", "Generic WIXOSS", "", Collections.emptyList(),
                    EnumSet.noneOf(DeckMechanic.class), Collections.emptySet(),
                    Collections.emptySet(), Collections.emptySet(), Collections.emptySet(),
                    Collections.emptyMap(), PlaybookSource.STATIC, "");
        }

        String bossLrigName = "";
        int bossLrigLevel = -1;
        String bossLrigText = "";
        EnumSet<DeckMechanic> mechs = EnumSet.noneOf(DeckMechanic.class);
        Map<String, Integer> classCounts = new HashMap<>();
        Map<CardColor, Integer> colorCounts = new HashMap<>();
        Set<String> mulliganKeep = new LinkedHashSet<>();
        Set<String> enerPriority = new LinkedHashSet<>();
        Set<String> keyCards = new LinkedHashSet<>();
        Map<String, ArtsTimingRole> artsTiming = new LinkedHashMap<>();

        List<Card> uniqueLrigCards = new ArrayList<>();
        Set<String> seenLrigNames = new LinkedHashSet<>();
        int recollectMentions = 0;

        if (lrigSets != null) {
            for (String img : lrigSets) {
                Card c = CardLoader.getCardByImageSet(img);
                if (c == null) continue;
                String name = safeName(c, img);
                String rawDesc = c.getDescription() != null ? c.getDescription() : "";
                String cleanDesc = cleanCardDescription(c);
                String combinedLow = (rawDesc + " " + cleanDesc).toLowerCase(Locale.ROOT);

                if (c.getType() == CardType.LRIG && c.getLevel() >= bossLrigLevel) {
                    bossLrigLevel = c.getLevel();
                    bossLrigName = name;
                    bossLrigText = cleanDesc;
                }
                if (seenLrigNames.add(name)) {
                    uniqueLrigCards.add(c);
                }
                detectMechanicsFromText(combinedLow, mechs, true);
                if (combinedLow.contains("recollect") || rawDesc.contains("&E")) {
                    recollectMentions++;
                }

                // Classify ARTS / Piece / Assist / Key timing
                CardType ct = c.getType();
                if (ct == CardType.ARTS || ct == CardType.PIECE || ct == CardType.LRIG_ASSIST || ct == CardType.KEY) {
                    ArtsTimingRole role = inferStaticArtsRole(c, combinedLow);
                    if (role != null) {
                        artsTiming.put(name, role);
                    }
                }

                // Also inspect Double-Faced pair or linked Craft cards (e.g. Mel Craft Acce)
                Card pair = c.getDoubleFacedCardPairObject();
                if (pair != null) {
                    String pairLow = ((pair.getDescription() != null ? pair.getDescription() : "")
                            + " " + cleanCardDescription(pair)).toLowerCase(Locale.ROOT);
                    detectMechanicsFromText(pairLow, mechs, true);
                }
            }
        }

        Map<String, Integer> mainCounts = new LinkedHashMap<>();
        Map<String, Card> mainRefs = new LinkedHashMap<>();
        int totalMainSigni = 0;
        int selfMillCount = 0;
        int freezeCount = 0;
        int oppDiscardCount = 0;
        int powerMinusCount = 0;
        int bounceCount = 0;
        int rampCount = 0;
        int underCount = 0;
        int songFragmentCards = 0;

        if (mainSets != null) {
            for (String img : mainSets) {
                Card c = CardLoader.getCardByImageSet(img);
                if (c == null) continue;
                String name = safeName(c, img);
                mainCounts.merge(name, 1, Integer::sum);
                mainRefs.putIfAbsent(name, c);

                if (c.getColor() != null && c.getColor().getPrimaryValue() != null) {
                    colorCounts.merge(c.getColor().getPrimaryValue(), 1, Integer::sum);
                }
                if (c.getType() == CardType.SIGNI && !isServantName(name, c)) {
                    totalMainSigni++;
                    if (c.getSIGNIClass() != null && c.getSIGNIClass().getPrimaryValue() != null
                            && c.getSIGNIClass().getPrimaryValue().cardSIGNIClass() != null) {
                        String cls = c.getSIGNIClass().getPrimaryValue().cardSIGNIClass().name();
                        classCounts.merge(cls, 1, Integer::sum);
                    }
                }
            }
        }

        for (Map.Entry<String, Card> entry : mainRefs.entrySet()) {
            String name = entry.getKey();
            Card c = entry.getValue();
            int qty = mainCounts.getOrDefault(name, 1);
            if (isServantName(name, c)) continue;

            String rawDesc = c.getDescription() != null ? c.getDescription() : "";
            String cleanDesc = cleanCardDescription(c);
            String combinedLow = (rawDesc + " " + cleanDesc).toLowerCase(Locale.ROOT);

            detectMechanicsFromText(combinedLow, mechs, false);

            if (rawDesc.contains("#F") || combinedLow.contains("song fragment")) {
                songFragmentCards += qty;
                mechs.add(DeckMechanic.SONG_FRAGMENT);
                enerPriority.add(name); // #F cards belong in Ener for Song Fragment LRIGs!
            }
            if (looksLikeSelfMillOrTrashPayoff(combinedLow)) selfMillCount += qty;
            if (combinedLow.contains("freeze") || combinedLow.contains("凍結")) freezeCount += qty;
            if (looksLikeOppDiscard(combinedLow)) oppDiscardCount += qty;
            if (combinedLow.contains("power -") || combinedLow.contains("gets -") || combinedLow.contains("power becomes 0")) powerMinusCount += qty;
            if (combinedLow.contains("return it to their hand") || combinedLow.contains("return it to the hand")
                    || combinedLow.contains("bottom of their deck")) bounceCount += qty;
            if (combinedLow.contains("ener charge") || combinedLow.contains("into your ener")) rampCount += qty;
            if (combinedLow.contains("under this signi") || combinedLow.contains("under it") || combinedLow.contains("from under")) underCount += qty;

            // Key main deck cards: Lv3 headline SIGNI (especially 3-4x) and utility Spells
            if ((c.getType() == CardType.SIGNI && c.getLevel() >= 3 && qty >= 2)
                    || (c.getType() == CardType.SPELL && qty >= 2)) {
                keyCards.add(name);
            }
            // Opening hand keeps: Lv1 engine SIGNI with Enter/Draw/Search/Mill/Ener
            if (c.getType() == CardType.SIGNI && c.getLevel() == 1
                    && (combinedLow.contains("draw") || combinedLow.contains("look at")
                    || combinedLow.contains("search") || combinedLow.contains("ener charge")
                    || looksLikeSelfMillOrTrashPayoff(combinedLow))) {
                mulliganKeep.add(name);
            }
        }

        if (recollectMentions >= 2) mechs.add(DeckMechanic.RECOLLECT_FOCUS);
        if (selfMillCount >= 6) mechs.add(DeckMechanic.TRASH_SYNERGY);
        if (freezeCount >= 6) mechs.add(DeckMechanic.FREEZE_CONTROL);
        if (oppDiscardCount >= 6) mechs.add(DeckMechanic.HAND_DISRUPTION);
        if (powerMinusCount >= 6) mechs.add(DeckMechanic.POWER_MINUS);
        if (bounceCount >= 6) mechs.add(DeckMechanic.BOUNCE_CONTROL);
        if (rampCount >= 8) mechs.add(DeckMechanic.ENER_RAMP);
        if (underCount >= 6) mechs.add(DeckMechanic.UNDER_STACK);
        if (songFragmentCards >= 4) mechs.add(DeckMechanic.SONG_FRAGMENT);

        // Dominant SIGNI classes (>= 35% of non-Servant SIGNI and at least 8 copies)
        Set<String> dominantClasses = new LinkedHashSet<>();
        int classThreshold = Math.max(8, (int) Math.ceil(totalMainSigni * 0.35));
        for (Map.Entry<String, Integer> ce : classCounts.entrySet()) {
            if (ce.getValue() >= classThreshold) {
                dominantClasses.add(ce.getKey());
            }
        }

        // Build clean static archetype & combo summary
        String archetype = buildStaticArchetypeLabel(bossLrigName, mechs, colorCounts);
        String gameplan = buildStaticGameplan(bossLrigName, bossLrigText, mechs, dominantClasses);
        List<String> combos = buildStaticCombos(bossLrigName, mechs, dominantClasses, enerPriority);

        return new AiDeckPlaybook(
                hash, bossLrigName, archetype, gameplan, combos,
                mechs, dominantClasses, mulliganKeep, enerPriority, keyCards,
                artsTiming, PlaybookSource.STATIC, ""
        );
    }

    /**
     * Loads cached LLM playbook (0ms), or synthesizes one via a single blocking LLM call
     * (meant to be invoked on a background thread before match launch) and caches to disk.
     * Falls back seamlessly to Stage 1 Static Playbook on any network/API error.
     */
    public static AiDeckPlaybook loadOrSynthesizeBlocking(
            Path deckPath, String endpoint, String model, String apiKey, int timeoutMs, boolean forceRefresh) {
        if (deckPath == null || !Files.exists(deckPath)) return null;
        try {
            DeckFileLoader.ParsedDeck parsed = DeckFileLoader.loadDeck(deckPath);
            if (parsed == null) return null;
            return loadOrSynthesizeFromSets(parsed.mainDeck, parsed.lrigDeck, endpoint, model, apiKey, timeoutMs, forceRefresh);
        } catch (Exception e) {
            System.err.println("[AI-PLAYBOOK] Deck load error: " + e.getMessage());
            return null;
        }
    }

    public static AiDeckPlaybook loadOrSynthesizeFromSets(
            List<String> mainSets, List<String> lrigSets,
            String endpoint, String model, String apiKey, int timeoutMs, boolean forceRefresh) {
        AiDeckPlaybook staticPb = analyzeStatic(mainSets, lrigSets);
        if (!forceRefresh) {
            AiDeckPlaybook cached = loadCachedPlaybook(staticPb.deckHash);
            if (cached != null && cached.source == PlaybookSource.LLM_SYNTHESIZED) {
                System.out.println("[AI-PLAYBOOK] Loaded cached LLM playbook (" + cached.deckHash + "): " + cached.toShortStatusSummary());
                return staticPb.mergeWithLlm(cached);
            }
        }

        String effEndpoint = (endpoint != null && !endpoint.trim().isEmpty()) ? endpoint.trim() : OfflineConfig.DEFAULT_LLM_ENDPOINT;
        String effModel = (model != null && !model.trim().isEmpty()) ? model.trim() : OfflineConfig.DEFAULT_LLM_MODEL;
        String effKey = apiKey != null ? apiKey.trim() : "";
        int effTimeout = Math.max(8000, Math.min(60000, timeoutMs > 0 ? timeoutMs : OfflineConfig.DEFAULT_LLM_ANALYSIS_TIMEOUT_MS));

        long startNs = System.nanoTime();
        try {
            String userPrompt = buildDeckAnalysisPrompt(mainSets, lrigSets, staticPb);
            String reqBody = buildAnalysisRequestJson(effEndpoint, effModel, ANALYSIS_SYSTEM_PROMPT, userPrompt);

            HttpClient client = HttpClient.newBuilder()
                    .connectTimeout(Duration.ofSeconds(4))
                    .build();
            HttpRequest.Builder rb = HttpRequest.newBuilder()
                    .uri(URI.create(effEndpoint))
                    .timeout(Duration.ofMillis(effTimeout))
                    .header("Content-Type", "application/json");
            if (!effKey.isEmpty()) {
                rb.header("Authorization", "Bearer " + effKey);
            }
            HttpResponse<String> resp = client.send(rb.POST(HttpRequest.BodyPublishers.ofString(reqBody)).build(),
                    HttpResponse.BodyHandlers.ofString());

            if (resp.statusCode() >= 200 && resp.statusCode() < 300) {
                String content = LlmDecisionProvider.extractAssistantContent(resp.body());
                if (content != null) {
                    content = content.replaceAll("(?is)<think>[\\s\\S]*?</think>", "").trim();
                }
                AiDeckPlaybook llmPart = AiDeckPlaybook.fromLlmJson(content, staticPb.deckHash, staticPb.lrigName, effModel);
                if (llmPart != null) {
                    AiDeckPlaybook sanitized = sanitizeLlmPlaybookAgainstDeck(llmPart, mainSets, lrigSets);
                    AiDeckPlaybook merged = staticPb.mergeWithLlm(sanitized);
                    savePlaybookCache(merged);
                    long ms = (System.nanoTime() - startNs) / 1_000_000L;
                    System.out.println("[AI-PLAYBOOK] Synthesized & cached (" + merged.deckHash + ", " + ms + "ms): "
                            + merged.archetype + " | combos=" + merged.combos.size());
                    return merged;
                }
                System.out.println("[AI-PLAYBOOK] LLM returned unparseable playbook, using Static baseline.");
            } else {
                System.out.println("[AI-PLAYBOOK] HTTP " + resp.statusCode() + " during analysis, using Static baseline.");
            }
        } catch (Exception e) {
            System.out.println("[AI-PLAYBOOK] Analysis skipped (" + e.getClass().getSimpleName() + "), using Static baseline.");
        }
        return staticPb;
    }

    /**
     * Builds a compact deduplicated deck catalog prompt (~800-1300 tokens) so even 4B local models
     * understand every LRIG, ARTS, Piece, Spell, and SIGNI in the deck in one pass.
     */
    public static String buildDeckAnalysisPrompt(List<String> mainSets, List<String> lrigSets, AiDeckPlaybook staticPb) {
        StringBuilder sb = new StringBuilder(2048);
        sb.append("STATIC_HINTS: LRIG=").append(staticPb != null ? staticPb.lrigName : "?")
          .append(" | Mechanics=").append(staticPb != null ? staticPb.detectedMechanics : "[]")
          .append(" | Classes=").append(staticPb != null ? staticPb.dominantClasses : "[]").append("\n\n");

        sb.append("LRIG_DECK:\n");
        Set<String> seenLrig = new LinkedHashSet<>();
        if (lrigSets != null) {
            for (String img : lrigSets) {
                Card c = CardLoader.getCardByImageSet(img);
                if (c == null) continue;
                String name = safeName(c, img);
                if (!seenLrig.add(name)) continue;
                // Skip vanilla Lv0-Lv2 Center LRIGs with no ability text to save tokens
                String text = AiAbilityClassifier.cleanCardTextForPrompt(cleanCardDescription(c), 120);
                if (c.getType() == CardType.LRIG && c.getLevel() < 3 && text.isEmpty()) continue;
                sb.append("- ").append(name).append(" [").append(c.getType()).append(" Lv").append(c.getLevel());
                String cost = formatCardCost(c);
                if (!cost.isEmpty()) sb.append(" ").append(cost);
                String timing = formatUseTiming(c.getUseTiming());
                if (!timing.isEmpty()) sb.append(" ").append(timing);
                sb.append("]");
                if (!text.isEmpty()) sb.append(": ").append(text);
                sb.append("\n");
            }
        }

        sb.append("\nMAIN_DECK:\n");
        Map<String, Integer> counts = new LinkedHashMap<>();
        Map<String, Card> refs = new LinkedHashMap<>();
        if (mainSets != null) {
            for (String img : mainSets) {
                Card c = CardLoader.getCardByImageSet(img);
                if (c == null) continue;
                String name = safeName(c, img);
                counts.merge(name, 1, Integer::sum);
                refs.putIfAbsent(name, c);
            }
        }
        int shown = 0;
        for (Map.Entry<String, Card> e : refs.entrySet()) {
            if (shown >= 22) break;
            Card c = e.getValue();
            String name = e.getKey();
            int qty = counts.getOrDefault(name, 1);
            if (isServantName(name, c)) {
                sb.append("- ").append(name).append(" x").append(qty).append(" [GUARD]\n");
                shown++;
                continue;
            }
            String text = AiAbilityClassifier.cleanCardTextForPrompt(cleanCardDescription(c), 95);
            sb.append("- ").append(name).append(" x").append(qty)
              .append(" [").append(c.getType());
            if (c.getLevel() > 0) sb.append(" Lv").append(c.getLevel());
            if (c.getPower() != null && c.getPower() > 0) sb.append(" ").append(c.getPower().intValue());
            String cost = formatCardCost(c);
            if (!cost.isEmpty()) sb.append(" ").append(cost);
            sb.append("]");
            if (!text.isEmpty()) sb.append(": ").append(text);
            sb.append("\n");
            shown++;
        }

        sb.append("\nReturn ONLY JSON with keys: archetype, gameplan, combos (max 4 short rules), "
                + "mulliganKeep (card names), enerPriority (card names), keyCards (card names), "
                + "artsTiming (map of ARTS/Piece name -> MAIN_EARLY|MAIN_MID|ATTACK_FINISHER|DEFENSE_SAVE).");
        return sb.toString();
    }

    public static String buildAnalysisRequestJson(String endpointUrl, String model, String systemPrompt, String userPrompt) {
        return buildAnalysisRequestJson(endpointUrl, model, systemPrompt, userPrompt, OfflineConfig.shouldThinkInAnalysis());
    }

    public static String buildAnalysisRequestJson(String endpointUrl, String model, String systemPrompt, String userPrompt, boolean enableThink) {
        int maxTokens = enableThink ? 768 : 300;
        StringBuilder sb = new StringBuilder(1024);
        sb.append("{\"model\":\"").append(JsonUtil.escape(model)).append("\",")
          .append("\"temperature\":0.1,")
          .append("\"max_tokens\":").append(maxTokens).append(",");
        if (LlmDecisionProvider.isOllamaEndpoint(endpointUrl)) {
            sb.append("\"response_format\":{\"type\":\"json_schema\",\"json_schema\":{\"name\":\"wixoss_deck_playbook\",\"strict\":true,\"schema\":{\"type\":\"object\",\"properties\":{")
              .append("\"archetype\":{\"type\":\"string\"},")
              .append("\"gameplan\":{\"type\":\"string\"},")
              .append("\"combos\":{\"type\":\"array\",\"items\":{\"type\":\"string\"}},")
              .append("\"mulliganKeep\":{\"type\":\"array\",\"items\":{\"type\":\"string\"}},")
              .append("\"enerPriority\":{\"type\":\"array\",\"items\":{\"type\":\"string\"}},")
              .append("\"keyCards\":{\"type\":\"array\",\"items\":{\"type\":\"string\"}},")
              .append("\"artsTiming\":{\"type\":\"object\",\"additionalProperties\":{\"type\":\"string\",\"enum\":[\"MAIN_EARLY\",\"MAIN_MID\",\"ATTACK_FINISHER\",\"DEFENSE_SAVE\"]}}")
              .append("},\"required\":[\"archetype\",\"gameplan\",\"combos\",\"mulliganKeep\",\"enerPriority\",\"keyCards\",\"artsTiming\"],\"additionalProperties\":false}}},");
            if (enableThink) {
                sb.append("\"think\":true,\"reasoning_effort\":\"low\",\"keep_alive\":\"15m\",");
            } else {
                sb.append("\"think\":false,\"reasoning_effort\":\"none\",\"keep_alive\":\"15m\",");
            }
        } else {
            sb.append("\"response_format\":{\"type\":\"json_object\"},");
            if (LlmPromptAndProtocol.isNvidiaEndpoint(endpointUrl)) {
                sb.append("\"chat_template_kwargs\":{\"enable_thinking\":").append(enableThink).append("},");
            }
        }
        sb.append("\"messages\":[")
          .append("{\"role\":\"system\",\"content\":\"").append(JsonUtil.escape(systemPrompt)).append("\"},")
          .append("{\"role\":\"user\",\"content\":\"").append(JsonUtil.escape(userPrompt)).append("\"}")
          .append("]}");
        return sb.toString();
    }

    /**
     * Filters LLM-suggested card names against the actual Main Deck and LRIG Deck cards so
     * hallucinated names, LRIGs, or ARTS never pollute mulliganKeep / enerPriority / keyCards!
     */
    private static AiDeckPlaybook sanitizeLlmPlaybookAgainstDeck(
            AiDeckPlaybook llm, List<String> mainSets, List<String> lrigSets) {
        if (llm == null) return null;
        Map<String, Card> mainByLower = new LinkedHashMap<>();
        if (mainSets != null) {
            for (String img : mainSets) {
                Card c = CardLoader.getCardByImageSet(img);
                if (c == null || c.getName() == null) continue;
                mainByLower.putIfAbsent(c.getName().trim().toLowerCase(Locale.ROOT), c);
            }
        }
        Map<String, String> lrigArtsByLower = new LinkedHashMap<>();
        if (lrigSets != null) {
            for (String img : lrigSets) {
                Card c = CardLoader.getCardByImageSet(img);
                if (c == null || c.getName() == null) continue;
                CardType ct = c.getType();
                if (ct == CardType.ARTS || ct == CardType.PIECE || ct == CardType.LRIG_ASSIST || ct == CardType.KEY) {
                    lrigArtsByLower.putIfAbsent(c.getName().trim().toLowerCase(Locale.ROOT), c.getName().trim());
                }
            }
        }

        Set<String> validMull = new LinkedHashSet<>();
        for (String name : llm.mulliganKeepNames) {
            if (validMull.size() >= 4) break;
            Card matched = findMatchingCard(name, mainByLower);
            if (matched != null && !isServantName(matched.getName(), matched)
                    && (matched.getType() == CardType.SPELL || matched.getLevel() <= 2)) {
                validMull.add(matched.getName().trim());
            }
        }
        Set<String> validEner = new LinkedHashSet<>();
        for (String name : llm.enerPriorityNames) {
            if (validEner.size() >= 5) break;
            Card matched = findMatchingCard(name, mainByLower);
            if (matched != null && !isServantName(matched.getName(), matched)) {
                validEner.add(matched.getName().trim());
            }
        }
        Set<String> validKey = new LinkedHashSet<>();
        for (String name : llm.keyCardNames) {
            if (validKey.size() >= 6) break;
            Card matched = findMatchingCard(name, mainByLower);
            if (matched != null && !isServantName(matched.getName(), matched)) {
                validKey.add(matched.getName().trim());
            }
        }
        Map<String, ArtsTimingRole> validArts = new LinkedHashMap<>();
        for (Map.Entry<String, ArtsTimingRole> e : llm.artsTimingHints.entrySet()) {
            String canonical = findMatchingName(e.getKey(), lrigArtsByLower);
            if (canonical != null && e.getValue() != null) {
                validArts.put(canonical, e.getValue());
            }
        }

        return new AiDeckPlaybook(
                llm.deckHash, llm.lrigName, llm.archetype, llm.gameplan, llm.combos,
                llm.detectedMechanics, llm.dominantClasses,
                validMull, validEner, validKey, validArts,
                PlaybookSource.LLM_SYNTHESIZED, llm.modelUsed);
    }

    private static Card findMatchingCard(String query, Map<String, Card> byLower) {
        if (query == null || query.trim().length() < 3) return null;
        String q = query.trim().toLowerCase(Locale.ROOT);
        Card exact = byLower.get(q);
        if (exact != null) return exact;
        for (Map.Entry<String, Card> e : byLower.entrySet()) {
            if (e.getKey().contains(q) || q.contains(e.getKey())) {
                return e.getValue();
            }
        }
        return null;
    }

    private static String findMatchingName(String query, Map<String, String> byLower) {
        if (query == null || query.trim().length() < 3) return null;
        String q = query.trim().toLowerCase(Locale.ROOT);
        String exact = byLower.get(q);
        if (exact != null) return exact;
        for (Map.Entry<String, String> e : byLower.entrySet()) {
            if (e.getKey().contains(q) || q.contains(e.getKey())) {
                return e.getValue();
            }
        }
        return null;
    }

    // ==================== Static Heuristics Helpers ====================

    private static void detectMechanicsFromText(String low, EnumSet<DeckMechanic> mechs, boolean isLrigDeck) {
        if (low.contains("#f") || low.contains("song fragment")) mechs.add(DeckMechanic.SONG_FRAGMENT);
        if (low.contains("[[acce]]") || low.contains("[[accessory]]") || low.contains("attached to it as an")
                || low.contains("アクセ")) mechs.add(DeckMechanic.ACCE_CRAFT);
        if (low.contains("=r ") || low.contains("[[rise]]") || low.contains("【ライズ】")) mechs.add(DeckMechanic.RISE_COMBO);
        if (low.contains("[[coin]]") || low.contains("gain ") && low.contains("coin") || low.contains("[[bet")) {
            if (isLrigDeck) mechs.add(DeckMechanic.COIN_GIMMICK);
        }
        if (low.contains("exceed") || low.contains("エクシード") || low.contains("from under this lrig")) {
            mechs.add(DeckMechanic.EXCEED_FOCUS);
        }
        if (low.contains("crush ") && low.contains("life cloth")) mechs.add(DeckMechanic.LIFE_CRUSH);
        if (isLrigDeck && looksLikeSelfMillOrTrashPayoff(low)) mechs.add(DeckMechanic.TRASH_SYNERGY);
        if (isLrigDeck && (low.contains("freeze") || low.contains("凍結"))) mechs.add(DeckMechanic.FREEZE_CONTROL);
        if (isLrigDeck && looksLikeOppDiscard(low)) mechs.add(DeckMechanic.HAND_DISRUPTION);
        if (isLrigDeck && (low.contains("power -") || low.contains("gets -") || low.contains("power becomes 0"))) mechs.add(DeckMechanic.POWER_MINUS);
        if (isLrigDeck && (low.contains("return it to their hand") || low.contains("bottom of their deck"))) mechs.add(DeckMechanic.BOUNCE_CONTROL);
    }

    private static boolean looksLikeSelfMillOrTrashPayoff(String low) {
        return (low.contains("of your deck into the trash") || low.contains("from your trash")
                || low.contains("in your trash") || low.contains("トラッシュから") || low.contains("トラッシュに置"));
    }

    private static boolean looksLikeOppDiscard(String low) {
        return (low.contains("opponent discards") || low.contains("your opponent chooses") && low.contains("discard")
                || (low.contains("opponent") && low.contains("from their hand") && low.contains("trash"))
                || (low.contains("対戦相手") && low.contains("手札") && low.contains("捨て")));
    }

    private static ArtsTimingRole inferStaticArtsRole(Card c, String low) {
        int timing = c.getUseTiming();
        boolean hasMain = (timing & UseTiming.MAIN) != 0;
        boolean hasAtk = (timing & UseTiming.ATTACK) != 0;
        boolean blocks = low.contains("you would be damaged") || low.contains("disable that attack")
                || low.contains("can't attack") || low.contains("cannot attack")
                || low.contains("aren't damaged") || low.contains("ダメージを受けない");
        boolean offensive = low.contains("lancer") || low.contains("assassin") || low.contains("double crush")
                || low.contains("can't guard") || low.contains("can't [[guard]]") || low.contains("crush");

        if (hasAtk && !hasMain) {
            if (blocks) return ArtsTimingRole.DEFENSE_SAVE;
            if (offensive) return ArtsTimingRole.ATTACK_FINISHER;
            return ArtsTimingRole.DEFENSE_SAVE;
        }
        if (hasMain && !hasAtk) {
            if (low.contains("during this game, you gain") || low.contains("このゲームの間、あなたは")
                    || low.contains("这场游戏期间，你得到")) {
                return ArtsTimingRole.MAIN_EARLY;
            }
            if (low.contains("limit upper") || low.contains("onto the field") || low.contains("banish")) {
                return ArtsTimingRole.MAIN_MID;
            }
            return ArtsTimingRole.MAIN_EARLY;
        }
        if (hasMain && hasAtk) {
            return blocks ? ArtsTimingRole.DEFENSE_SAVE : ArtsTimingRole.MAIN_MID;
        }
        return null;
    }

    private static String buildStaticArchetypeLabel(String bossLrig, EnumSet<DeckMechanic> mechs, Map<CardColor, Integer> colors) {
        List<String> tags = new ArrayList<>();
        if (mechs.contains(DeckMechanic.SONG_FRAGMENT)) tags.add("Song Fragment");
        if (mechs.contains(DeckMechanic.ACCE_CRAFT)) tags.add("Acce Craft");
        if (mechs.contains(DeckMechanic.RISE_COMBO)) tags.add("Rise");
        if (mechs.contains(DeckMechanic.TRASH_SYNERGY)) tags.add("Trash Synergy");
        if (mechs.contains(DeckMechanic.HAND_DISRUPTION)) tags.add("Hand Control");
        if (mechs.contains(DeckMechanic.FREEZE_CONTROL)) tags.add("Freeze Control");
        if (mechs.contains(DeckMechanic.BOUNCE_CONTROL)) tags.add("Bounce Tempo");
        if (mechs.contains(DeckMechanic.POWER_MINUS)) tags.add("Power-Minus");
        if (mechs.contains(DeckMechanic.ENER_RAMP)) tags.add("Ener Ramp");
        if (mechs.contains(DeckMechanic.RECOLLECT_FOCUS)) tags.add("Recollect");
        if (tags.isEmpty()) {
            CardColor top = CardColor.COLORLESS;
            int best = 0;
            for (Map.Entry<CardColor, Integer> e : colors.entrySet()) {
                if (e.getKey() != CardColor.COLORLESS && e.getValue() > best) {
                    best = e.getValue();
                    top = e.getKey();
                }
            }
            tags.add(top != CardColor.COLORLESS ? (top.name() + " Midrange") : "WIXOSS Midrange");
        }
        return String.join(" / ", tags.subList(0, Math.min(2, tags.size())));
    }

    private static String buildStaticGameplan(String bossLrig, String bossText, EnumSet<DeckMechanic> mechs, Set<String> classes) {
        StringBuilder sb = new StringBuilder();
        sb.append("Grow cleanly to Lv3");
        if (!bossLrig.isEmpty()) sb.append(" (").append(bossLrig).append(")");
        sb.append(". ");
        if (mechs.contains(DeckMechanic.SONG_FRAGMENT)) {
            sb.append("Charge #F Song Fragment cards into Ener to fuel LRIG abilities. ");
        }
        if (mechs.contains(DeckMechanic.TRASH_SYNERGY)) {
            sb.append("Build Trash early to power recursion/payoffs. ");
        }
        if (mechs.contains(DeckMechanic.HAND_DISRUPTION)) {
            sb.append("Pressure opponent hand size while protecting Life with Defense ARTS. ");
        }
        if (mechs.contains(DeckMechanic.FREEZE_CONTROL)) {
            sb.append("Freeze/down key blockers to deny counter-attacks. ");
        }
        if (mechs.contains(DeckMechanic.BOUNCE_CONTROL)) {
            sb.append("Bounce blockers to open lanes and push tempo. ");
        }
        if (mechs.contains(DeckMechanic.ENER_RAMP)) {
            sb.append("Ramp Ener early to afford high-impact Lv3 plays and defense. ");
        }
        if (!classes.isEmpty()) {
            sb.append("Prioritize ").append(String.join("/", classes)).append(" tribal synergies. ");
        }
        if (mechs.contains(DeckMechanic.RECOLLECT_FOCUS)) {
            sb.append("Track Recollect threshold before firing Recollect-gated ARTS.");
        }
        return sb.toString().trim();
    }

    private static List<String> buildStaticCombos(String bossLrig, EnumSet<DeckMechanic> mechs,
                                                  Set<String> classes, Set<String> enerPriority) {
        List<String> combos = new ArrayList<>();
        if (mechs.contains(DeckMechanic.SONG_FRAGMENT)) {
            combos.add("Keep #F Song Fragment cards in Ener so " + (!bossLrig.isEmpty() ? bossLrig : "Center LRIG") + " can trigger them");
        }
        if (mechs.contains(DeckMechanic.TRASH_SYNERGY)) {
            combos.add("Self-mill/fill Trash before activating Trash-dependent LRIG or SIGNI abilities");
        }
        if (mechs.contains(DeckMechanic.ACCE_CRAFT)) {
            combos.add("Attach Acce to upright attackers or Acce-synergy SIGNI before Attack Phase");
        }
        if (mechs.contains(DeckMechanic.RISE_COMBO)) {
            combos.add("Play base SIGNI first, then Rise onto it; never Rise onto an already-Risen upright SIGNI");
        }
        if (mechs.contains(DeckMechanic.RECOLLECT_FOCUS)) {
            combos.add("Use cheap Main/Defense ARTS first to unlock Recollect 4+ payoffs");
        }
        if (combos.isEmpty()) {
            combos.add("Use draw/search/ramp abilities before committing SIGNI to lanes");
        }
        return combos;
    }

    private static String cleanCardDescription(Card c) {
        if (c == null) return "";
        try {
            String clean = c.getCleanDescription();
            if (clean != null && !clean.trim().isEmpty()) return clean;
        } catch (Exception ignored) {}
        return c.getDescription() != null ? c.getDescription() : "";
    }

    private static String formatCardCost(Card c) {
        if (c == null || c.getCost() == null || c.getCost().getDataArray() == null || c.getCost().getDataArray().isEmpty()) {
            return "";
        }
        String first = c.getCost().getDataArray().get(0);
        return (first != null && !first.trim().isEmpty()) ? ("Cost:" + first.trim()) : "";
    }

    private static String formatUseTiming(int timing) {
        List<String> t = new ArrayList<>();
        if ((timing & UseTiming.MAIN) != 0) t.add("MAIN");
        if ((timing & UseTiming.ATTACK) != 0) t.add("ATK");
        if ((timing & UseTiming.SPELLCUTIN) != 0) t.add("CUTIN");
        return String.join("/", t);
    }

    private static boolean isServantName(String name, Card c) {
        if (c != null && c.canGuard()) return true;
        return name != null && name.toLowerCase(Locale.ROOT).contains("servant");
    }

    private static String safeName(Card c, String fallback) {
        if (c != null && c.getName() != null && !c.getName().trim().isEmpty()) {
            return c.getName().trim();
        }
        return fallback != null ? fallback : "Card";
    }

    private AiDeckAnalyzer() {}
}
