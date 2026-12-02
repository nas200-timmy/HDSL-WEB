package org.hdsl.studio.llm;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.time.Duration;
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

    /** 一条面板账户。`id` 已加 `panel:` 前缀，避免与本地 profile 撞名。 */
    public record Account(String id, String vendor, String label, String baseUrl, String model,
                          String apiKey) {}

    /** 面板上正在跑的同伴实例（带 loopback 端口）。 */
    public record Peer(String kind, String brand, String instanceId, String name, int port) {}

    private PanelAccounts() {
    }

    public static List<Peer> fetchPeers(String panelBaseUrl, String instanceId, String launchToken)
            throws Exception {
        JsonObject root = getJson(panelBaseUrl, instanceId, launchToken, "/peers");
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

    public static List<Account> fetch(String panelBaseUrl, String instanceId, String launchToken)
            throws Exception {
        JsonObject root = getJson(panelBaseUrl, instanceId, launchToken, "/accounts");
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
                    (display == null ? "面板账户" : display) + (model == null ? "" : " · " + model),
                    text(item, "baseUrl"), model, key));
        }
        return out;
    }

    private static JsonObject getJson(String panelBaseUrl, String instanceId, String launchToken,
                                      String path) throws Exception {
        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .sslContext(trustAll())
                .build();
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(panelBaseUrl.replaceAll("/+$", "") + "/internal/studio" + path))
                .timeout(Duration.ofSeconds(10))
                .header("X-Studio-Instance", instanceId)
                .header("X-Studio-Token", launchToken)
                .GET()
                .build();
        HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) {
            throw new IllegalStateException("panel " + path + " HTTP " + response.statusCode());
        }
        return JsonParser.parseString(response.body()).getAsJsonObject();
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
