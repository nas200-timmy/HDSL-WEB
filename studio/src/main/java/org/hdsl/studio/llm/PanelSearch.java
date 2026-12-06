package org.hdsl.studio.llm;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.net.URLConnection;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import org.jetbrains.annotations.Nullable;

/**
 * 联网搜索的面板桥：Studio 不自己存搜索 key，也不自己实现搜索客户端。
 *
 * <p>面板在启动 Studio 时给出 loopback 地址、实例 id 与启动令牌（与账户交接
 * 同一套凭据）。这里 POST 面板的 {@code /internal/studio/search}，由面板用
 * 「聊天设置 → 联网搜索」里的 provider/key 代搜，返回标题/链接/摘要/时间。
 *
 * <p>与 {@link PanelAccounts} 一样，只对这次 loopback 内部请求放开主机名校验
 * （面板证书签给域名，127.0.0.1 不在 SAN 里）；请求本身带启动令牌。
 */
public final class PanelSearch {

    private final String panelBaseUrl;
    private final String instanceId;
    private final String launchToken;

    public PanelSearch(String panelBaseUrl, String instanceId, String launchToken) {
        this.panelBaseUrl = panelBaseUrl;
        this.instanceId = instanceId;
        this.launchToken = launchToken;
    }

    /**
     * @param query    搜索词（必填）
     * @param count    返回条数；0 = 沿用面板设置的条数
     * @param recency  day/week/month/year；面板只对 DeepSeek 搜索转成日期运算符
     * @param provider 这一轮选的搜索服务商；null = 跟随面板默认
     */
    public JsonObject search(String query, int count, @Nullable String recency,
                             @Nullable String provider) throws IOException {
        JsonObject body = new JsonObject();
        body.addProperty("query", query);
        if (count > 0) body.addProperty("count", count);
        if (recency != null && !recency.isBlank()) body.addProperty("recency", recency);
        if (provider != null && !provider.isBlank()) body.addProperty("provider", provider);

        URL url = URI.create(panelBaseUrl.replaceAll("/+$", "")
                + "/internal/studio/search").toURL();
        URLConnection connection = url.openConnection();
        if (connection instanceof HttpsURLConnection https) {
            try {
                https.setSSLSocketFactory(trustAll().getSocketFactory());
            } catch (Exception e) {
                throw new IOException("无法建立到面板的 TLS 连接: " + e.getMessage(), e);
            }
            https.setHostnameVerifier((host, session) -> true);
        }
        connection.setConnectTimeout(5_000);
        connection.setReadTimeout(40_000);
        connection.setDoOutput(true);
        connection.setRequestProperty("Content-Type", "application/json");
        connection.setRequestProperty("X-Studio-Instance", instanceId);
        connection.setRequestProperty("X-Studio-Token", launchToken);

        HttpURLConnection http = (HttpURLConnection) connection;
        http.setRequestMethod("POST");
        byte[] payload = body.toString().getBytes(StandardCharsets.UTF_8);
        http.setFixedLengthStreamingMode(payload.length);
        try (var out = http.getOutputStream()) {
            out.write(payload);
        }
        int status = http.getResponseCode();
        InputStream stream = status == 200 ? http.getInputStream() : http.getErrorStream();
        String raw = stream == null ? "" : new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        if (status != 200) {
            String message = raw;
            try {
                JsonObject error = JsonParser.parseString(raw).getAsJsonObject();
                if (error.has("message")) message = error.get("message").getAsString();
            } catch (RuntimeException ignored) {
                // 非 JSON 错误体就原样回传，至少让 agent 看到面板状态码。
            }
            throw new IOException("面板搜索失败（HTTP " + status + "）：" + message);
        }
        try {
            return JsonParser.parseString(raw).getAsJsonObject();
        } catch (RuntimeException e) {
            throw new IOException("面板搜索返回的不是 JSON", e);
        }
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
