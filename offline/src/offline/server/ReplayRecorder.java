package offline.server;

import offline.server.AuthoritativeGameState.CardRecord;
import offline.server.AuthoritativeGameState.PlayerZones;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Records the authoritative HOST-perspective packet stream during an offline match
 * and saves a valid Open!batoru {@code .replay} file into {@code replays/} on game end.
 */
public final class ReplayRecorder {

    public static final String APP_VERSION = "0.19.48-beta";
    private static final DateTimeFormatter FILE_TS_FMT = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");

    private static final Set<String> IGNORED_TOKENS = new HashSet<>(Arrays.asList(
            "C", "CX", "0", "0X", "RRX", "GGX", "RQDINFO", "DINFO"
    ));

    private final String appVersion;
    private final long timestampStartSec;
    private final List<String> lines = Collections.synchronizedList(new ArrayList<>());
    private final AtomicBoolean saved = new AtomicBoolean(false);

    private volatile String hostName = "Player1";
    private volatile String guestName = "Player2";
    private volatile int gameId = 1;
    private volatile int playFormatId = 2; // DIVA default
    private volatile Path outputDir = Path.of("replays");
    private volatile Path lastSavedPath = null;

    public ReplayRecorder() {
        this(APP_VERSION);
    }

    public ReplayRecorder(String appVersion) {
        this.appVersion = (appVersion != null && !appVersion.isEmpty()) ? appVersion : APP_VERSION;
        this.timestampStartSec = System.currentTimeMillis() / 1000L;
    }

    public void configureMetadata(String hostName, String guestName, int gameId, int playFormatId, Path outputDir) {
        if (hostName != null && !hostName.trim().isEmpty()) {
            this.hostName = sanitizePipe(hostName.trim());
        }
        if (guestName != null && !guestName.trim().isEmpty()) {
            this.guestName = sanitizePipe(guestName.trim());
        }
        if (gameId > 0) {
            this.gameId = gameId;
        }
        if (playFormatId >= 0) {
            this.playFormatId = playFormatId;
        }
        if (outputDir != null) {
            this.outputDir = outputDir;
        }
    }

    /**
     * Records a HOST-perspective packet line in Open!batoru replay format:
     * {@code <orderId>|<TOKEN>$<arg0>|<arg1>|...}
     */
    public void recordPacket(int orderId, String token, List<String> args) {
        if (saved.get() || token == null || token.isEmpty() || IGNORED_TOKENS.contains(token)) {
            return;
        }
        StringBuilder sb = new StringBuilder();
        sb.append(Math.max(0, orderId)).append('|').append(token).append('$');
        if (args != null && !args.isEmpty()) {
            for (int i = 0; i < args.size(); i++) {
                if (i > 0) sb.append('|');
                String a = args.get(i);
                sb.append(a != null ? a : "");
            }
        }
        lines.add(sb.toString());
    }

    /**
     * Saves the replay file once when the game ends. Returns the saved path, or null if skipped/already saved.
     *
     * @param state            current authoritative game state
     * @param totalTurns       total turn count observed
     * @param winnerRole       0 (HOST), 1 (GUEST), or -1 (unknown/draw)
     * @param endReasonOrdinal 0=NORMAL, 1=SURRENDER, 2=DISCONNECT, 3=TIME_LIMIT
     */
    public Path saveIfNeeded(AuthoritativeGameState state, int totalTurns, int winnerRole, int endReasonOrdinal) {
        if (!saved.compareAndSet(false, true)) {
            return lastSavedPath;
        }
        if (lines.isEmpty()) {
            return null;
        }
        try {
            Files.createDirectories(outputDir);
            String ts = LocalDateTime.now().format(FILE_TS_FMT);
            String fileName = "offline-" + ts + "-" + sanitizeFilePart(hostName) + "-vs-" + sanitizeFilePart(guestName) + ".replay";
            Path target = outputDir.resolve(fileName);
            int suffix = 1;
            while (Files.exists(target)) {
                target = outputDir.resolve("offline-" + ts + "-" + sanitizeFilePart(hostName)
                        + "-vs-" + sanitizeFilePart(guestName) + "-" + suffix++ + ".replay");
            }

            List<String> out = new ArrayList<>(lines.size() + 2);
            // Line 1: O!b|<version>|<username>|<usernameOP>|<rolePlayer=0>|<gameId>|<playFormat>|<timestampGameStart>
            out.add("O!b|" + appVersion + "|" + hostName + "|" + guestName + "|0|" + gameId + "|" + playFormatId + "|" + timestampStartSec);

            // Line 2: Info|<totalTurns>|<isWin>|<ownCenter>|<ownAssistL>|<ownAssistR>|<opCenter>|<opAssistL>|<opAssistR>|<ownLC>|<opLC>|<ownKeys>|<opKeys>|<endReason>
            String winStr = (winnerRole == AuthoritativeGameState.ROLE_HOST) ? "true"
                    : (winnerRole == AuthoritativeGameState.ROLE_GUEST ? "false" : "");
            PlayerZones host = (state != null) ? state.getPlayer(AuthoritativeGameState.ROLE_HOST) : null;
            PlayerZones guest = (state != null) ? state.getPlayer(AuthoritativeGameState.ROLE_GUEST) : null;

            String hCenter = lrigImg(host != null ? host.centerLrigLv0 : null);
            String hAssistL = lrigImg(host != null ? host.assistLeftLv0 : null);
            String hAssistR = lrigImg(host != null ? host.assistRightLv0 : null);
            String gCenter = lrigImg(guest != null ? guest.centerLrigLv0 : null);
            String gAssistL = lrigImg(guest != null ? guest.assistLeftLv0 : null);
            String gAssistR = lrigImg(guest != null ? guest.assistRightLv0 : null);
            int hLc = (host != null) ? host.lifeCloth.size() : 0;
            int gLc = (guest != null) ? guest.lifeCloth.size() : 0;
            int clampedReason = Math.max(0, Math.min(3, endReasonOrdinal));

            out.add("Info|" + Math.max(1, totalTurns) + "|" + winStr + "|"
                    + hCenter + "|" + hAssistL + "|" + hAssistR + "|"
                    + gCenter + "|" + gAssistL + "|" + gAssistR + "|"
                    + hLc + "|" + gLc + "|||" + clampedReason);

            synchronized (lines) {
                out.addAll(lines);
            }

            Files.write(target, out, StandardCharsets.UTF_8);
            lastSavedPath = target;
            System.out.println("[ReplayRecorder] Saved replay (" + out.size() + " lines): " + target);
            return target;
        } catch (Exception e) {
            System.err.println("[ReplayRecorder] Failed to save replay: " + e);
            return null;
        }
    }

    public Path getLastSavedPath() {
        return lastSavedPath;
    }

    private static String lrigImg(CardRecord rec) {
        return (rec != null && rec.imageSet != null) ? rec.imageSet : "";
    }

    private static String sanitizePipe(String s) {
        return s.replace('|', '_').replace('\r', ' ').replace('\n', ' ');
    }

    private static String sanitizeFilePart(String s) {
        String clean = s.replaceAll("[^a-zA-Z0-9._-]", "_");
        if (clean.length() > 24) clean = clean.substring(0, 24);
        return clean.isEmpty() ? "player" : clean;
    }
}
