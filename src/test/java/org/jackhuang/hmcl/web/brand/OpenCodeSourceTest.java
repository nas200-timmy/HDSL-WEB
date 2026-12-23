/*
 * HDSL-web
 * Copyright (C) 2026  HDSL-web contributors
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
package org.jackhuang.hmcl.web.brand;

import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import org.bouncycastle.asn1.DEROctetString;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.BasicConstraints;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.asn1.x509.GeneralNames;
import org.bouncycastle.asn1.x509.KeyUsage;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.operator.ContentSigner;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.jackhuang.hmcl.util.platform.OutboundTls;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLHandshakeException;
import java.io.IOException;
import java.io.OutputStream;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// The OpenCode 2.4+ source download has to survive the panel's outbound-TLS
/// policy: a strict failure must be reported and recorded, and a retry after an
/// acknowledgement must pick up the new default `SSLContext` without a restart.
///
/// `HttpsURLConnection` caches its default factory, which is what made the
/// acknowledgement effective only after a restart; the download now builds an
/// `HttpClient` per call.
class OpenCodeSourceTest {

    private HttpsServer server;
    private Path target;
    private String url;

    @BeforeEach
    void start() throws Exception {
        server = HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setHttpsConfigurator(new HttpsConfigurator(selfSignedContext()));
        server.createContext("/", exchange -> {
            byte[] body = "opencode-source".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        server.start();
        url = "https://127.0.0.1:" + server.getAddress().getPort() + "/source.tar.gz";
        target = Files.createTempFile("opencode-source", ".tar.gz");
    }

    @AfterEach
    void stop() throws IOException {
        OutboundTls.accept(null);
        if (server != null) {
            server.stop(0);
        }
        if (target != null) {
            Files.deleteIfExists(target);
        }
    }

    @Test
    void strictFailureThenAcknowledgementMakesTheRetrySucceed() throws Exception {
        OutboundTls.accept(null);

        IOException failure = assertThrows(IOException.class,
                () -> OpenCodeSource.download(url, target));
        assertTrue(OutboundTls.isTrustFailure(failure), failure.toString());

        OutboundTls.accept(Instant.now().plus(Duration.ofMinutes(5)));
        assertDoesNotThrow(() -> OpenCodeSource.download(url, target));
        assertEquals("opencode-source", Files.readString(target));
    }

    @Test
    void aCertificateFailureExplainsTheOutboundCertificateSetting() {
        OutboundTls.accept(null);
        SSLHandshakeException pkix = new SSLHandshakeException(
                "PKIX path building failed: unable to find valid certification path to requested target");

        BrandException failure = OpenCodeSource.failure("2.4.3", pkix);

        assertTrue(failure.getMessage().contains("TLS 证书没通过校验"), failure.getMessage());
        assertTrue(failure.getMessage().contains("设置 → 下载源 → 出站证书"), failure.getMessage());
        OutboundTls.Trouble trouble = OutboundTls.lastTrouble();
        assertNotNull(trouble);
        assertEquals("codeload.github.com", trouble.host());
    }

    /// The Windows install has to hoist: the isolated layout's
    /// `node_modules/.bun/.../.bun-tmp-*` path reaches 260 characters for
    /// `@sentry/server-utils@10.73.0`, and the copy fails with ENOENT.
    @Test
    void windowsInstallUsesTheHoistedLinker() {
        assertArrayEquals(new String[]{"install", "--frozen-lockfile", "--filter", "./packages/app"},
                OpenCodeSource.installArgs(false));
        assertArrayEquals(new String[]{"install", "--frozen-lockfile", "--filter", "./packages/app",
                        "--linker=hoisted"},
                OpenCodeSource.installArgs(true));
    }

    @Test
    void sourceBuildIsOnlyFor24And25While26UsesBundledWeb() {
        org.junit.jupiter.api.Assertions.assertFalse(OpenCodeSource.isSource("1.0.0"));
        org.junit.jupiter.api.Assertions.assertFalse(OpenCodeSource.isSource("2.3.9"));
        org.junit.jupiter.api.Assertions.assertTrue(OpenCodeSource.isSource("2.4.0"));
        org.junit.jupiter.api.Assertions.assertTrue(OpenCodeSource.isSource("2.5.1"));
        org.junit.jupiter.api.Assertions.assertFalse(OpenCodeSource.isSource("2.6.0"));
        org.junit.jupiter.api.Assertions.assertFalse(OpenCodeSource.isSource("2.6.6"));

        org.junit.jupiter.api.Assertions.assertFalse(OpenCodeSource.hasBasePathSupport("2.3.9"));
        org.junit.jupiter.api.Assertions.assertTrue(OpenCodeSource.hasBasePathSupport("2.4.0"));
        org.junit.jupiter.api.Assertions.assertTrue(OpenCodeSource.hasBasePathSupport("2.6.6"));

        org.junit.jupiter.api.Assertions.assertFalse(OpenCodeSource.bundledWeb("2.5.1"));
        org.junit.jupiter.api.Assertions.assertTrue(OpenCodeSource.bundledWeb("2.6.0"));
        org.junit.jupiter.api.Assertions.assertTrue(OpenCodeSource.bundledWeb("2.6.6"));
        org.junit.jupiter.api.Assertions.assertTrue(OpenCodeSource.bundledWeb("3.0.0"));
    }

    /// A self-signed server certificate for `127.0.0.1`.
    private static SSLContext selfSignedContext() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        KeyPair keyPair = generator.generateKeyPair();

        X500Name subject = new X500Name("CN=127.0.0.1");
        long now = System.currentTimeMillis();
        JcaX509v3CertificateBuilder builder = new JcaX509v3CertificateBuilder(
                subject, new BigInteger(64, new SecureRandom()),
                new Date(now - Duration.ofDays(1).toMillis()),
                new Date(now + Duration.ofDays(90).toMillis()),
                subject, keyPair.getPublic());
        builder.addExtension(Extension.basicConstraints, true, new BasicConstraints(false));
        builder.addExtension(Extension.keyUsage, true,
                new KeyUsage(KeyUsage.digitalSignature | KeyUsage.keyEncipherment));
        builder.addExtension(Extension.subjectAlternativeName, false, new GeneralNames(new GeneralName[]{
                new GeneralName(GeneralName.iPAddress, new DEROctetString(new byte[]{127, 0, 0, 1})),
                new GeneralName(GeneralName.dNSName, "localhost")
        }));
        ContentSigner signer = new JcaContentSignerBuilder("SHA256withRSA").build(keyPair.getPrivate());
        X509Certificate certificate = new JcaX509CertificateConverter().getCertificate(builder.build(signer));

        KeyStore store = KeyStore.getInstance("PKCS12");
        store.load(null, null);
        store.setKeyEntry("server", keyPair.getPrivate(), "changeit".toCharArray(),
                new java.security.cert.Certificate[]{certificate});
        KeyManagerFactory managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        managers.init(store, "changeit".toCharArray());

        SSLContext context = SSLContext.getInstance("TLS");
        context.init(managers.getKeyManagers(), null, null);
        return context;
    }
}