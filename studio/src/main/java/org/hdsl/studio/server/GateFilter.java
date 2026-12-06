package org.hdsl.studio.server;

import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.hdsl.studio.AuthGate;
import org.hdsl.studio.Identity;
import org.hdsl.studio.db.Db;

/**
 * The gate every /api/* request passes (docs/studio.md §1.2). Exempt: health
 * (the panel's readiness probe), and the auth endpoints themselves — setup only
 * answers while no account exists.
 */
public final class GateFilter implements Filter {

    private final AuthGate gate;

    public GateFilter(AuthGate gate) {
        this.gate = gate;
    }

    @Override
    public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        HttpServletRequest req = (HttpServletRequest) request;
        HttpServletResponse res = (HttpServletResponse) response;
        String path = req.getRequestURI();

        if (path.equals("/api/health")
                || path.startsWith("/api/webhooks/") // 回调走验签，不走会话（§2.4）
                || (path.equals("/api/appearance/background")
                    && "GET".equalsIgnoreCase(req.getMethod())) // 登录页要背景图
                || (path.startsWith("/api/appearance/avatar/")
                    && "GET".equalsIgnoreCase(req.getMethod()))) { // <img> 带不了鉴权头
            chain.doFilter(request, response);
            return;
        }
        if (path.startsWith("/api/auth/")) {
            // setup/login/me/logout 永远放行，但带着身份去——
            // 放行不等于不验，AuthServlet 的 me 就靠这个属性回答（§1.2）。
            Identity identity = gate.authenticate(req);
            if (identity != null) req.setAttribute("identity", identity);
            chain.doFilter(request, response);
            return;
        }

        Identity identity = gate.authenticate(req);
        if (identity == null) {
            Json.error(res, 401, "unauthorized", "未登录");
            return;
        }
        req.setAttribute("identity", identity);
        chain.doFilter(request, response);
    }

}
