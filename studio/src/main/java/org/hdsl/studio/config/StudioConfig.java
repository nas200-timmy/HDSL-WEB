package org.hdsl.studio.config;

import java.nio.file.Path;
import org.hdsl.studio.DeploymentContext.Mode;

/**
 * Command-line / environment configuration (docs/studio.md §1.1). Command line
 * wins; HDSL_STUDIO_* variables are the fallback so the panel can drive the
 * process either way.
 */
public record StudioConfig(
        Mode mode,
        String host,
        int port,
        Path data,
        String launchToken,
        boolean tls,
        int jobConcurrency,
        long agentApproveAboveCents,
        long agentDailyCapCents) {

    public static StudioConfig parse(String[] args) {
        String mode = env("MODE", "standalone");
        String host = null;
        int port = Integer.parseInt(env("PORT", "3080"));
        Path data = Path.of(env("DATA", defaultData()));
        String token = env("LAUNCH_TOKEN", "");
        boolean tls = true;
        int concurrency = 2;
        long approveAbove = 0;     // agent 任务一律等人工批准 — docs/studio.md §4.4
        long dailyCap = 5000;      // ¥50.00
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--mode" -> mode = args[++i];
                case "--host" -> host = args[++i];
                case "--port" -> port = Integer.parseInt(args[++i]);
                case "--data" -> data = Path.of(args[++i]);
                case "--launch-token" -> token = args[++i];
                case "--no-tls" -> tls = false;
                case "--job-concurrency" -> concurrency = Integer.parseInt(args[++i]);
                case "--agent-approve-above" -> approveAbove = Long.parseLong(args[++i]);
                case "--agent-daily-cap" -> dailyCap = Long.parseLong(args[++i]);
                default -> throw new IllegalArgumentException("unknown argument: " + args[i]);
            }
        }
        Mode m = switch (mode.toLowerCase()) {
            case "standalone" -> Mode.STANDALONE;
            case "managed" -> Mode.MANAGED;
            default -> throw new IllegalArgumentException("--mode must be standalone|managed, got: " + mode);
        };
        if (m == Mode.MANAGED && token.isBlank()) {
            // Without the launch token the managed gate would be loopback-only,
            // which breaks the moment someone exposes the port (§1.2).
            throw new IllegalArgumentException("--mode managed requires --launch-token");
        }
        if (host == null) host = m == Mode.MANAGED ? "127.0.0.1" : "0.0.0.0";
        return new StudioConfig(m, host, port, data.toAbsolutePath().normalize(), token,
                m == Mode.STANDALONE && tls, concurrency, approveAbove, dailyCap);
    }

    private static String env(String key, String fallback) {
        String v = System.getenv("HDSL_STUDIO_" + key);
        return v == null || v.isBlank() ? fallback : v.strip();
    }

    private static String defaultData() {
        return Path.of(System.getProperty("user.home"), ".hdsl-studio").toString();
    }
}
