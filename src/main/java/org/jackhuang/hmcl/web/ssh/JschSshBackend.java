/*
 * HDSL-web — pure-Java outbound SSH client backend (mwiede JSch).
 */
package org.jackhuang.hmcl.web.ssh;

import com.jcraft.jsch.ChannelShell;
import com.jcraft.jsch.JSch;
import com.jcraft.jsch.Session;

import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

/// Default pure-Java SSH backend. Outbound-only: never opens any listening port.
/// Private keys are read into memory and loaded via addIdentity(name, bytes, pub, passphrase),
/// so user-supplied 0775 permissions on the key file never block JSch and no plaintext
/// private key is ever written to a temporary file on disk.
public final class JschSshBackend implements SshBackend {

    private final Path knownHostsFile;

    public JschSshBackend(Path dataDir) {
        this.knownHostsFile = dataDir.resolve("ssh").resolve("known_hosts");
    }

    @Override public String id() { return "java"; }

    @Override public Connection connect(Credentials creds, int timeoutMillis) throws Exception {
        if (creds.host() == null || creds.host().isBlank()) throw new IllegalArgumentException("缺少 SSH 主机地址");
        if (creds.username() == null || creds.username().isBlank()) throw new IllegalArgumentException("缺少 SSH 用户名");
        JSch jsch = new JSch();
        Files.createDirectories(knownHostsFile.getParent());
        if (!Files.exists(knownHostsFile)) Files.createFile(knownHostsFile);
        jsch.setKnownHosts(knownHostsFile.toString());

        if ("publickey".equals(creds.authType())) {
            if (creds.keyPath() == null || creds.keyPath().isBlank()) {
                throw new IllegalArgumentException("选择了私钥登录但未提供私钥文件");
            }
            byte[] keyBytes = Files.readAllBytes(Path.of(creds.keyPath()));
            byte[] pass = creds.passphrase() != null && !creds.passphrase().isEmpty()
                    ? creds.passphrase().getBytes(StandardCharsets.UTF_8) : null;
            jsch.addIdentity("hdsl-agent-key-" + System.nanoTime(), keyBytes, null, pass);
        }

        Session session = jsch.getSession(creds.username(), creds.host(), creds.port() > 0 ? creds.port() : 22);
        if ("publickey".equals(creds.authType())) {
            session.setConfig("PreferredAuthentications", "publickey");
        } else {
            session.setPassword(creds.password() == null ? "" : creds.password());
            session.setConfig("PreferredAuthentications", "password,keyboard-interactive");
        }
        // Outbound-only, no agent forwarding, no X11 / port forwarding.
        session.setConfig("ForwardAgent", "no");
        session.setConfig("ForwardX11", "no");
        // Host key: strict when already known, auto-trust on first contact (TOFU) and record it.
        session.setConfig("StrictHostKeyChecking", "ask");
        session.setUserInfo(new com.jcraft.jsch.UserInfo() {
            @Override public String getPassphrase() { return null; }
            @Override public String getPassword() { return null; }
            @Override public boolean promptPassword(String message) { return false; }
            @Override public boolean promptPassphrase(String message) { return false; }
            @Override public boolean promptYesNo(String message) { return true; } // TOFU on first key
            @Override public void showMessage(String message) { }
        });
        try {
            session.connect(timeoutMillis);
            session.setServerAliveInterval(15000);
            session.setServerAliveCountMax(3);
            ChannelShell shell = (ChannelShell) session.openChannel("shell");
            shell.setPtyType("xterm");
            shell.setPtySize(200, 50, 0, 0);
            shell.connect(timeoutMillis);
            InputStream in = shell.getInputStream();
            OutputStream out = shell.getOutputStream();
            return new JschConnection(session, shell, in, out);
        } catch (Exception e) {
            session.disconnect();
            throw e;
        }
    }

    private record JschConnection(Session session, ChannelShell channel, InputStream in, OutputStream out) implements Connection {
        @Override public InputStream input() { return in; }
        @Override public OutputStream output() { return out; }
        @Override public boolean isAlive() { return session.isConnected() && channel.isConnected(); }
        @Override public void close() {
            try { channel.disconnect(); } catch (Exception ignored) { }
            try { session.disconnect(); } catch (Exception ignored) { }
        }
    }
}
