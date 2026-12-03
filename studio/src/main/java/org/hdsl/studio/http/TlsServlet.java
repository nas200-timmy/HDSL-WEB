package org.hdsl.studio.http;

import com.google.gson.JsonObject;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.io.StringReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.bouncycastle.asn1.pkcs.PrivateKeyInfo;
import org.bouncycastle.cert.X509CertificateHolder;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.openssl.PEMKeyPair;
import org.bouncycastle.openssl.PEMParser;
import org.bouncycastle.openssl.jcajce.JcaPEMKeyConverter;
import org.hdsl.studio.DeploymentContext.TlsConfig;
import org.hdsl.studio.config.StudioConfig;
import org.hdsl.studio.server.Json;
import org.hdsl.studio.tls.SelfSigned;
import org.hdsl.studio.util.Hashes;

/**
 * GET  /api/settings/tls           — 当前证书（主体/签发者/有效期/SHA-256 指纹）。
 * POST /api/settings/tls/regenerate — 重新生成自签名证书（独立部署 + --tls）。
 * POST /api/settings/tls/upload     — 上传 PEM（证书 + 私钥）替换。
 *
 * 改证书要重启实例才生效（Jetty 只在启动时读 keystore），响应里带
 * restartRequired=true 让前端说清楚。managed 模式下 TLS 由面板终止，
 * 这里只报告现状。
 */
public final class TlsServlet extends HttpServlet {

    private final StudioConfig config;
    private final TlsConfig tls;

    public TlsServlet(StudioConfig config, TlsConfig tls) {
        this.config = config;
        this.tls = tls;
    }

    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse res) throws IOException {
        JsonObject o = new JsonObject();
        o.addProperty("mode", config.mode().name());
        if (tls == null) {
            o.addProperty("enabled", false);
            Json.ok(res, o);
            return;
        }
        try {
            String path = req.getPathInfo() == null ? "" : req.getPathInfo();
            if ("/certs".equals(path)) {
                JsonObject out = new JsonObject();
                out.add("certs", listCerts(tls));
                Json.ok(res, out);
                return;
            }
            describe(tls, o, false);
            Json.ok(res, o);
        } catch (Exception e) {
            Json.error(res, 500, "internal", "读取证书失败：" + e.getMessage());
        }
    }

    @Override
    protected void doPost(HttpServletRequest req, HttpServletResponse res) throws IOException {
        if (tls == null) {
            Json.error(res, 403, "invalid_params", "只有独立部署（--tls）才有本机证书");
            return;
        }
        String action = req.getPathInfo() == null ? "" : req.getPathInfo();
        try {
            switch (action) {
                case "/regenerate" -> {
                    Path dir = config.data().resolve("tls");
                    Files.deleteIfExists(dir.resolve("studio.p12"));
                    Files.deleteIfExists(dir.resolve("store.pass"));
                    TlsConfig fresh = SelfSigned.ensure(config.data());
                    JsonObject o = new JsonObject();
                    describe(fresh, o, true);
                    Json.ok(res, o);
                }
                case "/upload" -> upload(req, res, tls);
                case "/upload-keystore" -> uploadKeystore(req, res, tls);
                case "/certs/activate" -> {
                    String id = Json.body(req).get("id").getAsString();
                    Path src = certsDir().resolve(id + ".p12");
                    if (!Files.isRegularFile(src)) {
                        Json.error(res, 404, "invalid_params", "证书不存在");
                        return;
                    }
                    Files.copy(src, tls.keyStore(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    JsonObject out = new JsonObject();
                    describe(tls, out, true);
                    Json.ok(res, out);
                }
                case "/certs/delete" -> {
                    String id = Json.body(req).get("id").getAsString();
                    JsonObject active = new JsonObject();
                    describe(tls, active, false);
                    if (active.get("sha256").getAsString().startsWith(id)) {
                        Json.error(res, 400, "invalid_params", "当前使用的证书不能删除");
                        return;
                    }
                    Files.deleteIfExists(certsDir().resolve(id + ".p12"));
                    Json.ok(res, new JsonObject());
                }
                default -> Json.error(res, 404, "invalid_params", "未知接口");
            }
        } catch (Exception e) {
            Json.error(res, 400, "invalid_params", "证书处理失败：" + e.getMessage());
        }
    }

    private void upload(HttpServletRequest req, HttpServletResponse res, TlsConfig tls)
            throws Exception {
        JsonObject body = Json.body(req);
        String certPem = body.has("certPem") ? body.get("certPem").getAsString() : "";
        String keyPem = body.has("keyPem") ? body.get("keyPem").getAsString() : "";
        if (certPem.isBlank() || keyPem.isBlank()) {
            Json.error(res, 400, "invalid_params", "证书与私钥都要填");
            return;
        }

        List<X509Certificate> chain = new ArrayList<>();
        JcaX509CertificateConverter certConverter = new JcaX509CertificateConverter();
        try (PEMParser parser = new PEMParser(new StringReader(certPem))) {
            Object obj;
            while ((obj = parser.readObject()) != null) {
                if (obj instanceof X509CertificateHolder holder) {
                    chain.add(certConverter.getCertificate(holder));
                }
            }
        }
        if (chain.isEmpty()) {
            Json.error(res, 400, "invalid_params", "没解析到证书");
            return;
        }

        PrivateKey key;
        JcaPEMKeyConverter keyConverter = new JcaPEMKeyConverter();
        try (PEMParser parser = new PEMParser(new StringReader(keyPem))) {
            Object obj = parser.readObject();
            if (obj instanceof PEMKeyPair pair) {
                key = keyConverter.getKeyPair(pair).getPrivate();
            } else if (obj instanceof PrivateKeyInfo info) {
                key = keyConverter.getPrivateKey(info);
            } else {
                Json.error(res, 400, "invalid_params", "没解析到私钥（支持 PKCS#8 / RSA/EC PEM）");
                return;
            }
        }

        // 私钥与证书必须是一对：签一段随机字节再用证书公钥验签。
        if (!matches(chain.get(0), key)) {
            Json.error(res, 400, "invalid_params", "私钥与证书不匹配");
            return;
        }

        KeyStore ks = KeyStore.getInstance("PKCS12");
        ks.load(null, null);
        ks.setKeyEntry("studio", key, tls.keyStorePassword().toCharArray(),
                chain.toArray(new X509Certificate[0]));
        try (var out = Files.newOutputStream(tls.keyStore())) {
            ks.store(out, tls.keyStorePassword().toCharArray());
        }
        tls.keyStore().toFile().setReadable(false, false);
        tls.keyStore().toFile().setReadable(true, true);
        archive(tls);

        JsonObject o = new JsonObject();
        describe(tls, o, true);
        Json.ok(res, o);
    }

    private static boolean matches(X509Certificate cert, PrivateKey key) {
        try {
            byte[] probe = Hashes.sha256Hex("hdsl-studio-tls".getBytes()).getBytes();
            Signature signer = Signature.getInstance(key.getAlgorithm().contains("EC")
                    ? "SHA256withECDSA" : "SHA256withRSA");
            signer.initSign(key);
            signer.update(probe);
            byte[] sig = signer.sign();
            Signature verifier = Signature.getInstance(signer.getAlgorithm());
            verifier.initVerify(cert.getPublicKey());
            verifier.update(probe);
            return verifier.verify(sig);
        } catch (Exception e) {
            return false;
        }
    }

    private Path certsDir() {
        return config.data().resolve("certs");
    }

    /** 把当前 keystore 归档到 certs/<sha16>.p12，供列表与切换。 */
    private void archive(TlsConfig tls) throws Exception {
        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (var in = Files.newInputStream(tls.keyStore())) {
            ks.load(in, tls.keyStorePassword().toCharArray());
        }
        X509Certificate cert = (X509Certificate) ks.getCertificate("studio");
        if (cert == null) return;
        Files.createDirectories(certsDir());
        String id = Hashes.sha256Hex(cert.getEncoded()).substring(0, 16);
        Files.copy(tls.keyStore(), certsDir().resolve(id + ".p12"),
                java.nio.file.StandardCopyOption.REPLACE_EXISTING);
    }

    private com.google.gson.JsonArray listCerts(TlsConfig tls) throws Exception {
        com.google.gson.JsonArray out = new com.google.gson.JsonArray();
        KeyStore activeStore = KeyStore.getInstance("PKCS12");
        try (var in = Files.newInputStream(tls.keyStore())) {
            activeStore.load(in, tls.keyStorePassword().toCharArray());
        }
        X509Certificate active = (X509Certificate) activeStore.getCertificate("studio");
        String activeSha = active == null ? "" : Hashes.sha256Hex(active.getEncoded());
        if (!Files.isDirectory(certsDir())) return out;
        try (var files = Files.list(certsDir())) {
            for (Path file : files.toList()) {
                if (!file.toString().endsWith(".p12")) continue;
                try {
                    KeyStore ks = KeyStore.getInstance("PKCS12");
                    try (var in = Files.newInputStream(file)) {
                        ks.load(in, tls.keyStorePassword().toCharArray());
                    }
                    X509Certificate cert = (X509Certificate) ks.getCertificate("studio");
                    if (cert == null) continue;
                    String sha = Hashes.sha256Hex(cert.getEncoded());
                    JsonObject o = new JsonObject();
                    o.addProperty("id", file.getFileName().toString().replace(".p12", ""));
                    o.addProperty("subject", cert.getSubjectX500Principal().getName());
                    o.addProperty("issuer", cert.getIssuerX500Principal().getName());
                    o.addProperty("notAfter",
                            Instant.ofEpochMilli(cert.getNotAfter().getTime()).toString());
                    o.addProperty("daysLeft",
                            (cert.getNotAfter().getTime() - System.currentTimeMillis()) / 86_400_000L);
                    o.addProperty("sha256", sha);
                    o.addProperty("active", sha.equals(activeSha));
                    out.add(o);
                } catch (Exception ignored) {
                }
            }
        }
        return out;
    }

    private void uploadKeystore(HttpServletRequest req, HttpServletResponse res, TlsConfig tls)
            throws Exception {
        jakarta.servlet.http.Part part = req.getPart("file");
        String password = req.getParameter("password");
        if (part == null || part.getSize() == 0) {
            Json.error(res, 400, "invalid_params", "没有文件");
            return;
        }
        if (part.getSize() > 4L * 1024 * 1024) {
            Json.error(res, 400, "invalid_params", "keystore 不能超过 4 MB");
            return;
        }
        byte[] bytes;
        try (var in = part.getInputStream()) {
            bytes = in.readAllBytes();
        }
        char[] pass = password == null ? new char[0] : password.toCharArray();
        KeyStore src = null;
        for (String type : new String[]{"PKCS12", "JKS"}) {
            try {
                KeyStore ks = KeyStore.getInstance(type);
                try (var in = new java.io.ByteArrayInputStream(bytes)) {
                    ks.load(in, pass);
                }
                src = ks;
                break;
            } catch (Exception ignored) {
            }
        }
        if (src == null) {
            Json.error(res, 400, "invalid_params", "keystore 打不开（类型或密码不对）");
            return;
        }
        String alias = null;
        var aliases = src.aliases();
        while (aliases.hasMoreElements()) {
            String a = aliases.nextElement();
            if (src.isKeyEntry(a)) {
                alias = a;
                break;
            }
        }
        if (alias == null) {
            Json.error(res, 400, "invalid_params", "keystore 里没有私钥条目");
            return;
        }
        PrivateKey key = (PrivateKey) src.getKey(alias, pass);
        java.security.cert.Certificate[] chain = src.getCertificateChain(alias);
        if (key == null || chain == null || chain.length == 0) {
            Json.error(res, 400, "invalid_params", "keystore 条目不完整");
            return;
        }
        KeyStore out = KeyStore.getInstance("PKCS12");
        out.load(null, null);
        out.setKeyEntry("studio", key, tls.keyStorePassword().toCharArray(), chain);
        try (var os = Files.newOutputStream(tls.keyStore())) {
            out.store(os, tls.keyStorePassword().toCharArray());
        }
        archive(tls);
        JsonObject o = new JsonObject();
        describe(tls, o, true);
        Json.ok(res, o);
    }

    private static void describe(TlsConfig tls, JsonObject o, boolean restartRequired)
            throws Exception {
        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (var in = Files.newInputStream(tls.keyStore())) {
            ks.load(in, tls.keyStorePassword().toCharArray());
        }
        X509Certificate cert = (X509Certificate) ks.getCertificate("studio");
        if (cert == null) {
            // 自定义上传可能用了别的别名；取第一个带私钥的条目。
            var aliases = ks.aliases();
            while (aliases.hasMoreElements() && cert == null) {
                String alias = aliases.nextElement();
                if (ks.isKeyEntry(alias)) cert = (X509Certificate) ks.getCertificate(alias);
            }
        }
        if (cert == null) throw new IllegalStateException("keystore 里没有证书");

        String subject = cert.getSubjectX500Principal().getName();
        String issuer = cert.getIssuerX500Principal().getName();
        o.addProperty("enabled", true);
        o.addProperty("selfSigned", subject.equals(issuer));
        o.addProperty("subject", subject);
        o.addProperty("issuer", issuer);
        o.addProperty("notBefore", Instant.ofEpochMilli(cert.getNotBefore().getTime()).toString());
        o.addProperty("notAfter", Instant.ofEpochMilli(cert.getNotAfter().getTime()).toString());
        o.addProperty("sha256", Hashes.sha256Hex(cert.getEncoded()));
        o.addProperty("keyStore", tls.keyStore().toString());
        o.addProperty("restartRequired", restartRequired);
        com.google.gson.JsonArray san = new com.google.gson.JsonArray();
        try {
            var names = cert.getSubjectAlternativeNames();
            if (names != null) {
                for (var name : names) {
                    Object type = name.get(0);
                    Object value = name.get(1);
                    san.add(("2".equals(String.valueOf(type)) ? "DNS:" : "IP:") + value);
                }
            }
        } catch (Exception ignored) {
        }
        o.add("san", san);
        o.addProperty("daysLeft",
                (cert.getNotAfter().getTime() - System.currentTimeMillis()) / 86_400_000L);
    }
}
