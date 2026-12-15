package offline.server;

import offline.common.OfflineConfig;

import java.nio.file.Path;
import java.util.Random;

/**
 * Standalone entry point for the Local Offline Server.
 * Can be run directly via CLI or started in-process from OfflineLauncherApp.
 */
public final class OfflineServerMain {

    private final GatewayServer gatewayServer = new GatewayServer();
    private GameSession gameSession;

    public void startSession(
            Path hostDeckPath,
            Path guestDeckPath,
            String startingPlayerChoice,
            int portOffset,
            long seed) throws Exception {
        startSession(hostDeckPath, guestDeckPath, startingPlayerChoice, portOffset, seed,
                null, null, 1, 2);
    }

    public void startSession(
            Path hostDeckPath,
            Path guestDeckPath,
            String startingPlayerChoice,
            int portOffset,
            long seed,
            String hostName,
            String guestName,
            int gameId,
            int playFormatId) throws Exception {
        DeckFileLoader.ParsedDeck hostDeck = DeckFileLoader.loadDeck(hostDeckPath);
        DeckFileLoader.ParsedDeck guestDeck = DeckFileLoader.loadDeck(guestDeckPath);

        int startingRole;
        if ("HOST".equalsIgnoreCase(startingPlayerChoice)) {
            startingRole = AuthoritativeGameState.ROLE_HOST;
        } else if ("GUEST".equalsIgnoreCase(startingPlayerChoice)) {
            startingRole = AuthoritativeGameState.ROLE_GUEST;
        } else {
            startingRole = new Random(seed).nextBoolean()
                    ? AuthoritativeGameState.ROLE_HOST
                    : AuthoritativeGameState.ROLE_GUEST;
        }

        AuthoritativeGameState state = new AuthoritativeGameState(hostDeck, guestDeck, startingRole, seed);
        try {
            gatewayServer.start();
        } catch (Exception e) {
            System.out.println("[OfflineServerMain] Gateway/Rooms port already bound, continuing with GameSession: " + e.getMessage());
        }
        int gamePort = OfflineConfig.PORT_GAME_BASE + portOffset;
        gameSession = new GameSession(gamePort, gamePort, state);
        String hName = (hostName != null && !hostName.trim().isEmpty()) ? hostName.trim() : hostDeck.fileName;
        String gName = (guestName != null && !guestName.trim().isEmpty()) ? guestName.trim() : guestDeck.fileName;
        gameSession.configureReplay(hName, gName, gameId, playFormatId, Path.of("replays"));
        gameSession.start();
        System.out.println("[OfflineServerMain] Session ready! HOST=" + hostDeck.fileName
                + " (LRIG=" + hostDeck.lrigDeck.size() + ", MAIN=" + hostDeck.mainDeck.size() + ")"
                + " vs GUEST=" + guestDeck.fileName
                + " (LRIG=" + guestDeck.lrigDeck.size() + ", MAIN=" + guestDeck.mainDeck.size() + ")"
                + ", startingRole=" + startingRole);
    }

    public void stop() {
        if (gameSession != null) gameSession.stop();
        gatewayServer.stop();
    }

    public static void main(String[] args) throws Exception {
        String hostDeck = null;
        String guestDeck = null;
        String startingPlayer = "RANDOM";
        int portOffset = 0;
        long seed = System.currentTimeMillis();

        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--hostDeck": hostDeck = args[++i]; break;
                case "--guestDeck": guestDeck = args[++i]; break;
                case "--starting": startingPlayer = args[++i]; break;
                case "--portOffset": portOffset = Integer.parseInt(args[++i]); break;
                case "--seed": seed = Long.parseLong(args[++i]); break;
            }
        }
        if (hostDeck == null || guestDeck == null) {
            System.err.println("Usage: OfflineServerMain --hostDeck <path> --guestDeck <path> [--starting RANDOM|HOST|GUEST] [--portOffset 0]");
            System.exit(1);
        }

        OfflineServerMain srv = new OfflineServerMain();
        srv.startSession(Path.of(hostDeck), Path.of(guestDeck), startingPlayer, portOffset, seed);

        Runtime.getRuntime().addShutdownHook(new Thread(srv::stop));
        Thread.currentThread().join();
    }
}
