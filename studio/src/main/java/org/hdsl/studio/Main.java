package org.hdsl.studio;

import java.nio.file.Files;
import org.hdsl.studio.asset.ArtifactStore;
import org.hdsl.studio.auth.LocalAuthGate;
import org.hdsl.studio.auth.LoginRateLimit;
import org.hdsl.studio.auth.Sessions;
import org.hdsl.studio.auth.TrustPanelGate;
import org.hdsl.studio.config.StudioConfig;
import org.hdsl.studio.db.Db;
import org.hdsl.studio.http.AssetsServlet;
import org.hdsl.studio.http.AuthServlet;
import org.hdsl.studio.http.ChatServlet;
import org.hdsl.studio.job.JobEngine;
import org.hdsl.studio.job.JobEvents;
import org.hdsl.studio.provider.ProviderRegistry;
import org.hdsl.studio.server.Log;
import org.hdsl.studio.server.StudioServer;
import org.hdsl.studio.tls.SelfSigned;

/**
 * Entry point. Assembles the deployment context (docs/studio.md §1), opens the
 * database, and starts the server. SIGTERM shuts everything down gracefully —
 * the panel's stop button depends on it.
 */
public final class Main {

    public static final String VERSION =
            Main.class.getPackage().getImplementationVersion() != null
                    ? Main.class.getPackage().getImplementationVersion()
                    : "0.1.0-dev";

    public static void main(String[] args) throws Exception {
        StudioConfig config = StudioConfig.parse(args);
        Files.createDirectories(config.data());
        Log.info("[studio] mode=" + config.mode() + " data=" + config.data());

        Db db = new Db(config.data().resolve("studio.db"));
        org.hdsl.studio.db.SettingsStore settings = new org.hdsl.studio.db.SettingsStore(db);
        org.hdsl.studio.prompt.BuiltinPrompts.seed(db); // 幂等：内置中文场景模板（§9.6）
        ArtifactStore artifacts = new ArtifactStore(config.data());
        ProviderRegistry providers = new ProviderRegistry();
        // INPAINT / 图生视频需要读已有素材的字节：注入资产解析器。
        org.hdsl.studio.provider.AssetResolver assetResolver = assetId -> {
            try (var ps = db.conn().prepareStatement(
                    "SELECT path FROM asset WHERE id = ? AND deleted_at IS NULL")) {
                ps.setString(1, assetId);
                try (var rs = ps.executeQuery()) {
                    if (!rs.next()) return null;
                    return java.nio.file.Files.readAllBytes(
                            artifacts.resolve(rs.getString(1)));
                }
            }
        };
        providers.register(new org.hdsl.studio.provider.placeholder.PlaceholderProvider(assetResolver));
        JobEvents events = new JobEvents();
        JobEngine jobs = new JobEngine(db, providers, artifacts, events,
                config.jobConcurrency(),
                config.agentApproveAboveCents(), config.agentDailyCapCents(),
                new org.hdsl.studio.moderation.ModerationService(config.data()));
        jobs.reconcile();

        // 媒体供应商密钥池 + 首批真实供应商（§4.1）。
        org.hdsl.studio.crypto.KeyVault vault =
                new org.hdsl.studio.crypto.KeyVault(config.data());
        org.hdsl.studio.provider.ProviderKeys mediaKeys =
                new org.hdsl.studio.provider.ProviderKeys(db, vault);
        providers.register(new org.hdsl.studio.provider.siliconflow.SiliconFlowProvider(
                mediaKeys, org.hdsl.studio.provider.siliconflow.SiliconFlowProvider.HTTP));
        providers.register(new org.hdsl.studio.provider.fal.FalProvider(
                mediaKeys, org.hdsl.studio.provider.fal.FalProvider.HTTP));
        // 万相视频（千问 AI 平台 MaaS）：原生 HTTP，不再依赖 npm 的 wan-cli。
        providers.register(new org.hdsl.studio.provider.qianwen.QianwenVideoProvider(
                mediaKeys, assetResolver, org.hdsl.studio.provider.qianwen.QianwenVideoProvider.HTTP));
        // 按量实例：wan3.0-video-prime 只认 DashScope/qianwenaiapi 的 key，
        // 和订阅实例分开注册，避免互相覆盖。
        providers.register(new org.hdsl.studio.provider.qianwen.QianwenVideoProvider(
                mediaKeys, assetResolver, org.hdsl.studio.provider.qianwen.QianwenVideoProvider.HTTP,
                "qianwen-paid"));
        // 万相 Wan 独立 AccessKey（wan-sk.）：走 DashScope 原生接口，但与百炼/千问订阅 key 不互通。
        providers.register(new org.hdsl.studio.provider.qianwen.QianwenVideoProvider(
                mediaKeys, assetResolver, org.hdsl.studio.provider.qianwen.QianwenVideoProvider.HTTP,
                "wan"));
        // 预设视频供应商：Runway / 火山方舟（Seedance）/ Luma / Vidu。
        // 文档都是「建任务 → 轮询 → 下载」，没有 CLI 依赖。
        for (var style : org.hdsl.studio.provider.preset.PresetVideoProvider.Style.values()) {
            providers.register(new org.hdsl.studio.provider.preset.PresetVideoProvider(
                    style, mediaKeys));
        }
        // 阿里云百炼（DashScope，OpenAI 兼容图片接口）；模型列表可由实例实时拉取。
        providers.register(new org.hdsl.studio.provider.bailian.BailianProvider(
                mediaKeys, org.hdsl.studio.provider.bailian.BailianProvider.HTTP));
        // MiniMax 图片（H3 Image，OpenAI 风格的同步 /v1/images/generations）。
        // 与预设的 MiniMax 视频供应商（id=minimax）分开：Go 套餐含图不含视频。
        // Highspeed 默认不列：Go / 入门套餐选它会 402/2068，用户确认套餐支持
        // 后在设置里打开 media.minimax.highspeed。
        providers.register(new org.hdsl.studio.provider.minimax.MiniMaxImageProvider(
                mediaKeys, org.hdsl.studio.provider.minimax.MiniMaxImageProvider.HTTP,
                () -> truthy(settings, org.hdsl.studio.provider.minimax.MiniMaxImageProvider.HIGHSPEED_SETTING)));
        // ComfyUI 对接（§2.7）：面板里跑的节点工作台就是供应商，工作流可传。
        providers.register(new org.hdsl.studio.provider.comfyui.ComfyUiProvider(
                mediaKeys, org.hdsl.studio.provider.comfyui.ComfyUiProvider.HTTP));

        org.hdsl.studio.llm.LlmService llm =
                new org.hdsl.studio.llm.LlmService(db, vault, org.hdsl.studio.llm.LlmService.HTTP);
        llm.setDefaultProfileSupplier(() -> {
            try {
                return settings.get(org.hdsl.studio.http.ModelsServlet.LLM_DEFAULT);
            } catch (Exception e) {
                return null;
            }
        });
        // 账户继承：面板启动 Studio 时把账户与运行中的 ComfyUI 端口通过 stdin
        // 一次性交过来（HDSL_STUDIO_HANDOFF=1）。不走网络、不落盘；老面板没有
        // 交接时才回退到 loopback 请求。账户里同时带模型与能力，Studio 不再访问
        // models.dev，也不在列表接口里逐个账户拉 /models。
        // CLI 代打已经移除：同伴只可能是 ComfyUI。
        org.hdsl.studio.llm.PanelCatalog panelCatalog = org.hdsl.studio.llm.PanelCatalog.empty();
        if (config.mode() == DeploymentContext.Mode.MANAGED) {
            String panelUrl = System.getenv("HDSL_PANEL_URL");
            String instanceId = System.getenv("HDSL_STUDIO_INSTANCE");
            String handoff = null;
            if ("1".equals(System.getenv("HDSL_STUDIO_HANDOFF"))) {
                try {
                    handoff = new String(System.in.readAllBytes(),
                            java.nio.charset.StandardCharsets.UTF_8);
                } catch (Exception e) {
                    Log.warn("[studio] cannot read handoff: " + e.getMessage());
                }
            }
            java.util.List<org.hdsl.studio.llm.PanelAccounts.Account> accounts = java.util.List.of();
            java.util.List<org.hdsl.studio.llm.PanelAccounts.Peer> peers = java.util.List.of();
            java.util.List<org.hdsl.studio.llm.PanelAccounts.MediaKey> panelMedia =
                    java.util.List.of();
            boolean mediaFromPanel = false;
            if (handoff != null && !handoff.isBlank()) {
                try {
                    accounts = org.hdsl.studio.llm.PanelAccounts.parseAccounts(handoff);
                    peers = org.hdsl.studio.llm.PanelAccounts.parsePeers(handoff);
                    if (org.hdsl.studio.llm.PanelAccounts.hasMediaProviders(handoff)) {
                        panelMedia = org.hdsl.studio.llm.PanelAccounts.parseMediaProviders(handoff);
                        mediaFromPanel = true;
                    }
                } catch (Exception e) {
                    Log.warn("[studio] bad handoff: " + e.getMessage());
                }
            } else {
                if (panelUrl != null && instanceId != null) {
                    try {
                        accounts = org.hdsl.studio.llm.PanelAccounts.fetch(
                                panelUrl, instanceId, config.launchToken());
                    } catch (Exception e) {
                        Log.warn("[studio] panel accounts unavailable: " + e.getMessage());
                    }
                    try {
                        peers = org.hdsl.studio.llm.PanelAccounts.fetchPeers(
                                panelUrl, instanceId, config.launchToken());
                    } catch (Exception e) {
                        Log.warn("[studio] peers unavailable: " + e.getMessage());
                    }
                    try {
                        panelMedia = org.hdsl.studio.llm.PanelAccounts.fetchMedia(
                                panelUrl, instanceId, config.launchToken());
                        mediaFromPanel = true;
                    } catch (Exception e) {
                        Log.warn("[studio] panel media keys unavailable: " + e.getMessage());
                    }
                }
            }

            // 媒体 key 归面板：交给 ProviderKeys 一个远程来源，生成时先问面板，
            // 面板没有该供应商时才回退实例自己的表（standalone / 老面板）。
            if (mediaFromPanel) {
                mediaKeys.setRemote(org.hdsl.studio.llm.PanelAccounts.mediaKeySource(
                        panelUrl, instanceId, config.launchToken(), panelMedia, 15_000L));
                Log.info("[studio] inherited " + panelMedia.size() + " panel media key(s)");
                // 一次性迁移：实例里旧 provider_key 还在的先推给面板，之后以面板为准。
                if (panelUrl != null && instanceId != null) {
                    try {
                        org.hdsl.studio.llm.PanelAccounts.migrateMediaKeys(
                                panelUrl, instanceId, config.launchToken(), mediaKeys.exportAll());
                    } catch (Exception e) {
                        Log.warn("[studio] cannot migrate local media keys: " + e.getMessage());
                    }
                }
            }

            if (!accounts.isEmpty()) {
                // 能力未知时不要猜：复用面板聊天的「发图读数字」探针实测一次。
                // 探针结果会写进面板能力库，之后启动交接直接带 source=probe。
                String probePanelUrl = panelUrl;
                String probeInstanceId = instanceId;
                panelCatalog = new org.hdsl.studio.llm.PanelCatalog(accounts,
                        probePanelUrl == null || probeInstanceId == null ? null
                                : (accountId, model) -> org.hdsl.studio.llm.PanelAccounts.probeVision(
                                        probePanelUrl, probeInstanceId, config.launchToken(),
                                        accountId, model));
                llm.setPanelCatalog(panelCatalog);
                llm.setInherited(accounts.stream().map(account ->
                        new org.hdsl.studio.llm.LlmService.Inherited(
                                account.id(), account.label(), account.baseUrl(),
                                account.model(), account.apiKey(), account.models(),
                                account.protocol(), account.authStyle(),
                                account.modelsPath(), account.chatPath())).toList());
                // 面板里的百炼 / Token Plan / MiniMax 账户也能调媒体：自动接成媒体 key。
                // 视频优先用 Token Plan（订阅内已含 wan3.0-video），图片走百炼；
                // MiniMax 账户（Go 套餐含 H3 Image）单独接成图片供应商。
                // 新面板已经在交接里给出 mediaProviders，这里只服务老面板。
                if (!mediaFromPanel) {
                    org.hdsl.studio.llm.PanelAccounts.Account videoSource = null;
                    org.hdsl.studio.llm.PanelAccounts.Account imageSource = null;
                    org.hdsl.studio.llm.PanelAccounts.Account minimaxSource = null;
                    org.hdsl.studio.llm.PanelAccounts.Account wanSource = null;
                    for (var account : accounts) {
                        String base = account.baseUrl() == null ? "" : account.baseUrl();
                        String apiKey = account.apiKey() == null ? "" : account.apiKey();
                        if (apiKey.startsWith("wan-sk.")) {
                            if (wanSource == null) wanSource = account;
                            continue;
                        }
                        boolean tokenPlan = "alibaba-token-plan".equals(account.vendor())
                                || base.contains("token-plan.");
                        boolean dashscope = "dashscope-aliyuncs-com".equals(account.vendor())
                                || base.contains("dashscope.aliyuncs.com");
                        boolean minimax = (account.vendor() != null
                                && account.vendor().startsWith("minimax"))
                                || base.contains("api.minimax.cn");
                        if (tokenPlan) {
                            if (videoSource == null) videoSource = account;
                        } else if (dashscope && videoSource == null) {
                            videoSource = account;          // 没有订阅时退回按量
                        }
                        if (dashscope && imageSource == null) imageSource = account;
                        if (minimax && (minimaxSource == null
                                || !account.vendor().toLowerCase(java.util.Locale.ROOT).contains("coding-plan"))) {
                            minimaxSource = account;
                        }
                    }
                    if (wanSource != null) {
                        seedMediaKey(mediaKeys, "wan", wanSource.apiKey(), "https://dashscope.aliyuncs.com");
                    }
                    if (videoSource != null) {
                        seedMediaKey(mediaKeys, "qianwen", videoSource.apiKey(),
                                hostOf(videoSource.baseUrl()));
                    }
                    if (imageSource != null) {
                        seedMediaKey(mediaKeys, "bailian", imageSource.apiKey(),
                                hostOf(imageSource.baseUrl()));
                        // 按量实例：wan3.0-video-prime 只认 DashScope/qianwenaiapi 的 key。
                        seedMediaKey(mediaKeys, "qianwen-paid", imageSource.apiKey(),
                                "https://cn-beijing.maas.qianwenaiapi.com");
                    }
                    if (minimaxSource != null) {
                        String minimaxBase = hostOf(minimaxSource.baseUrl(), "https://api.minimax.cn");
                        seedMediaKey(mediaKeys, "minimax-image", minimaxSource.apiKey(), minimaxBase);
                        // Coding Plan / Go 套餐不含视频，继承过来只会 2068；
                        // 纯 API（payg）账户默认有视频权益，直接把同一个 key 也接给视频。
                        String vendor = minimaxSource.vendor() == null ? "" : minimaxSource.vendor();
                        if (!vendor.toLowerCase(java.util.Locale.ROOT).contains("coding-plan")) {
                            seedMediaKey(mediaKeys, "minimax", minimaxSource.apiKey(), minimaxBase);
                        }
                    }
                }
                Log.info("[studio] inherited " + accounts.size() + " panel account(s)");
            }

            // 重活交给 ComfyUI：把运行中的实例地址写成 comfyui 的 base_url
            // （只写"面板实例"这一条，用户自己配过的地址不动）。
            for (var peer : peers) {
                if (!"comfyui".equals(peer.kind()) || peer.port() <= 0) continue;
                try {
                    boolean userOwned = mediaKeys.list("comfyui").stream()
                            .anyMatch(entry -> !"面板实例".equals(entry.label()));
                    if (!userOwned) {
                        mediaKeys.add("comfyui", "", "http://127.0.0.1:" + peer.port(), "面板实例");
                        Log.info("[studio] comfyui peer bound: 127.0.0.1:" + peer.port());
                    }
                } catch (Exception e) {
                    Log.warn("[studio] cannot bind comfyui peer: " + e.getMessage());
                }
            }
        }

        org.hdsl.studio.agent.ToolRegistry tools = new org.hdsl.studio.agent.ToolRegistry();
        tools.register(new org.hdsl.studio.agent.PromptEnhanceTool(llm));
        tools.register(new org.hdsl.studio.agent.ImageGenerateTool(jobs));
        tools.register(new org.hdsl.studio.agent.VideoGenerateTool(jobs));
        tools.register(new org.hdsl.studio.agent.AssetSearchTool(db));
        tools.register(org.hdsl.studio.agent.ReferenceTool.style(db));
        tools.register(org.hdsl.studio.agent.ReferenceTool.character(db));
        tools.register(new org.hdsl.studio.agent.StyleCreateTool(db));
        tools.register(new org.hdsl.studio.agent.CharacterCreateTool(db));
        tools.register(new org.hdsl.studio.agent.StoryboardTool(llm, jobs));
        tools.register(new org.hdsl.studio.agent.MediaModelTool(jobs));
        tools.register(new org.hdsl.studio.agent.JobStatusTool(jobs, db));
        tools.register(new org.hdsl.studio.agent.EstimateTool(jobs));
        // 联网搜索：不另配 key，走面板 /internal/studio/search（同一 search service）。
        // Standalone 部署没有面板桥，工具只回一句「仅在面板托管实例可用」。
        org.hdsl.studio.llm.PanelSearch searchBridge = null;
        if (config.mode() == DeploymentContext.Mode.MANAGED) {
            String panelUrl = System.getenv("HDSL_PANEL_URL");
            String searchInstance = System.getenv("HDSL_STUDIO_INSTANCE");
            if (panelUrl != null && !panelUrl.isBlank()
                    && searchInstance != null && !searchInstance.isBlank()) {
                searchBridge = new org.hdsl.studio.llm.PanelSearch(
                        panelUrl, searchInstance, config.launchToken());
            }
        }
        final org.hdsl.studio.llm.PanelSearch panelSearch = searchBridge;
        tools.register(new org.hdsl.studio.agent.WebSearchTool(
                panelSearch == null ? null : panelSearch::search));
        // ComfyUI 工作流：agent 自己查 /object_info、拼节点图并提交（含轮询产物）。
        tools.register(new org.hdsl.studio.agent.ComfyUiWorkflowTool(
                mediaKeys, org.hdsl.studio.provider.comfyui.ComfyUiProvider.HTTP));
        // 看图：模型有视觉能力时由 AgentLoop 附缩略图，没有则在结果里声明看不到。
        tools.register(new org.hdsl.studio.agent.AssetViewTool(db));
        // shell 的「手」：默认关闭，权限在 设置 → Agent 权限（§4.3 / §4.4）。
        tools.register(new org.hdsl.studio.agent.ShellTool(db, settings,
                config.data().resolve("workspace")));
        // MCP 进向（§4.5）：外部 server 的工具注册进同一张表
        org.hdsl.studio.agent.McpClient mcp =
                new org.hdsl.studio.agent.McpClient(db, org.hdsl.studio.agent.McpClient.HTTP);
        int mcpTools = mcp.registerAll(tools);
        if (mcpTools > 0) Log.info("[studio] MCP 外部工具 " + mcpTools + " 个已注册");
        org.hdsl.studio.agent.ApprovalGate.Registry approvals =
                new org.hdsl.studio.agent.ApprovalGate.Registry();
        org.hdsl.studio.agent.AgentLoop agentLoop =
                new org.hdsl.studio.agent.AgentLoop(llm, tools, db, settings, approvals, panelCatalog,
                        (assetId, thumb) -> {
                            String rel;
                            String thumbRel;
                            String mime;
                            try (var ps = db.conn().prepareStatement(
                                    "SELECT path, thumb_path, mime FROM asset"
                                            + " WHERE id = ? AND deleted_at IS NULL")) {
                                ps.setString(1, assetId);
                                try (var rs = ps.executeQuery()) {
                                    if (!rs.next()) {
                                        throw new java.io.IOException("素材不存在: " + assetId);
                                    }
                                    rel = rs.getString(1);
                                    thumbRel = rs.getString(2);
                                    mime = rs.getString(3);
                                }
                            }
                            boolean video = mime != null && mime.startsWith("video/");
                            if (video) {
                                // 模型看不了视频流：抽首帧（有缓存就复用）当图片附上。
                                var poster = org.hdsl.studio.asset.AssetThumbs
                                        .ensureVideoPoster(db, artifacts, assetId,
                                                artifacts.resolve(rel));
                                if (poster.path() == null) {
                                    throw new java.io.IOException(
                                            "视频首帧缩略图不可用（ffmpeg 可能未安装）");
                                }
                                return new org.hdsl.studio.agent.AgentLoop.ImagePart(
                                        Files.readAllBytes(poster.path()), "image/png");
                            }
                            String chosen = thumb && thumbRel != null ? thumbRel : rel;
                            String type = thumb && thumbRel != null ? "image/png" : mime;
                            return new org.hdsl.studio.agent.AgentLoop.ImagePart(
                                    Files.readAllBytes(artifacts.resolve(chosen)), type);
                        });

        AuthGate gate;
        Sessions sessions = new Sessions(db, config.tls());
        if (config.mode() == DeploymentContext.Mode.MANAGED) {
            gate = new TrustPanelGate(config.launchToken());
        } else {
            gate = new LocalAuthGate(sessions);
        }

        DeploymentContext.TlsConfig tls = config.tls() ? SelfSigned.ensure(config.data()) : null;
        DeploymentContext ctx = new DeploymentContext() {
            @Override public Mode mode() { return config.mode(); }
            @Override public AuthGate auth() { return gate; }
            @Override public java.nio.file.Path dataRoot() { return config.data(); }
            @Override public DeploymentContext.TlsConfig tls() { return tls; }
            @Override public String instanceId() { return "standalone"; }
        };

        StudioServer server = new StudioServer(ctx, config, new StudioServer.Wiring(
                db, artifacts, providers, mediaKeys, jobs, events, settings, llm, approvals,
                new AuthServlet(db, sessions, new LoginRateLimit(),
                        config.mode() == DeploymentContext.Mode.STANDALONE),
                new AssetsServlet(db, artifacts),
                new ChatServlet(db, agentLoop, providers, mediaKeys),
                new org.hdsl.studio.http.LlmServlet(llm, settings),
                new org.hdsl.studio.http.BoardsServlet(db),
                new org.hdsl.studio.http.BatchServlet(db),
                new org.hdsl.studio.http.ImportServlet(db, artifacts),
                new org.hdsl.studio.http.ExportServlet(db, artifacts),
                tools, mcp, VERSION));
        server.start();

        Runtime.getRuntime().addShutdownHook(Thread.ofVirtual().unstarted(() -> {
            Log.info("[studio] stopping: cancelling jobs, closing db");
            jobs.stop();
            try {
                server.stop();
                db.close();
            } catch (Exception e) {
                Log.error("[studio] shutdown error", e);
            }
        }));

        String scheme = config.tls() ? "https" : "http";
        Log.info("[studio] listening on " + scheme + "://" + config.host() + ":" + server.port());
    }

    /// 只有在用户没有自己配过该供应商的 key 时才写入（label 固定为「面板账户」）。
    /// 面板账户换了（例如从按量切到 Token Plan）时，先清掉上一轮的「面板账户」条目。
    private static void seedMediaKey(org.hdsl.studio.provider.ProviderKeys keys,
                                     String provider, String apiKey, String baseUrl) {
        try {
            var entries = keys.list(provider);
            boolean userOwned = entries.stream()
                    .anyMatch(entry -> !"面板账户".equals(entry.label()));
            if (userOwned) return;
            for (var entry : entries) keys.remove(entry.id());
            keys.add(provider, apiKey, baseUrl, "面板账户");
            Log.info("[studio] media key seeded from panel account: " + provider + " -> " + baseUrl);
        } catch (Exception e) {
            Log.warn("[studio] cannot seed media key for " + provider + ": " + e.getMessage());
        }
    }

    /// 设置项读成布尔；读失败按关闭处理（安全默认）。
    private static boolean truthy(org.hdsl.studio.db.SettingsStore settings, String key) {
        try {
            String value = settings.get(key);
            return "1".equals(value) || "true".equalsIgnoreCase(value);
        } catch (Exception e) {
            return false;
        }
    }

    private static String hostOf(String baseUrl) {
        return hostOf(baseUrl, "https://dashscope.aliyuncs.com");
    }

    private static String hostOf(String baseUrl, String fallback) {
        if (baseUrl == null || baseUrl.isBlank()) return fallback;
        try {
            var uri = java.net.URI.create(baseUrl);
            return uri.getScheme() + "://" + uri.getAuthority();
        } catch (Exception e) {
            return fallback;
        }
    }
}
