package offline.common;

/**
 * Minimal zero-dependency JSON string escaping helper shared by AI prompt builders and caches.
 */
public final class JsonUtil {

    private JsonUtil() {}

    /**
     * Escapes quotes, backslashes, and control characters for safe embedding inside JSON strings.
     */
    public static String escape(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length() + 16);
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
}
