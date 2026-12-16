package offline.common;

public final class OfflineConfig {
    public static final String ORIG_HOST_IP = "51.68.136.140";
    public static final String LOCAL_HOST = "127.0.0.1";

    public static final int PORT_GATEWAY = 42001;
    public static final int PORT_ROOMS = 42005;
    public static final int PORT_GAME_BASE = 42007;
    public static final int PORT_META = 42099;

    public static final String PROP_ENABLED = "openbatoru.offline.enabled";
    public static final String PROP_HOST = "openbatoru.offline.host";
    public static final String PROP_AUTOSTART = "openbatoru.offline.autostart";
    public static final String PROP_ROLE = "openbatoru.offline.role"; // HOST or GUEST
    public static final String PROP_USERNAME = "openbatoru.offline.username";
    public static final String PROP_OPPONENT = "openbatoru.offline.opponent";
    public static final String PROP_KEYHASH = "openbatoru.offline.keyHash";
    public static final String PROP_PORT_OFFSET = "openbatoru.offline.portOffset";
    public static final String PROP_GAME_ID = "openbatoru.offline.gameId";
    public static final String PROP_FORMAT = "openbatoru.offline.format"; // ALL_STAR, KEY, DIVA
    public static final String PROP_STARTING_PLAYER = "openbatoru.offline.startingPlayer"; // RANDOM, HOST, GUEST
    public static final String PROP_ROOM_FLAGS = "openbatoru.offline.roomFlags";
    public static final String PROP_LOG_FILE = "openbatoru.offline.logFile";
    public static final String PROP_AUTO_SAVE_REPLAY = "openbatoru.offline.autoSaveReplay";
    public static final String PROP_WIN_X = "openbatoru.offline.winX";
    public static final String PROP_WIN_Y = "openbatoru.offline.winY";
    public static final String PROP_WIN_W = "openbatoru.offline.winW";
    public static final String PROP_WIN_H = "openbatoru.offline.winH";

    // Phase 2: AI Opponent settings
    public static final String PROP_AI_ENABLED = "openbatoru.offline.ai.enabled";
    public static final String PROP_AI_ENGINE = "openbatoru.offline.ai.engine"; // HEURISTIC (future: LLM)
    public static final String PROP_AI_DIFFICULTY = "openbatoru.offline.ai.difficulty"; // EASY, NORMAL, HARD
    public static final String PROP_AI_HIDE_WINDOW = "openbatoru.offline.ai.hideWindow";
    public static final String PROP_AI_DELAY_MS = "openbatoru.offline.ai.delayMs";
    public static final String PROP_AI_DECK_PATH = "openbatoru.offline.ai.deckPath";
    public static final String PROP_AI_VERBOSE_LOG = "openbatoru.offline.ai.verboseLog";

    // Phase 3: Hybrid LLM settings (OpenAI-compatible: Ollama Local / Gemini / OpenAI)
    public static final String PROP_LLM_ENDPOINT = "openbatoru.offline.ai.llm.endpoint";
    public static final String PROP_LLM_MODEL = "openbatoru.offline.ai.llm.model";
    public static final String PROP_LLM_API_KEY = "openbatoru.offline.ai.llm.apiKey";
    public static final String PROP_LLM_TIMEOUT_MS = "openbatoru.offline.ai.llm.timeoutMs";
    public static final String PROP_LLM_THINK_MODE = "openbatoru.offline.ai.llm.think"; // off | analysis | always

    public static final String DEFAULT_LLM_ENDPOINT = "http://localhost:11434/v1/chat/completions";
    public static final String DEFAULT_LLM_MODEL = "qwen3:4b";
    public static final int DEFAULT_LLM_TIMEOUT_MS = 20000;
    public static final int DEFAULT_LLM_ANALYSIS_TIMEOUT_MS = 45000;
    public static final String DEFAULT_LLM_THINK_MODE = "analysis";

    public static boolean isOfflineEnabled() {
        return "true".equalsIgnoreCase(System.getProperty(PROP_ENABLED, "false"));
    }

    public static String getTargetHost() {
        return System.getProperty(PROP_HOST, LOCAL_HOST);
    }

    public static boolean isAiEnabled() {
        return "true".equalsIgnoreCase(System.getProperty(PROP_AI_ENABLED, "false"));
    }

    public static String getAiEngine() {
        return System.getProperty(PROP_AI_ENGINE, "HEURISTIC");
    }

    public static String getAiDifficulty() {
        return System.getProperty(PROP_AI_DIFFICULTY, "NORMAL");
    }

    public static boolean isAiWindowHidden() {
        return "true".equalsIgnoreCase(System.getProperty(PROP_AI_HIDE_WINDOW, "false"));
    }

    public static int getAiDelayMs() {
        try {
            return Math.max(100, Integer.parseInt(System.getProperty(PROP_AI_DELAY_MS, "1200")));
        } catch (Exception e) {
            return 1200;
        }
    }

    public static String getAiDeckPath() {
        String v = System.getProperty(PROP_AI_DECK_PATH, "");
        return v == null ? "" : v.trim();
    }

    public static String getLlmEndpoint() {
        String v = System.getProperty(PROP_LLM_ENDPOINT, DEFAULT_LLM_ENDPOINT);
        return (v == null || v.trim().isEmpty()) ? DEFAULT_LLM_ENDPOINT : v.trim();
    }

    public static String getLlmModel() {
        String v = System.getProperty(PROP_LLM_MODEL, DEFAULT_LLM_MODEL);
        return (v == null || v.trim().isEmpty()) ? DEFAULT_LLM_MODEL : v.trim();
    }

    public static String getLlmApiKey() {
        String v = System.getProperty(PROP_LLM_API_KEY, "");
        return v == null ? "" : v.trim();
    }

    public static int getLlmTimeoutMs() {
        try {
            return Math.max(1000, Math.min(60000,
                    Integer.parseInt(System.getProperty(PROP_LLM_TIMEOUT_MS, String.valueOf(DEFAULT_LLM_TIMEOUT_MS)))));
        } catch (Exception e) {
            return DEFAULT_LLM_TIMEOUT_MS;
        }
    }

    public static String getLlmThinkMode() {
        String v = System.getProperty(PROP_LLM_THINK_MODE, DEFAULT_LLM_THINK_MODE);
        if (v == null || v.trim().isEmpty()) return DEFAULT_LLM_THINK_MODE;
        String low = v.trim().toLowerCase(java.util.Locale.ROOT);
        if ("off".equals(low) || "false".equals(low)) return "off";
        if ("always".equals(low) || "true".equals(low)) return "always";
        if ("analysis".equals(low)) return "analysis";
        return DEFAULT_LLM_THINK_MODE;
    }

    public static boolean shouldThinkInAnalysis() {
        String mode = getLlmThinkMode();
        return "analysis".equals(mode) || "always".equals(mode);
    }

    public static boolean shouldThinkInGame() {
        return "always".equals(getLlmThinkMode());
    }

    public static boolean isAiVerboseLog() {
        return !"false".equalsIgnoreCase(System.getProperty(PROP_AI_VERBOSE_LOG, "true"));
    }

    public static boolean isAutoSaveReplay() {
        return !"false".equalsIgnoreCase(System.getProperty(PROP_AUTO_SAVE_REPLAY, "true"));
    }

    private OfflineConfig() {}
}
