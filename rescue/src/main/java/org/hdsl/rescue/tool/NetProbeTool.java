/*
 * HDSL Rescue
 * Copyright (C) 2026  HDSL-web contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.hdsl.rescue.tool;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.hdsl.rescue.core.Tool;
import org.hdsl.rescue.core.ToolContext;
import org.hdsl.rescue.core.ToolException;
import org.jetbrains.annotations.NotNullByDefault;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSession;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.URL;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/// Layered network reachability probe in pure JDK (DNS -> TCP -> TLS -> HTTP),
/// plus proxy environment vs Java property mismatch reporting.
@NotNullByDefault
public final class NetProbeTool implements Tool {

    @Override public String name() { return "net_probe"; }

    @Override public String description() {
        return "Probe network layers in pure Java (use when curl/nslookup/nc are missing or you need TLS/proxy detail): "
                + "action=dns (host resolution + timing + IPv4/IPv6), action=tcp (host+port connect result distinguishing "
                + "timeout vs refused vs unreachable), action=tls (TLS handshake, cipher, protocol and server certificate "
                + "subject/issuer/expiry-days/SANs), action=http (GET/HEAD to a URL reporting status, redirects and timing). "
                + "Every result includes proxyEnv (HTTP_PROXY/HTTPS_PROXY) vs Java proxy system properties so you can see "
                + "why curl works in shell while the panel itself fails. Use LoadTools to load first.";
    }

    @Override public JsonObject parametersSchema() {
        JsonObject p = new JsonObject();
        p.addProperty("type", "object");
        JsonObject props = new JsonObject();
        props.add("action", ToolSupport.prop("string", "dns | tcp | tls | http (default: tls if port=443 else tcp when port set, http when url set)"));
        props.add("host", ToolSupport.prop("string", "Target hostname or IP (required for dns/tcp/tls)"));
        props.add("port", ToolSupport.prop("number", "Target TCP port (default 443 for tls, 80/443 derived from url for http)"));
        props.add("url", ToolSupport.prop("string", "Full http(s) URL for action=http (or host+port auto-build)"));
        props.add("timeoutSeconds", ToolSupport.prop("number", "Per-step timeout seconds (default 10, max 30)"));
        return p;
    }

    @Override public boolean mutates() { return false; }

    @Override public String execute(JsonObject args, ToolContext ctx) throws ToolException {
        String urlRaw = ToolSupport.str(args, "url");
        String host = ToolSupport.str(args, "host");
        Integer portArg = args.has("port") && args.get("port").isJsonPrimitive()
                ? args.get("port").getAsInt() : null;
        String action = ToolSupport.str(args, "action");
        if (action == null || action.isBlank()) {
            if (urlRaw != null && !urlRaw.isBlank()) action = "http";
            else if (portArg != null) action = portArg == 443 ? "tls" : "tcp";
            else action = "dns";
        }
        action = action.trim().toLowerCase(Locale.ROOT);
        if (urlRaw != null && !urlRaw.isBlank() && (host == null || host.isBlank())) {
            try {
                URI u = URI.create(urlRaw);
                host = u.getHost();
                if (portArg == null) portArg = u.getPort() >= 0 ? u.getPort()
                        : "https".equalsIgnoreCase(u.getScheme()) ? 443 : 80;
            } catch (RuntimeException ignored) { }
        }
        int timeoutSec = Math.max(1, Math.min(30, (int) ToolSupport.intOr(args, "timeoutSeconds", 10)));
        int timeoutMs = timeoutSec * 1000;

        JsonObject out = new JsonObject();
        out.addProperty("action", action);
        JsonObject proxy = new JsonObject();
        for (String k : new String[]{"HTTP_PROXY", "HTTPS_PROXY", "http_proxy", "https_proxy", "NO_PROXY"}) {
            String v = System.getenv(k);
            if (v != null) proxy.addProperty("env:" + k, v);
        }
        for (String k : new String[]{"http.proxyHost", "http.proxyPort", "https.proxyHost", "https.proxyPort"}) {
            String v = System.getProperty(k);
            if (v != null) proxy.addProperty("java:" + k, v);
        }
        out.add("proxyConfig", proxy);

        try {
            switch (action) {
                case "dns" -> doDns(host, out);
                case "tcp" -> doTcp(host, portArg, timeoutMs, out);
                case "tls" -> doTls(host, portArg == null ? 443 : portArg, timeoutMs, out);
                case "http" -> doHttp(urlRaw, host, portArg, timeoutMs, ctx, out);
                default -> throw new ToolException("Unknown net_probe action: " + action
                        + ". Use dns, tcp, tls or http");
            }
        } catch (ToolException e) {
            throw e;
        } catch (Exception e) {
            out.addProperty("ok", false);
            out.addProperty("errorType", e.getClass().getSimpleName());
            out.addProperty("error", e.getMessage() == null ? e.toString() : e.getMessage());
        }
        return out.toString();
    }

    private static void doDns(String host, JsonObject out) throws ToolException {
        if (host == null || host.isBlank()) throw new ToolException("host is required for dns");
        long t0 = System.nanoTime();
        try {
            InetAddress[] addrs = InetAddress.getAllByName(host);
            out.addProperty("ok", true);
            out.addProperty("host", host);
            out.addProperty("resolveMs", (System.nanoTime() - t0) / 1_000_000L);
            JsonArray arr = new JsonArray();
            for (InetAddress a : addrs) {
                JsonObject o = new JsonObject();
                o.addProperty("address", a.getHostAddress());
                o.addProperty("family", a.getAddress().length == 4 ? "IPv4" : "IPv6");
                o.addProperty("siteLocal", a.isSiteLocalAddress());
                arr.add(o);
            }
            out.add("addresses", arr);
        } catch (IOException e) {
            out.addProperty("ok", false);
            out.addProperty("resolveMs", (System.nanoTime() - t0) / 1_000_000L);
            out.addProperty("error", e.getMessage());
        }
    }

    private static void doTcp(String host, Integer port, int timeoutMs, JsonObject out) throws ToolException {
        if (host == null || host.isBlank()) throw new ToolException("host is required for tcp");
        if (port == null || port < 1 || port > 65535) throw new ToolException("valid port (1-65535) is required for tcp");
        long t0 = System.nanoTime();
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress(host, port), timeoutMs);
            out.addProperty("ok", true);
            out.addProperty("remoteAddress", String.valueOf(s.getInetAddress().getHostAddress()));
            out.addProperty("connectMs", (System.nanoTime() - t0) / 1_000_000L);
        } catch (SocketTimeoutException e) {
            out.addProperty("ok", false);
            out.addProperty("failureStage", "connect_timeout");
            out.addProperty("elapsedMs", (System.nanoTime() - t0) / 1_000_000L);
            out.addProperty("error", "Connection timed out after " + timeoutMs + " ms (likely firewall drop / unreachable route)");
        } catch (IOException e) {
            out.addProperty("ok", false);
            out.addProperty("failureStage", "connect_failed");
            out.addProperty("elapsedMs", (System.nanoTime() - t0) / 1_000_000L);
            String msg = String.valueOf(e.getMessage());
            out.addProperty("error", msg);
            out.addProperty("hint", msg.contains("refused") || msg.contains("拒绝")
                    ? "TCP actively refused: host reachable, but nothing listening on port " + port
                    : "TCP connect failed at network layer");
        }
    }

    private static void doTls(String host, int port, int timeoutMs, JsonObject out) throws Exception {
        if (host == null || host.isBlank()) throw new ToolException("host is required for tls");
        long t0 = System.nanoTime();
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(null, new TrustManager[]{new X509TrustManager() {
            @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
            @Override public void checkClientTrusted(X509Certificate[] chain, String authType) { }
            @Override public void checkServerTrusted(X509Certificate[] chain, String authType) { }
        }}, new java.security.SecureRandom());
        SSLSocketFactory sf = ctx.getSocketFactory();
        try (SSLSocket sock = (SSLSocket) sf.createSocket()) {
            sock.connect(new InetSocketAddress(host, port), timeoutMs);
            sock.setSoTimeout(timeoutMs);
            try {
                sock.startHandshake();
            } catch (javax.net.ssl.SSLHandshakeException e) {
                out.addProperty("ok", false);
                out.addProperty("failureStage", "tls_handshake");
                out.addProperty("elapsedMs", (System.nanoTime() - t0) / 1_000_000L);
                out.addProperty("error", e.getMessage());
                out.addProperty("hint", "Certificate chain untrusted or handshake rejected (self-signed/expired/wrong SNI?)");
                return;
            }
            SSLSession session = sock.getSession();
            out.addProperty("ok", true);
            out.addProperty("protocol", session.getProtocol());
            out.addProperty("cipherSuite", session.getCipherSuite());
            out.addProperty("handshakeMs", (System.nanoTime() - t0) / 1_000_000L);
            Certificate[] chain = session.getPeerCertificates();
            JsonArray certs = new JsonArray();
            long now = System.currentTimeMillis();
            for (Certificate c : chain) {
                if (c instanceof X509Certificate x) {
                    JsonObject o = new JsonObject();
                    o.addProperty("subject", x.getSubjectX500Principal().getName());
                    o.addProperty("issuer", x.getIssuerX500Principal().getName());
                    o.addProperty("notBefore", x.getNotBefore().toString());
                    o.addProperty("notAfter", x.getNotAfter().toString());
                    long days = (x.getNotAfter().getTime() - now) / 86_400_000L;
                    o.addProperty("expiresInDays", days);
                    o.addProperty("expired", days < 0);
                    JsonArray sans = new JsonArray();
                    try {
                        var names = x.getSubjectAlternativeNames();
                        if (names != null) for (var n : names) {
                            if (n.size() >= 2) sans.add(String.valueOf(n.get(1)));
                        }
                    } catch (Exception ignored) { }
                    o.add("san", sans);
                    certs.add(o);
                }
            }
            out.add("certificates", certs);
        }
    }

    private static void doHttp(String urlRaw, String host, Integer port, int timeoutMs, ToolContext toolCtx, JsonObject out)
            throws Exception {
        String target;
        if (urlRaw != null && !urlRaw.isBlank()) target = urlRaw;
        else {
            if (host == null || host.isBlank()) throw new ToolException("url or host is required for http");
            int p = port != null ? port : 80;
            target = (p == 443 ? "https://" : "http://") + host + (p == 443 || p == 80 ? "" : ":" + p) + "/";
        }
        URI current = URI.create(target);
        if (!"http".equalsIgnoreCase(current.getScheme()) && !"https".equalsIgnoreCase(current.getScheme())) {
            throw new ToolException("Only http/https URLs are supported");
        }
        JsonArray hops = new JsonArray();
        long tStart = System.nanoTime();
        for (int hop = 0; hop <= 5; hop++) {
            if (toolCtx.isCancelled()) {
                out.addProperty("ok", false);
                out.addProperty("error", "cancelled");
                return;
            }
            HttpURLConnection conn = (HttpURLConnection) new URL(current.toString()).openConnection();
            try {
                conn.setInstanceFollowRedirects(false);
                conn.setConnectTimeout(timeoutMs);
                conn.setReadTimeout(timeoutMs);
                conn.setRequestMethod("GET");
                conn.setRequestProperty("User-Agent", "HDSL-Rescue-NetProbe/1.0");
                conn.setRequestProperty("Range", "bytes=0-1023");
                long t0 = System.nanoTime();
                int code = conn.getResponseCode();
                long ms = (System.nanoTime() - t0) / 1_000_000L;
                JsonObject h = new JsonObject();
                h.addProperty("url", current.toString());
                h.addProperty("status", code);
                h.addProperty("ms", ms);
                String loc = conn.getHeaderField("Location");
                if (loc != null) h.addProperty("location", loc);
                hops.add(h);
                if (code >= 300 && code < 400 && loc != null && hop < 5) {
                    current = current.resolve(loc);
                    conn.disconnect();
                    continue;
                }
                out.addProperty("ok", code >= 200 && code < 400);
                out.addProperty("httpStatus", code);
                out.addProperty("statusMeaning", explainHttpStatus(code));
                out.addProperty("totalMs", (System.nanoTime() - tStart) / 1_000_000L);
                out.addProperty("server", String.valueOf(conn.getHeaderField("Server")));
                out.addProperty("contentLength", conn.getContentLengthLong());
                out.add("redirects", hops);
                // Drain at most a tiny error snippet to read the server's reason message without downloading bodies.
                try (var in = code >= 400 ? conn.getErrorStream() : null) {
                    if (in != null) {
                        byte[] buf = in.readNBytes(512);
                        out.addProperty("errorBodyPreview", new String(buf, java.nio.charset.StandardCharsets.UTF_8));
                    }
                }
                conn.disconnect();
                return;
            } catch (SocketTimeoutException e) {
                conn.disconnect();
                out.addProperty("ok", false);
                out.addProperty("failureStage", "http_timeout");
                out.addProperty("error", e.getMessage());
                out.add("redirects", hops);
                return;
            }
        }
        out.addProperty("ok", false);
        out.addProperty("error", "redirect limit (5) exceeded");
        out.add("redirects", hops);
    }

    private static String explainHttpStatus(int code) {
        if (code == 401 || code == 403) return "Endpoint reachable, authentication rejected (API key invalid/expired or insufficient scope)";
        if (code == 404) return "Endpoint reachable, path/model not found (check baseUrl path and model id)";
        if (code == 429) return "Endpoint reachable but rate-limited / quota exceeded";
        if (code >= 200 && code < 300) return "Success — network, TLS and HTTP all working";
        if (code >= 500) return "Upstream server error (reachable, backend failing)";
        return "HTTP status " + code;
    }
}
