package org.hdsl.studio;

import java.nio.file.Path;
import org.jetbrains.annotations.Nullable;

/**
 * Where and how this Studio process is deployed. The two forms share one jar
 * (docs/studio.md §1): STANDALONE owns its TLS and login gate; MANAGED runs
 * behind the HDSL-web panel on loopback with a launch token.
 */
public interface DeploymentContext {

    enum Mode { STANDALONE, MANAGED }

    Mode mode();

    AuthGate auth();

    /** STANDALONE: --data; MANAGED: the instance directory the panel hands over. */
    Path dataRoot();

    /** STANDALONE only; null when managed (the panel terminates TLS in front). */
    @Nullable TlsConfig tls();

    /** Audit and log line prefix. */
    String instanceId();

    record TlsConfig(Path keyStore, String keyStorePassword) {}
}
