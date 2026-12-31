/*
 * HDSL-web — system OpenSSH backend (persistent local subprocess).
 */
package org.jackhuang.hmcl.web.ssh;

import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/// Optional `system` backend: runs the host's OpenSSH client in a persistent child
/// process so stdin/stdout stay connected across commands. No SSH server is started.
/// For encrypted private keys, writes an askpass helper in a private temp dir and sets
/// permissions 0600 on a temporary copy of the key (the user's original file is never
/// modified or deleted).
public final class SystemSshBackend implements SshBackend {

    private final Path dataDir;

    public SystemSshBackend(Path dataDir) {
        this.dataDir = dataDir;
    }

    @Override public String id() { return "system"; }

    @Override public Connection connect(Credentials creds, int timeoutMillis) throws Exception {
        String ssh = findSsh();
        Path workRoot = dataDir.resolve("ssh").resolve("tmp");
        Files.createDirectories(workRoot);
        Path work = Files.createTempDirectory(workRoot, "sys-");
        List<String> argv = new ArrayList<>();
        String passSecret = "password".equals(creds.authType()) ? creds.password() : creds.passphrase();
        boolean useAskpass = passSecret != null && !passSecret.isEmpty();
        argv.add(ssh);
        // BatchMode=yes disables SSH_ASKPASS in OpenSSH. So only enable BatchMode when
        // no secret needs to be fed through askpass (e.g. unencrypted key); otherwise
        // OpenSSH could never unlock an encrypted private key or supply a password.
        argv.add("-o"); argv.add("BatchMode=" + (useAskpass ? "no" : "yes"));
        argv.add("-o"); argv.add("NumberOfPasswordPrompts=1");
        argv.add("-o"); argv.add("StrictHostKeyChecking=accept-new");
        argv.add("-o"); argv.add("UserKnownHostsFile=" + dataDir.resolve("ssh").resolve("known_hosts"));
        argv.add("-o"); argv.add("ServerAliveInterval=15");
        argv.add("-o"); argv.add("ConnectTimeout=" + Math.max(5, timeoutMillis / 1000));
        argv.add("-p"); argv.add(String.valueOf(creds.port() > 0 ? creds.port() : 22));

        Path keyCopy = null;
        Path askpass = null;
        if ("publickey".equals(creds.authType())) {
            Path orig = Path.of(creds.keyPath());
            keyCopy = work.resolve("key");
            Files.copy(orig, keyCopy);
            try {
                Files.setPosixFilePermissions(keyCopy, PosixFilePermissions.fromString("rw-------"));
            } catch (Exception ignored) {}
            argv.add("-i"); argv.add(keyCopy.toString());
            argv.add("-o"); argv.add("IdentitiesOnly=yes");
        }

        if (useAskpass) {
            askpass = work.resolve("askpass.sh");
            Files.writeString(askpass, "#!/bin/sh\nprintf '%s\\n' '" + passSecret.replace("'", "'\\''") + "'\n");
            try { Files.setPosixFilePermissions(askpass, PosixFilePermissions.fromString("rwx------")); } catch (Exception ignored) {}
        }

        argv.add(creds.username() + "@" + creds.host());
        // Force a PTY with -tt and plain /bin/sh-compatible command wrapper via stdin.
        argv.add(1, "-tt");

        ProcessBuilder pb = new ProcessBuilder(argv);
        pb.redirectErrorStream(true);
        Map<String, String> env = pb.environment();
        if (askpass != null) {
            env.put("SSH_ASKPASS", askpass.toString());
            env.put("SSH_ASKPASS_REQUIRE", "force");
            env.put("DISPLAY", ":0");
        }
        Process process = pb.start();
        Path finalWork = work;
        return new Connection() {
            private volatile boolean closed;
            @Override public InputStream input() { return process.getInputStream(); }
            @Override public OutputStream output() { return process.getOutputStream(); }
            @Override public boolean isAlive() { return !closed && process.isAlive(); }
            @Override public void close() {
                closed = true;
                try { process.destroy(); } catch (Exception ignored) {}
                try { Thread.sleep(200); if (process.isAlive()) process.destroyForcibly(); } catch (Exception ignored) {}
                try (var stream = Files.list(finalWork)) {
                    for (Path p : stream.toList()) Files.deleteIfExists(p);
                } catch (Exception ignored) {}
                try { Files.deleteIfExists(finalWork); } catch (Exception ignored) {}
            }
        };
    }

    private static String findSsh() {
        for (String c : List.of("/usr/bin/ssh", "/usr/local/bin/ssh", "/bin/ssh")) {
            if (Files.isExecutable(Path.of(c))) return c;
        }
        return "ssh";
    }
}
