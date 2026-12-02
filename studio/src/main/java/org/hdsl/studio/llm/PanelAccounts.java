package org.hdsl.studio.llm;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.net.URLConnection;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.List;

/**
 * 从面板取账户（账户继承）。
 *
 * <p>面板在启动 Studio 时通过环境变量给出 loopback 地址与实例 id，启动令牌仍在
 * 命令行里。Studio 启动时用这三个值向面板的内部端点要账户；key 只在内存里，
 * 不落盘、不进日志。
 *
 * <p>面板可能只有 HTTPS 连接器，而 loopback 的 IP 不在证书 SAN 里，所以这一次
 * 内部请求不校验证书——对端是同一容器里的面板，且请求本身带启动令牌。
 */
public final class PanelAccounts {

    /** 面板给出的一个模型 + 能力（形状与面板聊天 ModelPicker 的 ChatModelInfo 一致）。 */
    public record ModelInfo(String id, JsonObject capabilities) {}

    /** 一条面板账户。`id` 已加 `panel:` 前缀，避免与本地 profile 撞名。 */
    public record Account(String id, String vendor, String label, String baseUrl, String model,
                          String apiKey, List<ModelInfo> models) {}

    /// 面板交接里的运行中 ComfyUI 实例（带 loopback 端口）。CLI 代打已移除，
    /// 老面板即使还下发 kind=agent 的条目，Studio 也只会拿它做兼容解析、不会绑定。
    public record Peer(String kind, String brand, String instanceId, String name, int port) {}

    private PanelAccounts() {
    }

    public static List<Account> fetch(String panelBaseUrl, String instanceId, String launchToken)
            throws Exception {
        return parseAccounts(getJson(panelBaseUrl, instanceId, launchToken, "/accounts").toString());
    }

    public static List<Account> parseAccounts(String json) throws Exception {
        JsonObject root = JsonParser.parseString(json).getAsJsonObject();
        JsonArray array = root.has("accounts") ? root.getAsJsonArray("accounts") : new JsonArray();
        List<Account> out = new ArrayList<>();
        for (var element : array) {
            JsonObject item = element.getAsJsonObject();
            String id = text(item, "id");
            String key = text(item, "apiKey");
            if (id == null || key == null || key.isBlank()) continue;
            String vendor = text(item, "vendor");
            String label = text(item, "label");
            String model = text(item, "model");
            String display = (label != null && !label.isBlank() ? label : vendor);
            out.add(new Account("panel:" + id, vendor,
                    display == null ? "面板账户" : display,
                    text(item, "baseUrl"), model, key, modelsOf(item, model)));
        }
        return out;
    }

    /// 面板交接里的 `models` 数组：`[{id, capabilities}]`。老面板没有这个字段，
    /// 就退回账户默认模型 + 保守能力（不联网补）。
    private static List<ModelInfo> modelsOf(JsonObject account, String defaultModel) {
        List<ModelInfo> out = new ArrayList<>();
        if (account.has("models") && account.get("models").isJsonArray()) {
            for (var element : account.getAsJsonArray("models")) {
                if (!element.isJsonObject()) continue;
                JsonObject item = element.getAsJsonObject();
                String id = text(item, "id");
                if (id == null || id.isBlank()) continue;
                JsonObject caps = item.has("capabilities") && item.get("capabilities").isJsonObject()
                        ? item.getAsJsonObject("capabilities") : unknownCapabilities();
                out.add(new ModelInfo(id, caps));
            }
        }
        if (out.isEmpty() && defaultModel != null && !defaultModel.isBlank()) {
            out.add(new ModelInfo(defaultModel, unknownCapabilities()));
        }
        return out;
    }

    private static JsonObject unknownCapabilities() {
        JsonObject caps = new JsonObject();
        caps.addProperty("vision", false);
        caps.addProperty("files", false);
        caps.addProperty("reasoning", false);
        caps.addProperty("tools", false);
        caps.addProperty("maxContext", 32_768);
        caps.addProperty("maxOutput", 4_096);
        caps.addProperty("source", "unknown");
        return caps;
    }

    public static List<Peer> fetchPeers(String panelBaseUrl, String instanceId, String launchToken)
            throws Exception {
        return parsePeers(getJson(panelBaseUrl, instanceId, launchToken, "/peers").toString());
    }

    public static List<Peer> parsePeers(String json) throws Exception {
        JsonObject root = JsonParser.parseString(json).getAsJsonObject();
        JsonArray array = root.has("peers") ? root.getAsJsonArray("peers") : new JsonArray();
        List<Peer> out = new ArrayList<>();
        for (var element : array) {
            JsonObject item = element.getAsJsonObject();
            int port = item.has("port") ? item.get("port").getAsInt() : 0;
            if (port <= 0) continue;
            out.add(new Peer(text(item, "kind"), text(item, "brand"),
                    text(item, "instanceId"), text(item, "name"), port));
        }
        return out;
    }

    private static JsonObject getJson(String panelBaseUrl, String instanceId, String launchToken,
                                      String path) throws Exception {
        // 用 HttpsURLConnection 而不是 HttpClient：面板证书签给域名（如 nas200.top），
        // 而这里连的是 127.0.0.1，JDK HttpClient 的主机名校验无法按连接关闭，
        // 会报 certificate_unknown（SAN 不匹配）。只对这几次内部请求放开主机名校验，
        // 不影响 Studio 调外部供应商时的校验。
        URL url = URI.create(panelBaseUrl.replaceAll("/+$", "") + "/internal/studio" + path).toURL();
        URLConnection connection = url.openConnection();
        if (connection instanceof HttpsURLConnection https) {
            https.setSSLSocketFactory(trustAll().getSocketFactory());
            https.setHostnameVerifier((host, session) -> true);
        }
        connection.setConnectTimeout(5000);
        connection.setReadTimeout(10000);
        connection.setRequestProperty("X-Studio-Instance", instanceId);
        connection.setRequestProperty("X-Studio-Token", launchToken);

        HttpURLConnection http = (HttpURLConnection) connection;
        int status = http.getResponseCode();
        InputStream stream = status == 200 ? http.getInputStream() : http.getErrorStream();
        String body = stream == null ? "" : new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        if (status != 200) {
            throw new IllegalStateException("panel " + path + " HTTP " + status + ": " + body);
        }
        return JsonParser.parseString(body).getAsJsonObject();
    }

    private static String text(JsonObject object, String field) {
        return object.has(field) && !object.get(field).isJsonNull()
                ? object.get(field).getAsString() : null;
    }

    private static SSLContext trustAll() throws Exception {
        TrustManager[] managers = {new X509TrustManager() {
            @Override public void checkClientTrusted(X509Certificate[] chain, String authType) {
            }

            @Override public void checkServerTrusted(X509Certificate[] chain, String authType) {
            }

            @Override public X509Certificate[] getAcceptedIssuers() {
                return new X509Certificate[0];
            }
        }};
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, managers, new SecureRandom());
        return context;
    }
}
