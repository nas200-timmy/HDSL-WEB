package org.hdsl.studio.server;

import java.util.EnumSet;
import java.util.concurrent.Executors;
import org.eclipse.jetty.server.HttpConfiguration;
import org.eclipse.jetty.server.HttpConnectionFactory;
import org.eclipse.jetty.server.SecureRequestCustomizer;
import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.server.ServerConnector;
import org.eclipse.jetty.server.SslConnectionFactory;
import org.eclipse.jetty.ee10.servlet.FilterHolder;
import org.eclipse.jetty.ee10.servlet.ServletContextHandler;
import org.eclipse.jetty.ee10.servlet.ServletHolder;
import org.eclipse.jetty.util.ssl.SslContextFactory;
import org.eclipse.jetty.util.thread.QueuedThreadPool;
import org.hdsl.studio.DeploymentContext;
import org.hdsl.studio.config.StudioConfig;
import org.hdsl.studio.db.Db;
import org.hdsl.studio.http.AgentPolicyServlet;
import org.hdsl.studio.http.AppearanceServlet;
import org.hdsl.studio.http.ApprovalsServlet;
import org.hdsl.studio.http.AssetsServlet;
import org.hdsl.studio.http.AuthServlet;
import org.hdsl.studio.http.BatchServlet;
import org.hdsl.studio.http.BoardsServlet;
import org.hdsl.studio.http.ChatServlet;
import org.hdsl.studio.http.EnhanceServlet;
import org.hdsl.studio.http.ExportServlet;
import org.hdsl.studio.http.HealthServlet;
import org.hdsl.studio.http.ImportServlet;
import org.hdsl.studio.http.JobEventsServlet;
import org.hdsl.studio.http.JobsServlet;
import org.hdsl.studio.http.LlmServlet;
import org.hdsl.studio.http.ManifestServlet;
import org.hdsl.studio.http.McpServersServlet;
import org.hdsl.studio.http.McpServlet;
import org.hdsl.studio.http.PromptsServlet;
import org.hdsl.studio.http.StylesServlet;
import org.hdsl.studio.http.ProvidersServlet;
import org.hdsl.studio.http.UsageServlet;
import org.hdsl.studio.http.ModelsServlet;
import org.hdsl.studio.http.TlsServlet;
import org.hdsl.studio.http.WebhooksServlet;
import org.hdsl.studio.job.JobEngine;
import org.hdsl.studio.job.JobEvents;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.MultipartConfigElement;

/**
 * Embedded Jetty 12 wiring. Virtual threads carry every request, so SSE
 * streams and long polls cost nothing (Java 21).
 */
public final class StudioServer {

    private final Server server;

    public StudioServer(DeploymentContext ctx, StudioConfig config, Wiring wiring) {
        QueuedThreadPool threads = new QueuedThreadPool(200, 8);
        threads.setVirtualThreadsExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server = new Server(threads);

        ServerConnector connector;
        if (ctx.tls() != null) {
            HttpConfiguration httpsConfig = new HttpConfiguration();
            httpsConfig.addCustomizer(new SecureRequestCustomizer());
            SslContextFactory.Server ssl = new SslContextFactory.Server();
            ssl.setKeyStorePath(ctx.tls().keyStore().toString());
            ssl.setKeyStorePassword(ctx.tls().keyStorePassword());
            connector = new ServerConnector(server,
                    new SslConnectionFactory(ssl, "http/1.1"),
                    new HttpConnectionFactory(httpsConfig));
        } else {
            connector = new ServerConnector(server);
        }
        connector.setHost(config.host());
        connector.setPort(config.port());
        server.addConnector(connector);

        ServletContextHandler handler = new ServletContextHandler();
        handler.setContextPath("/");

        // The gate first (docs/studio.md §1.2): every /api/* goes through it.
        handler.addFilter(new FilterHolder(new GateFilter(ctx.auth())),
                "/api/*", EnumSet.of(DispatcherType.REQUEST));

        handler.addServlet(new ServletHolder(new HealthServlet(wiring.version())), "/api/health");
        handler.addServlet(new ServletHolder(
                new ManifestServlet(config, wiring.providers(), wiring.version())), "/api/manifest");
        handler.addServlet(new ServletHolder(wiring.authServlet()), "/api/auth/*");
        handler.addServlet(new ServletHolder(new ProvidersServlet(wiring.providers(),
                        wiring.mediaKeys(), config.data())),
                "/api/providers/*");
        handler.addServlet(new ServletHolder(new JobsServlet(wiring.jobs())), "/api/jobs");
        handler.addServlet(new ServletHolder(new JobsServlet(wiring.jobs())), "/api/jobs/*");
        handler.addServlet(new ServletHolder(new JobEventsServlet(wiring.events())),
                "/api/job-events/*");
        handler.addServlet(new ServletHolder(wiring.chatServlet()), "/api/chat");
        handler.addServlet(new ServletHolder(wiring.chatServlet()), "/api/chat/*");
        // 聊天附件（输入条文件/图片/视频/长文本）：接口形状与面板一致。
        for (String mapping : new String[]{"/api/chat/attachments",
                "/api/chat/attachments/*"}) {
            ServletHolder chatAttachments = new ServletHolder(
                    new org.hdsl.studio.http.ChatAttachmentsServlet(wiring.db(),
                            wiring.artifacts()));
            chatAttachments.getRegistration().setMultipartConfig(
                    org.hdsl.studio.http.ChatAttachmentsServlet.MULTIPART_CONFIG);
            handler.addServlet(chatAttachments, mapping);
        }
        handler.addServlet(new ServletHolder(wiring.llmServlet()), "/api/llm/*");
        handler.addServlet(new ServletHolder(wiring.boardsServlet()), "/api/boards");
        handler.addServlet(new ServletHolder(wiring.boardsServlet()), "/api/boards/*");
        handler.addServlet(new ServletHolder(wiring.batchServlet()), "/api/assets-batch");
        ServletHolder importHolder = new ServletHolder(wiring.importServlet());
        importHolder.getRegistration().setMultipartConfig(ImportServlet.MULTIPART_CONFIG);
        handler.addServlet(importHolder, "/api/import");
        handler.addServlet(new ServletHolder(wiring.exportServlet()), "/api/export");
        handler.addServlet(new ServletHolder(new UsageServlet(wiring.db())), "/api/usage");
        ServletHolder tlsHolder = new ServletHolder(new TlsServlet(config, ctx.tls()));
        tlsHolder.getRegistration().setMultipartConfig(new MultipartConfigElement(
                config.data().toString(), 8L * 1024 * 1024, 8L * 1024 * 1024, 1024 * 1024));
        handler.addServlet(tlsHolder, "/api/settings/tls/*");
        handler.addServlet(new ServletHolder(new ModelsServlet(wiring.db(), wiring.llm(),
                wiring.providers(), wiring.mediaKeys(), wiring.settings())), "/api/models");
        handler.addServlet(new ServletHolder(new ModelsServlet(wiring.db(), wiring.llm(),
                wiring.providers(), wiring.mediaKeys(), wiring.settings())), "/api/models/*");
        handler.addServlet(new ServletHolder(new WebhooksServlet(wiring.db(), wiring.jobs())),
                "/api/webhooks/*");
        handler.addServlet(new ServletHolder(new McpServlet(wiring.tools(), wiring.version())),
                "/api/mcp");
        handler.addServlet(new ServletHolder(new McpServersServlet(wiring.db(), wiring.mcp(),
                wiring.tools())), "/api/mcp-servers");
        handler.addServlet(new ServletHolder(new McpServersServlet(wiring.db(), wiring.mcp(),
                wiring.tools())), "/api/mcp-servers/*");
        handler.addServlet(new ServletHolder(new EnhanceServlet(wiring.llm())), "/api/prompts/enhance");
        ServletHolder appearance = new ServletHolder(
                new AppearanceServlet(config, wiring.settings()));
        appearance.getRegistration().setMultipartConfig(new MultipartConfigElement(
                config.data().toString(), 12L * 1024 * 1024, 12L * 1024 * 1024, 1024 * 1024));
        handler.addServlet(appearance, "/api/appearance/*");
        handler.addServlet(new ServletHolder(new AgentPolicyServlet(wiring.settings(), wiring.db(), wiring.tools())),
                "/api/agent/*");
        handler.addServlet(new ServletHolder(new AgentPolicyServlet(wiring.settings(), wiring.db(), wiring.tools())),
                "/api/audit");
        handler.addServlet(new ServletHolder(new ApprovalsServlet(wiring.approvals(), wiring.db())),
                "/api/approvals");
        handler.addServlet(new ServletHolder(new ApprovalsServlet(wiring.approvals(), wiring.db())),
                "/api/approvals/*");
        handler.addServlet(new ServletHolder(new PromptsServlet(wiring.db())), "/api/prompts");
        handler.addServlet(new ServletHolder(new PromptsServlet(wiring.db())), "/api/prompts/*");
        handler.addServlet(new ServletHolder(StylesServlet.styles(wiring.db())), "/api/styles");
        handler.addServlet(new ServletHolder(StylesServlet.styles(wiring.db())), "/api/styles/*");
        handler.addServlet(new ServletHolder(StylesServlet.characters(wiring.db())), "/api/characters");
        handler.addServlet(new ServletHolder(StylesServlet.characters(wiring.db())), "/api/characters/*");
        // 日志：面板页直接看实例自己的日志尾部，不再只靠 docker logs。
        handler.addServlet(new ServletHolder(new org.hdsl.studio.http.LogsServlet(
                ctx.dataRoot())), "/api/logs");
        // 输入条附件走 /api/assets/upload（multipart）：这里给资产接口开上传配置，
        // 图片/视频都要能直接传；大小上限与 ImportServlet 一致。
        for (String mapping : new String[]{"/api/assets", "/api/assets/*"}) {
            ServletHolder assetsHolder = new ServletHolder(wiring.assetsServlet());
            assetsHolder.getRegistration().setMultipartConfig(new MultipartConfigElement(
                    config.data().toString(), 512L * 1024 * 1024,
                    1024L * 1024 * 1024, 8 * 1024 * 1024));
            handler.addServlet(assetsHolder, mapping);
        }
        // 界面已经搬进面板 SPA（/studio/<id>），这里只留 REST/SSE 接口。
        // 进程直接访问根路径返回 404，面板侧也不会把浏览器送到这里。

        server.setHandler(handler);
    }

    public void start() throws Exception {
        server.start();
    }

    public void stop() throws Exception {
        server.stop();
    }

    public int port() {
        return ((ServerConnector) server.getConnectors()[0]).getLocalPort();
    }

    /** Everything the HTTP layer needs, assembled once in Main. */
    public record Wiring(Db db, org.hdsl.studio.asset.ArtifactStore artifacts,
                         org.hdsl.studio.provider.ProviderRegistry providers,
                         org.hdsl.studio.provider.ProviderKeys mediaKeys,
                         JobEngine jobs, JobEvents events,
                         org.hdsl.studio.db.SettingsStore settings, org.hdsl.studio.llm.LlmService llm,
                         org.hdsl.studio.agent.ApprovalGate.Registry approvals,
                         AuthServlet authServlet,
                         AssetsServlet assetsServlet, ChatServlet chatServlet,
                         LlmServlet llmServlet, BoardsServlet boardsServlet,
                         BatchServlet batchServlet, ImportServlet importServlet,
                         ExportServlet exportServlet,
                         org.hdsl.studio.agent.ToolRegistry tools,
                         org.hdsl.studio.agent.McpClient mcp, String version) {}
}
