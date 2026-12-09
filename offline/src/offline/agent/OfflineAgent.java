package offline.agent;

import offline.common.OfflineConfig;
import java.lang.instrument.Instrumentation;

/**
 * Java Agent loaded via -javaagent:offline/build/offline-agent.jar.
 * Non-destructively transforms OpenBatoru.jar classes in memory when offline mode is enabled.
 */
public final class OfflineAgent {

    public static void premain(String agentArgs, Instrumentation inst) {
        if (!OfflineConfig.isOfflineEnabled()) {
            return;
        }
        System.out.println("[OfflineAgent] Enabled! Target host=" + OfflineConfig.getTargetHost()
                + ", role=" + System.getProperty(OfflineConfig.PROP_ROLE, "NONE")
                + ", autostart=" + System.getProperty(OfflineConfig.PROP_AUTOSTART, "false"));
        inst.addTransformer(new ClassPatcher(), false);
    }

    private OfflineAgent() {}
}
