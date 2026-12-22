/*
 * HDSL
 * Copyright (C) 2026  HDSL contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */
package org.jackhuang.hmcl.dsh;

import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.errors.UnsupportedCredentialItem;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.Ref;
import org.eclipse.jgit.patch.Patch;
import org.eclipse.jgit.patch.PatchApplier;
import org.eclipse.jgit.storage.file.FileRepositoryBuilder;
import org.eclipse.jgit.transport.CredentialItem;
import org.eclipse.jgit.transport.CredentialsProvider;
import org.eclipse.jgit.transport.Transport;
import org.eclipse.jgit.transport.TransportHttp;
import org.eclipse.jgit.transport.URIish;
import org.eclipse.jgit.transport.http.JDKHttpConnectionFactory;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;

/// In-process git operations that do not require a `git` executable on the host.
///
/// Two callers used to shell out to `git`:
///
/// - the Octop source install ran `git apply --whitespace=nowarn` on a zip
///   extraction that has no `.git` directory;
/// - [DshPackForge] ran `git ls-remote` to pin a branch to a commit.
///
/// Both now run inside the JVM through JGit (core only, no SSH/MINA). Patch
/// application uses a throw-away `.git` directory beside the target so JGit's
/// object inserter has somewhere to write without polluting the source tree.
@NotNullByDefault
public final class GitService {

    private GitService() {
    }

    /// A ref advertised by `ls-remote`.
    public record RemoteRef(String name, String commit) {
    }

    /// Applies a unified diff to `workTree`, which need not be a git repository.
    ///
    /// Unlike `git apply`, JGit checks hunk context strictly; any unapplied hunk
    /// is reported as an error rather than silently dropped.
    ///
    /// @param workTree  the source tree to patch
    /// @param patchFile the unified diff
    /// @throws IOException when the patch cannot be parsed or applied cleanly
    public static void applyPatch(Path workTree, Path patchFile) throws IOException {
        if (!Files.isDirectory(workTree)) {
            throw new IOException("git apply: work tree is not a directory: " + workTree);
        }
        Path scratch = Files.createTempDirectory("hdsl-jgit-");
        try (org.eclipse.jgit.lib.Repository repository = new FileRepositoryBuilder()
                .setGitDir(scratch.resolve(".git").toFile())
                .setWorkTree(workTree.toFile())
                .build()) {
            repository.create(true);
            Patch patch = new Patch();
            try (InputStream in = Files.newInputStream(patchFile)) {
                patch.parse(in);
            }
            if (!patch.getErrors().isEmpty()) {
                throw new IOException("git apply: invalid patch " + patchFile.getFileName()
                        + ": " + patch.getErrors().get(0));
            }
            PatchApplier.Result result = new PatchApplier(repository).applyPatch(patch);
            if (!result.getErrors().isEmpty()) {
                StringBuilder detail = new StringBuilder();
                for (PatchApplier.Result.Error error : result.getErrors()) {
                    if (detail.length() > 0) {
                        detail.append("; ");
                    }
                    detail.append(error);
                    if (detail.length() > 1000) {
                        break;
                    }
                }
                throw new IOException("git apply failed: " + detail);
            }
        } finally {
            BootstrapRuntimeManager.deleteTree(scratch);
        }
    }

    /// Lists the refs advertised by a remote without prompting for credentials.
    ///
    /// @param remote an https URL (or a local path/URL in tests)
    /// @return the advertised refs
    /// @throws IOException when the remote cannot be reached or read
    public static List<RemoteRef> lsRemote(String remote) throws IOException {
        try {
            Collection<Ref> refs = Git.lsRemoteRepository()
                    .setRemote(remote)
                    .setTimeout(30)
                    .setCredentialsProvider(NON_INTERACTIVE)
                    .setTransportConfigCallback(GitService::configureTransport)
                    .call();
            List<RemoteRef> result = new ArrayList<>();
            for (Ref ref : refs) {
                ObjectId id = ref.getObjectId();
                if (id != null) {
                    result.add(new RemoteRef(ref.getName(), id.getName()));
                }
            }
            return result;
        } catch (org.eclipse.jgit.api.errors.GitAPIException e) {
            throw new IOException("git ls-remote failed for " + remote + ": " + e.getMessage(), e);
        }
    }

    /// Resolves a remote's default branch (`HEAD`) to a commit hash.
    ///
    /// @param remote the repository URL
    /// @return the 40-character commit hash
    /// @throws IOException when the remote has no `HEAD` or no refs at all
    public static String resolveHead(String remote) throws IOException {
        List<RemoteRef> refs = lsRemote(remote);
        for (RemoteRef ref : refs) {
            if ("HEAD".equals(ref.name()) && ref.commit().length() >= 40) {
                return ref.commit();
            }
        }
        for (RemoteRef ref : refs) {
            if (!ref.name().endsWith("^{}") && ref.commit().length() >= 40) {
                return ref.commit();
            }
        }
        throw new IOException("No branch or tag was found at " + remote);
    }

    private static void configureTransport(Transport transport) {
        if (!(transport instanceof TransportHttp http)) {
            return;
        }
        TrustManager[] trust = trustManagers();
        if (trust == null) {
            return;
        }
        http.setHttpConnectionFactory(new JDKHttpConnectionFactory() {
            @Override
            public org.eclipse.jgit.transport.http.HttpConnection create(URL url)
                    throws IOException {
                return configure(super.create(url));
            }

            @Override
            public org.eclipse.jgit.transport.http.HttpConnection create(URL url,
                    java.net.Proxy proxy) throws IOException {
                return configure(super.create(url, proxy));
            }

            private org.eclipse.jgit.transport.http.HttpConnection configure(
                    org.eclipse.jgit.transport.http.HttpConnection connection) throws IOException {
                try {
                    connection.configure(null, trust, new SecureRandom());
                } catch (GeneralSecurityException e) {
                    throw new IOException("Could not configure TLS for git", e);
                }
                return connection;
            }
        });
    }

    /// The panel's pinned CA bundle as trust managers, or `null` for the JVM default.
    private static @Nullable TrustManager[] trustManagers() {
        BootstrapRuntimeManager.CaInstalled ca = BootstrapRuntimeManager.currentCaBundle();
        if (ca == null) {
            return null;
        }
        try (InputStream in = Files.newInputStream(ca.file())) {
            CertificateFactory factory = CertificateFactory.getInstance("X.509");
            KeyStore store = KeyStore.getInstance(KeyStore.getDefaultType());
            store.load(null, null);
            int index = 0;
            for (var certificate : factory.generateCertificates(in)) {
                if (certificate instanceof X509Certificate x509) {
                    store.setCertificateEntry("ca-" + (index++), x509);
                }
            }
            if (index == 0) {
                return null;
            }
            TrustManagerFactory managers = TrustManagerFactory.getInstance(
                    TrustManagerFactory.getDefaultAlgorithm());
            managers.init(store);
            return managers.getTrustManagers();
        } catch (IOException | GeneralSecurityException e) {
            return null;
        }
    }

    private static final CredentialsProvider NON_INTERACTIVE = new CredentialsProvider() {
        @Override
        public boolean isInteractive() {
            return false;
        }

        @Override
        public boolean supports(CredentialItem... items) {
            return false;
        }

        @Override
        public boolean get(URIish uri, CredentialItem... items)
                throws UnsupportedCredentialItem {
            return false;
        }
    };
}
