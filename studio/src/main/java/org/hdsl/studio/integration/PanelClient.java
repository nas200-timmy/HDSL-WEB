package org.hdsl.studio.integration;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import org.hdsl.studio.server.Log;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * 面板集成客户端——从面板读取账户列表和同伴实例。
 *
 * <p>Studio 融入面板后，不再独立管理 LLM 账户，而是复用面板的账户体系。
 * 这个客户端负责：
 * <ul>
 *   <li>读取面板的账户列表（用于 LLM 调用）</li>
 *   <li>发现面板上的同伴实例（ComfyUI、其他 agent，用于代打）</li>
 * </ul>
 */
public final class PanelClient {

    private static final Gson GSON = new Gson();
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    private final String panelBaseUrl;
    private final String launchToken;

    public PanelClient(String panelBaseUrl, String launchToken) {
        this.panelBaseUrl = panelBaseUrl.replaceAll("/+$", "");
        this.launchToken = launchToken;
    }

    /**
     * 从面板读取账户列表。
     *
     * @return 账户列表（只包含元数据，不包含完整 key）
     */
    public List<AccountInfo> fetchAccounts() throws Exception {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(panelBaseUrl + "/api/studio/accounts"))
                .header("X-Studio-Token", launchToken)
                .timeout(Duration.ofSeconds(10))
                .GET()
                .build();

        HttpResponse<String> response = HTTP.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) {
            throw new RuntimeException("面板账户 API 返回 " + response.statusCode() + ": " + response.body());
        }

        JsonObject json = GSON.fromJson(response.body(), JsonObject.class);
        JsonArray accounts = json.getAsJsonArray("accounts");

        List<AccountInfo> result = new ArrayList<>();
        for (JsonElement elem : accounts) {
            JsonObject obj = elem.getAsJsonObject();
            result.add(new AccountInfo(
                    obj.get("id").getAsString(),
                    obj.get("vendor").getAsString(),
                    obj.has("label") && !obj.get("label").isJsonNull() ? obj.get("label").getAsString() : null,
                    obj.has("endpoint") && !obj.get("endpoint").isJsonNull() ? obj.get("endpoint").getAsString() : null,
                    obj.has("model") && !obj.get("model").isJsonNull() ? obj.get("model").getAsString() : null,
                    obj.has("keyTail") ? obj.get("keyTail").getAsString() : null,
                    obj.has("kind") ? obj.get("kind").getAsString() : null
            ));
        }
        return result;
    }

    /**
     * 从面板读取同伴实例列表。
     *
     * @return 同伴实例列表（ComfyUI、其他 agent 等）
     */
    public List<PeerInfo> fetchPeers() throws Exception {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(panelBaseUrl + "/api/studio/peers"))
                .header("X-Studio-Token", launchToken)
                .timeout(Duration.ofSeconds(10))
                .GET()
                .build();

        HttpResponse<String> response = HTTP.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) {
            throw new RuntimeException("面板同伴 API 返回 " + response.statusCode() + ": " + response.body());
        }

        JsonObject json = GSON.fromJson(response.body(), JsonObject.class);
        JsonArray peers = json.getAsJsonArray("peers");

        List<PeerInfo> result = new ArrayList<>();
        for (JsonElement elem : peers) {
            JsonObject obj = elem.getAsJsonObject();
            result.add(new PeerInfo(
                    obj.get("kind").getAsString(),
                    obj.has("brand") && !obj.get("brand").isJsonNull() ? obj.get("brand").getAsString() : null,
                    obj.get("instanceId").getAsString(),
                    obj.get("name").getAsString(),
                    obj.get("endpoint").getAsString(),
                    obj.has("capabilities") && !obj.get("capabilities").isJsonNull()
                            ? obj.get("capabilities").getAsString() : null
            ));
        }
        return result;
    }

    /**
     * 账户信息（从面板读取）。
     */
    public record AccountInfo(
            String id,
            String vendor,
            String label,
            String endpoint,
            String model,
            String keyTail,
            String kind
    ) {}

    /**
     * 同伴实例信息（从面板读取）。
     */
    public record PeerInfo(
            String kind,       // "comfyui" 或 "agent"
            String brand,      // 品牌 ID（仅 agent 类型）
            String instanceId,
            String name,
            String endpoint,
            String capabilities // 仅 comfyui 类型
    ) {}
}
