package org.hdsl.studio.tls;

import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.util.Date;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.BasicConstraints;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.asn1.x509.GeneralNames;
import org.bouncycastle.asn1.x509.KeyUsage;
import org.bouncycastle.cert.X509v3CertificateBuilder;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.operator.ContentSigner;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.hdsl.studio.DeploymentContext.TlsConfig;
import org.hdsl.studio.util.Hashes;

/**
 * Self-signed TLS for the standalone deployment form (docs/studio.md §1):
 * generated on first boot into <data>/tls, the SHA-256 fingerprint is printed
 * to the console so the operator can verify the browser warning out of band.
 */
public final class SelfSigned {

    private SelfSigned() {}

    public static TlsConfig ensure(Path dataRoot) throws Exception {
        Path dir = dataRoot.resolve("tls");
        Files.createDirectories(dir);
        Path store = dir.resolve("studio.p12");
        Path passFile = dir.resolve("store.pass");
        String password;
        if (Files.exists(passFile)) {
            password = Files.readString(passFile).strip();
        } else {
            password = Hashes.randomToken();
            Files.writeString(passFile, password);
            passFile.toFile().setReadable(false, false);
            passFile.toFile().setReadable(true, true);
        }
        if (!Files.exists(store)) {
            generate(store, password);
            printFingerprint(store, password);
        }
        return new TlsConfig(store, password);
    }

    private static void generate(Path store, String password) throws Exception {
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("EC");
        kpg.initialize(256, new SecureRandom());
        KeyPair kp = kpg.generateKeyPair();

        long now = System.currentTimeMillis();
        X500Name name = new X500Name("CN=HDSL Studio (self-signed)");
        X509v3CertificateBuilder builder = new JcaX509v3CertificateBuilder(
                name,
                new BigInteger(160, new SecureRandom()),
                new Date(now - 60_000),
                new Date(now + 825L * 24 * 3600 * 1000),
                name,
                kp.getPublic());
        builder.addExtension(Extension.basicConstraints, true, new BasicConstraints(false));
        builder.addExtension(Extension.keyUsage, true,
                new KeyUsage(KeyUsage.digitalSignature | KeyUsage.keyEncipherment));
        builder.addExtension(Extension.subjectAlternativeName, false, new GeneralNames(
                new GeneralName[]{
                        new GeneralName(GeneralName.dNSName, "localhost"),
                        new GeneralName(GeneralName.iPAddress, "127.0.0.1"),
                        new GeneralName(GeneralName.iPAddress, "::1"),
                }));
        ContentSigner signer = new JcaContentSignerBuilder("SHA256withECDSA").build(kp.getPrivate());
        X509Certificate cert = new JcaX509CertificateConverter().getCertificate(builder.build(signer));

        KeyStore ks = KeyStore.getInstance("PKCS12");
        ks.load(null, null);
        ks.setKeyEntry("studio", kp.getPrivate(), password.toCharArray(),
                new java.security.cert.Certificate[]{cert});
        try (var out = Files.newOutputStream(store)) {
            ks.store(out, password.toCharArray());
        }
        store.toFile().setReadable(false, false);
        store.toFile().setReadable(true, true);
    }

    private static void printFingerprint(Path store, String password) throws Exception {
        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (var in = Files.newInputStream(store)) {
            ks.load(in, password.toCharArray());
        }
        X509Certificate cert = (X509Certificate) ks.getCertificate("studio");
        String fp = Hashes.sha256Hex(cert.getEncoded());
        System.out.println("[studio] generated self-signed certificate " + store);
        System.out.println("[studio] SHA-256 fingerprint: " + fp);
        System.out.println("[studio] the browser will warn once; verify this fingerprint before trusting it");
    }
}
