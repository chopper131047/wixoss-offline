package offline.ai;

import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Immutable per-deck strategic playbook generated once per unique decklist (SHA-256 cached).
 * Bridges Pre-Game Deck Analysis (Static + 1-Shot LLM) with both live LLM prompts
 * and 0ms Heuristic micro-decisions (Mulligan, Ener Charge, Search, Discard, Mode Choice).
 */
public final class AiDeckPlaybook {

    public enum DeckMechanic {
        TRASH_SYNERGY,
        FREEZE_CONTROL,
        HAND_DISRUPTION,
        POWER_MINUS,
        BOUNCE_CONTROL,
        ENER_RAMP,
        ACCE_CRAFT,
        RISE_COMBO,
        SONG_FRAGMENT,
        COIN_GIMMICK,
        RECOLLECT_FOCUS,
        UNDER_STACK,
        EXCEED_FOCUS,
        LIFE_CRUSH
    }

    public enum ArtsTimingRole {
        MAIN_EARLY,
        MAIN_MID,
        ATTACK_FINISHER,
        DEFENSE_SAVE
    }

    public enum PlaybookSource {
        STATIC,
        LLM_SYNTHESIZED
    }

    public final String deckHash;
    public final String lrigName;
    public final String archetype;
    public final String gameplan;
    public final List<String> combos;
    public final Set<DeckMechanic> detectedMechanics;
    public final Set<String> dominantClasses;
    public final Set<String> mulliganKeepNames;
    public final Set<String> enerPriorityNames;
    public final Set<String> keyCardNames;
    public final Map<String, ArtsTimingRole> artsTimingHints;
    public final PlaybookSource source;
    public final String modelUsed;

    // Lowercase lookup sets for fast O(1) runtime matching
    private final Set<String> mulliganKeepLower;
    private final Set<String> enerPriorityLower;
    private final Set<String> keyCardsLower;
    private final Map<String, ArtsTimingRole> artsTimingLower;

    public AiDeckPlaybook(
            String deckHash,
            String lrigName,
            String archetype,
            String gameplan,
            List<String> combos,
            Set<DeckMechanic> detectedMechanics,
            Set<String> dominantClasses,
            Set<String> mulliganKeepNames,
            Set<String> enerPriorityNames,
            Set<String> keyCardNames,
            Map<String, ArtsTimingRole> artsTimingHints,
            PlaybookSource source,
            String modelUsed) {
        this.deckHash = safe(deckHash);
        this.lrigName = safe(lrigName);
        this.archetype = safe(archetype);
        this.gameplan = safe(gameplan);
        this.combos = combos != null ? Collections.unmodifiableList(cleanList(combos, 5, 110)) : Collections.emptyList();
        EnumSet<DeckMechanic> mechs = EnumSet.noneOf(DeckMechanic.class);
        if (detectedMechanics != null) mechs.addAll(detectedMechanics);
        this.detectedMechanics = Collections.unmodifiableSet(mechs);
        this.dominantClasses = Collections.unmodifiableSet(cleanSet(dominantClasses, 6));
        this.mulliganKeepNames = Collections.unmodifiableSet(cleanSet(mulliganKeepNames, 10));
        this.enerPriorityNames = Collections.unmodifiableSet(cleanSet(enerPriorityNames, 12));
        this.keyCardNames = Collections.unmodifiableSet(cleanSet(keyCardNames, 12));

        Map<String, ArtsTimingRole> timingCopy = new LinkedHashMap<>();
        if (artsTimingHints != null) {
            for (Map.Entry<String, ArtsTimingRole> e : artsTimingHints.entrySet()) {
                if (e.getKey() != null && !e.getKey().trim().isEmpty() && e.getValue() != null) {
                    timingCopy.put(e.getKey().trim(), e.getValue());
                }
            }
        }
        this.artsTimingHints = Collections.unmodifiableMap(timingCopy);
        this.source = source != null ? source : PlaybookSource.STATIC;
        this.modelUsed = safe(modelUsed);

        this.mulliganKeepLower = toLowerSet(this.mulliganKeepNames);
        this.enerPriorityLower = toLowerSet(this.enerPriorityNames);
        this.keyCardsLower = toLowerSet(this.keyCardNames);
        Map<String, ArtsTimingRole> tl = new LinkedHashMap<>();
        for (Map.Entry<String, ArtsTimingRole> e : this.artsTimingHints.entrySet()) {
            tl.put(e.getKey().toLowerCase(Locale.ROOT), e.getValue());
        }
        this.artsTimingLower = Collections.unmodifiableMap(tl);
    }

    public boolean hasMechanic(DeckMechanic m) {
        return m != null && detectedMechanics.contains(m);
    }

    public boolean isMulliganKeep(String cardName) {
        return matchesNameSet(cardName, mulliganKeepLower);
    }

    public boolean isEnerPriority(String cardName) {
        return matchesNameSet(cardName, enerPriorityLower);
    }

    public boolean isKeyCard(String cardName) {
        return matchesNameSet(cardName, keyCardsLower);
    }

    public ArtsTimingRole getArtsTiming(String cardName) {
        if (cardName == null || cardName.trim().isEmpty() || artsTimingLower.isEmpty()) return null;
        String low = cardName.trim().toLowerCase(Locale.ROOT);
        ArtsTimingRole exact = artsTimingLower.get(low);
        if (exact != null) return exact;
        for (Map.Entry<String, ArtsTimingRole> e : artsTimingLower.entrySet()) {
            String k = e.getKey();
            if (k.length() >= 4 && (low.contains(k) || k.contains(low))) {
                return e.getValue();
            }
        }
        return null;
    }

    public boolean matchesDominantClass(String textOrClass) {
        if (textOrClass == null || textOrClass.isEmpty() || dominantClasses.isEmpty()) return false;
        String low = textOrClass.toLowerCase(Locale.ROOT);
        for (String cls : dominantClasses) {
            if (low.contains(cls.toLowerCase(Locale.ROOT))) return true;
        }
        return false;
    }

    private static boolean matchesNameSet(String cardName, Set<String> lowerSet) {
        if (cardName == null || cardName.trim().isEmpty() || lowerSet.isEmpty()) return false;
        String low = cardName.trim().toLowerCase(Locale.ROOT);
        if (lowerSet.contains(low)) return true;
        for (String entry : lowerSet) {
            if (entry.length() >= 4 && (low.contains(entry) || entry.contains(low))) {
                return true;
            }
        }
        return false;
    }

    /**
     * Merges an LLM-synthesized playbook on top of this static baseline so exact deterministic
     * detections (mechanics, dominant classes, #F ener targets) are preserved while adding
     * high-level LLM strategic gameplan, combos, and card priorities.
     */
    public AiDeckPlaybook mergeWithLlm(AiDeckPlaybook llm) {
        if (llm == null) return this;
        EnumSet<DeckMechanic> mergedMechs = EnumSet.noneOf(DeckMechanic.class);
        mergedMechs.addAll(this.detectedMechanics);
        mergedMechs.addAll(llm.detectedMechanics);

        Set<String> mergedClasses = new LinkedHashSet<>(this.dominantClasses);
        mergedClasses.addAll(llm.dominantClasses);

        Set<String> mergedKeep = new LinkedHashSet<>(llm.mulliganKeepNames);
        mergedKeep.addAll(this.mulliganKeepNames);

        Set<String> mergedEner = new LinkedHashSet<>(this.enerPriorityNames);
        mergedEner.addAll(llm.enerPriorityNames);

        Set<String> mergedKey = new LinkedHashSet<>(llm.keyCardNames);
        mergedKey.addAll(this.keyCardNames);

        Map<String, ArtsTimingRole> mergedArts = new LinkedHashMap<>(this.artsTimingHints);
        mergedArts.putAll(llm.artsTimingHints);

        String mergedArch = !llm.archetype.isEmpty() ? llm.archetype : this.archetype;
        String mergedPlan = !llm.gameplan.isEmpty() ? llm.gameplan : this.gameplan;
        List<String> mergedCombos = !llm.combos.isEmpty() ? llm.combos : this.combos;

        return new AiDeckPlaybook(
                !this.deckHash.isEmpty() ? this.deckHash : llm.deckHash,
                !this.lrigName.isEmpty() ? this.lrigName : llm.lrigName,
                mergedArch,
                mergedPlan,
                mergedCombos,
                mergedMechs,
                mergedClasses,
                mergedKeep,
                mergedEner,
                mergedKey,
                mergedArts,
                PlaybookSource.LLM_SYNTHESIZED,
                llm.modelUsed
        );
    }

    /**
     * Compact (~85-130 token) prompt header injected into every LLM decision.
     */
    public String toCompactPromptBlock() {
        StringBuilder sb = new StringBuilder(320);
        sb.append("PLAYBOOK: ");
        if (!lrigName.isEmpty()) sb.append(lrigName);
        if (!archetype.isEmpty()) {
            if (!lrigName.isEmpty()) sb.append(" - ");
            sb.append(archetype);
        }
        if (!detectedMechanics.isEmpty()) {
            sb.append(" [");
            int i = 0;
            for (DeckMechanic m : detectedMechanics) {
                if (i >= 4) break;
                if (i > 0) sb.append(",");
                sb.append(m.name());
                i++;
            }
            sb.append("]");
        }
        if (!gameplan.isEmpty()) {
            sb.append("\nPLAN: ").append(truncate(gameplan, 220));
        }
        if (!combos.isEmpty()) {
            sb.append("\nCOMBOS: ");
            int max = Math.min(3, combos.size());
            for (int i = 0; i < max; i++) {
                if (i > 0) sb.append(" | ");
                sb.append(truncate(combos.get(i), 85));
            }
        }
        if (!enerPriorityNames.isEmpty()) {
            sb.append("\nENER_TARGETS: ");
            int i = 0;
            for (String s : enerPriorityNames) {
                if (i >= 4) break;
                if (i > 0) sb.append(", ");
                sb.append(s);
                i++;
            }
        }
        return sb.toString().trim();
    }

    public String toShortStatusSummary() {
        String tag = (source == PlaybookSource.LLM_SYNTHESIZED) ? "LLM" : "Static";
        String arch = !archetype.isEmpty() ? archetype : (!lrigName.isEmpty() ? lrigName : "Ready");
        return tag + " (" + truncate(arch, 32) + ")";
    }

    // ==================== Zero-Dependency JSON Serialization ====================

    public String toJson() {
        StringBuilder sb = new StringBuilder(1024);
        sb.append("{\n");
        sb.append("  \"deckHash\": \"").append(escapeJson(deckHash)).append("\",\n");
        sb.append("  \"lrigName\": \"").append(escapeJson(lrigName)).append("\",\n");
        sb.append("  \"archetype\": \"").append(escapeJson(archetype)).append("\",\n");
        sb.append("  \"gameplan\": \"").append(escapeJson(gameplan)).append("\",\n");
        sb.append("  \"source\": \"").append(source.name()).append("\",\n");
        sb.append("  \"modelUsed\": \"").append(escapeJson(modelUsed)).append("\",\n");
        sb.append("  \"combos\": ").append(stringListToJson(combos)).append(",\n");
        List<String> mechNames = new ArrayList<>();
        for (DeckMechanic m : detectedMechanics) mechNames.add(m.name());
        sb.append("  \"detectedMechanics\": ").append(stringListToJson(mechNames)).append(",\n");
        sb.append("  \"dominantClasses\": ").append(stringListToJson(new ArrayList<>(dominantClasses))).append(",\n");
        sb.append("  \"mulliganKeep\": ").append(stringListToJson(new ArrayList<>(mulliganKeepNames))).append(",\n");
        sb.append("  \"enerPriority\": ").append(stringListToJson(new ArrayList<>(enerPriorityNames))).append(",\n");
        sb.append("  \"keyCards\": ").append(stringListToJson(new ArrayList<>(keyCardNames))).append(",\n");
        sb.append("  \"artsTiming\": {");
        int i = 0;
        for (Map.Entry<String, ArtsTimingRole> e : artsTimingHints.entrySet()) {
            if (i > 0) sb.append(", ");
            sb.append("\"").append(escapeJson(e.getKey())).append("\": \"").append(e.getValue().name()).append("\"");
            i++;
        }
        sb.append("}\n}\n");
        return sb.toString();
    }

    public static AiDeckPlaybook fromJson(String json) {
        if (json == null || json.trim().isEmpty()) return null;
        String deckHash = extractJsonString(json, "deckHash");
        String lrigName = extractJsonString(json, "lrigName");
        String archetype = extractJsonString(json, "archetype");
        String gameplan = extractJsonString(json, "gameplan");
        String sourceStr = extractJsonString(json, "source");
        String modelUsed = extractJsonString(json, "modelUsed");

        List<String> combos = extractJsonStringArray(json, "combos");
        List<String> mechStrs = extractJsonStringArray(json, "detectedMechanics");
        Set<DeckMechanic> mechs = EnumSet.noneOf(DeckMechanic.class);
        for (String ms : mechStrs) {
            try {
                mechs.add(DeckMechanic.valueOf(ms.trim().toUpperCase(Locale.ROOT)));
            } catch (Exception ignored) {}
        }
        Set<String> classes = new LinkedHashSet<>(extractJsonStringArray(json, "dominantClasses"));
        Set<String> mullKeep = new LinkedHashSet<>(extractJsonStringArray(json, "mulliganKeep"));
        Set<String> enerPrio = new LinkedHashSet<>(extractJsonStringArray(json, "enerPriority"));
        Set<String> keyCards = new LinkedHashSet<>(extractJsonStringArray(json, "keyCards"));
        Map<String, ArtsTimingRole> artsMap = extractArtsTimingMap(json, "artsTiming");

        PlaybookSource src = PlaybookSource.STATIC;
        if ("LLM_SYNTHESIZED".equalsIgnoreCase(sourceStr)) {
            src = PlaybookSource.LLM_SYNTHESIZED;
        }
        if (archetype.isEmpty() && gameplan.isEmpty() && combos.isEmpty() && mechs.isEmpty()) {
            return null;
        }
        return new AiDeckPlaybook(deckHash, lrigName, archetype, gameplan, combos,
                mechs, classes, mullKeep, enerPrio, keyCards, artsMap, src, modelUsed);
    }

    /**
     * Parses a strict JSON object returned by the LLM Deck Analyzer into a partial AiDeckPlaybook
     * ready to be merged onto the Static baseline.
     */
    public static AiDeckPlaybook fromLlmJson(String content, String deckHash, String lrigName, String modelUsed) {
        if (content == null || content.trim().isEmpty()) return null;
        String cleaned = content.replaceAll("(?is)<think>[\\s\\S]*?</think>", "").trim();
        String archetype = extractJsonString(cleaned, "archetype");
        String gameplan = extractJsonString(cleaned, "gameplan");
        List<String> combos = extractJsonStringArray(cleaned, "combos");
        Set<String> mullKeep = new LinkedHashSet<>(extractJsonStringArray(cleaned, "mulliganKeep"));
        Set<String> enerPrio = new LinkedHashSet<>(extractJsonStringArray(cleaned, "enerPriority"));
        Set<String> keyCards = new LinkedHashSet<>(extractJsonStringArray(cleaned, "keyCards"));
        Map<String, ArtsTimingRole> artsMap = extractArtsTimingMap(cleaned, "artsTiming");

        if (archetype.isEmpty() && gameplan.isEmpty() && combos.isEmpty()) {
            return null;
        }
        return new AiDeckPlaybook(deckHash, lrigName, archetype, gameplan, combos,
                EnumSet.noneOf(DeckMechanic.class), Collections.emptySet(),
                mullKeep, enerPrio, keyCards, artsMap, PlaybookSource.LLM_SYNTHESIZED, modelUsed);
    }

    public static ArtsTimingRole parseArtsTimingRole(String raw) {
        if (raw == null || raw.trim().isEmpty()) return null;
        String u = raw.trim().toUpperCase(Locale.ROOT).replace('-', '_').replace(' ', '_');
        for (ArtsTimingRole r : ArtsTimingRole.values()) {
            if (r.name().equals(u)) return r;
        }
        if (u.contains("DEFENSE") || u.contains("SAVE") || u.contains("BLOCK")) return ArtsTimingRole.DEFENSE_SAVE;
        if (u.contains("ATTACK") || u.contains("FINISH") || u.contains("LETHAL")) return ArtsTimingRole.ATTACK_FINISHER;
        if (u.contains("EARLY")) return ArtsTimingRole.MAIN_EARLY;
        if (u.contains("MAIN") || u.contains("MID")) return ArtsTimingRole.MAIN_MID;
        return null;
    }

    // ==================== Minimal JSON Helpers ====================

    private static String extractJsonString(String json, String key) {
        int keyPos = findJsonKey(json, key);
        if (keyPos < 0) return "";
        int colon = json.indexOf(':', keyPos);
        if (colon < 0) return "";
        int i = skipWhitespace(json, colon + 1);
        if (i >= json.length() || json.charAt(i) != '"') return "";
        int[] nextIdx = new int[1];
        return readJsonQuotedString(json, i, nextIdx);
    }

    private static List<String> extractJsonStringArray(String json, String key) {
        List<String> out = new ArrayList<>();
        int keyPos = findJsonKey(json, key);
        if (keyPos < 0) return out;
        int colon = json.indexOf(':', keyPos);
        if (colon < 0) return out;
        int i = skipWhitespace(json, colon + 1);
        if (i >= json.length() || json.charAt(i) != '[') return out;
        i++;
        int[] nextIdx = new int[1];
        while (i < json.length()) {
            i = skipWhitespace(json, i);
            if (i >= json.length() || json.charAt(i) == ']') break;
            if (json.charAt(i) == '"') {
                String val = readJsonQuotedString(json, i, nextIdx);
                if (!val.trim().isEmpty()) out.add(val.trim());
                i = nextIdx[0];
            } else {
                i++;
            }
        }
        return out;
    }

    private static Map<String, ArtsTimingRole> extractArtsTimingMap(String json, String key) {
        Map<String, ArtsTimingRole> out = new LinkedHashMap<>();
        int keyPos = findJsonKey(json, key);
        if (keyPos < 0) return out;
        int colon = json.indexOf(':', keyPos);
        if (colon < 0) return out;
        int i = skipWhitespace(json, colon + 1);
        if (i >= json.length() || json.charAt(i) != '{') return out;
        i++;
        int[] nextIdx = new int[1];
        while (i < json.length()) {
            i = skipWhitespace(json, i);
            if (i >= json.length() || json.charAt(i) == '}') break;
            if (json.charAt(i) == '"') {
                String k = readJsonQuotedString(json, i, nextIdx);
                i = skipWhitespace(json, nextIdx[0]);
                if (i < json.length() && json.charAt(i) == ':') {
                    i = skipWhitespace(json, i + 1);
                    if (i < json.length() && json.charAt(i) == '"') {
                        String v = readJsonQuotedString(json, i, nextIdx);
                        ArtsTimingRole role = parseArtsTimingRole(v);
                        if (!k.trim().isEmpty() && role != null) {
                            out.put(k.trim(), role);
                        }
                        i = nextIdx[0];
                        continue;
                    }
                }
            }
            i++;
        }
        return out;
    }

    private static int findJsonKey(String json, String key) {
        Pattern p = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:");
        Matcher m = p.matcher(json);
        return m.find() ? m.start() : -1;
    }

    private static int skipWhitespace(String s, int i) {
        while (i < s.length() && Character.isWhitespace(s.charAt(i))) i++;
        return i;
    }

    private static String readJsonQuotedString(String s, int openQuoteIdx, int[] outNextIdx) {
        StringBuilder sb = new StringBuilder();
        boolean esc = false;
        int i = openQuoteIdx + 1;
        while (i < s.length()) {
            char c = s.charAt(i++);
            if (esc) {
                switch (c) {
                    case 'n': sb.append('\n'); break;
                    case 'r': sb.append('\r'); break;
                    case 't': sb.append('\t'); break;
                    case '"': sb.append('"'); break;
                    case '\\': sb.append('\\'); break;
                    default: sb.append(c); break;
                }
                esc = false;
            } else if (c == '\\') {
                esc = true;
            } else if (c == '"') {
                break;
            } else {
                sb.append(c);
            }
        }
        if (outNextIdx != null && outNextIdx.length > 0) outNextIdx[0] = i;
        return sb.toString();
    }

    private static String stringListToJson(List<String> items) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < items.size(); i++) {
            if (i > 0) sb.append(", ");
            sb.append("\"").append(escapeJson(items.get(i))).append("\"");
        }
        sb.append("]");
        return sb.toString();
    }

    private static String escapeJson(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            switch (ch) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default:
                    if (ch >= 0x20) sb.append(ch);
                    break;
            }
        }
        return sb.toString();
    }

    private static String safe(String s) {
        return s == null ? "" : s.trim();
    }

    private static List<String> cleanList(List<String> in, int maxItems, int maxChars) {
        List<String> out = new ArrayList<>();
        for (String s : in) {
            if (out.size() >= maxItems) break;
            if (s != null && !s.trim().isEmpty()) {
                out.add(truncate(s.trim(), maxChars));
            }
        }
        return out;
    }

    private static Set<String> cleanSet(Set<String> in, int maxItems) {
        Set<String> out = new LinkedHashSet<>();
        if (in != null) {
            for (String s : in) {
                if (out.size() >= maxItems) break;
                if (s != null && !s.trim().isEmpty()) out.add(s.trim());
            }
        }
        return out;
    }

    private static Set<String> toLowerSet(Set<String> in) {
        Set<String> out = new LinkedHashSet<>();
        for (String s : in) out.add(s.toLowerCase(Locale.ROOT));
        return Collections.unmodifiableSet(out);
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, Math.max(0, max - 3)) + "...";
    }
}
