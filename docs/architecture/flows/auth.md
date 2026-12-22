# 认证、开发者提权与 Agent 票据

这张图覆盖两条进入面板 HTTP API 的路：浏览器会话 Cookie，和 AI Agent 的 Bearer 票据。HTTP 请求经过 `AuthFilter`（agent 票据再做 scope 检查和自杀闸），敏感路由再过 `DeveloperGuardFilter`；`/ws/*` 的 WebSocket 升级例外由 Jetty 升级前处理器 `WsUpgradeAuthGate` 把关（见下方要点）。

```mermaid
sequenceDiagram
  autonumber
  participant B as 浏览器
  participant U as AuthService / UserStore
  participant D as DeveloperAuth / DeveloperElevation
  participant G as AuthFilter
  participant S as AgentScopes / PeerIdentity
  participant H as Servlet
  participant A as AuditLog

  B->>U: POST /api/auth/login
  U->>U: 校验密码 / 用户
  U-->>B: Set-Cookie hdsl_session_实例id_端口
  B->>U: GET /api/auth/status
  U-->>B: 已登录 / 首次设置状态
  B->>D: POST /api/developer/elevate（开发者密码）
  D-->>B: 提权会话（绑定当前 session token）
  B->>D: POST /api/developer/agent-token（面板签发）
  D-->>B: Bearer + scopes + expiresAt
  Note over B,D: Agent 也可用 Agent 密码走 POST /api/developer/agent-auth 换票

  Note over B,G: 浏览器带会话 Cookie；外部 Agent 带 Authorization: Bearer
  alt 浏览器会话 Cookie
    G->>U: 校验会话 Cookie（AuthService.verify）
    alt 会话无效或已注销
      G-->>B: 401 unauthorized
    else 会话有效
      G->>H: chain.doFilter（后续再过 DeveloperGuardFilter / E-Stop）
    end
  else 请求是 Bearer Agent 票据
    G->>D: agentGrant(token)
    alt 未知 / 过期 / 已撤销
      G-->>B: 401 unauthorized
    else 有效
      G->>G: 回环 / 远程会话规则
      alt 远程规则不满足
        G->>A: agent.denied
        G-->>B: 403 agent_loopback_only / agent_remote_session_required
      else 远程规则通过
        G->>S: forbidden(method, path)
        alt 路由对 Agent 关闭
          G->>A: agent.denied（route_closed）
          G-->>B: 403 agent_scope_denied
        else 路由允许
          G->>S: required(method, path)
          alt 缺少 scope
            G->>A: agent.denied（scope_denied）
            G-->>B: 403 agent_scope_denied
          else scope 足够
            G->>S: fatalTarget + PeerIdentity
            alt 目标是调用者自己的实例
              G->>A: self_operation_refused
              G-->>B: 409 self_operation_refused
            else 目标安全
              G->>H: chain.doFilter
              H->>A: 业务审计
              H-->>B: 200
            end
          end
        end
      end
    end
  end
```

## 关键点

- **公开路由**：`POST /api/auth/login`、`GET /api/auth/status`、`POST /api/auth/setup`、`GET /api/health`、`POST /api/developer/agent-auth`、`GET /api/crypto/password-key` 不需要会话；其余 `/api/*` 与 `/i/*` 默认要过 `AuthFilter`。`/ws/*` 升级由 `WsUpgradeAuthGate` 在升级前查会话 Cookie（`/ws/pi-native/*` 再查 E-Stop 与守卫，`/ws/terminal/{ticket}` 见下）。
- **终端 socket 是例外，但例外本身也是门**：`GET /ws/terminal/*` 在 `AuthFilter` 里被跳过，因为票据只能由终端握手自己校验——一次性 ticket **加上** 签发给它的会话 Cookie 或它点名的 Agent 授权（见 `TerminalWebSocket#onOpen`）。滤波层若先消费 ticket 就会把票作废。
- **两种凭据不互相提权**：Bearer 票据有自己的一套 scope，不会因为同时带了 Cookie 就扩大；Cookie 只作为远程 Agent 的第二个因子。
- **scope 判定**（`AgentScopes.required`）：

  | 路由 | scope |
  |---|---|
  | `GET` / `HEAD`（任何 `/api/*` 的默认落点） | `read` |
  | `/api/system/*` | `system` |
  | `/api/mc/*` | `mc` |
  | `/api/mc/instances/{id}/console/ticket` | `mc-console`（单独一类：拿到 ticket 等于拿到活终端） |
  | `/api/instances*` | `instances`；路径里带 `/plugins` 时是 `plugins` |
  | `/api/zcode/*`、`/api/brands/*`、`/api/tasks*` | `instances` |
  | `/api/plugins/*`、`/api/packs/*` | `plugins` |
  | `/api/accounts*`、`/api/models*`、`/api/settings*`、`/api/network*`、`/api/node*`、`/api/vendors*`、`/api/wallpapers*` | `config` |
  | `/api/bootstrap/*` | GET 走默认 `read`；`POST install` 未列 → 拒绝（浏览器侧由 `DeveloperGuardFilter` 的 instanceMutation 门把守） |
  | `/api/transcode/media/*` | `transcode-raw`（能枚举磁盘、拿原始 argv） |
  | 其余 `/api/transcode/*` | `transcode`（队列、预设、工具、质量评测） |
  | `/api/transcode/feature*`、`/api/transcode/settings*`、`/api/transcode/runtime/*` | `AgentScopes.forbidden` 直接拒绝（开关功能和无人值守策略只归操作员） |
  | `/api/rescue`、`/api/rescue/*` 与 `/api/pi-native`、`/api/pi-native/*` | `AgentScopes.forbidden` 直接拒绝（高权限/自驱动 Agent 面只归浏览器会话） |
  | `/api/chat/accounts/{a}/reasoning-test` | `chat-probe`（实测思考档位并写回能力库，不回显 key） |
  | 未列到的**非** `GET/HEAD` 路由（如 `POST /api/developer/*`、`/api/exports/*`、`/api/dsh/*` 的写操作） | 无 → 拒绝 |

- **`/i/*` 与 `/ws/*` 对 Agent 关闭**：这两类是浏览器通道（反代页面、事件流），`required` 对它们返回 `null`。唯一的终端通道是上面那条 ticket 路由。
- **默认拒绝**：`AgentScopes.required` 没覆盖的路由返回 `null`，`AuthFilter` 直接按拒绝处理；新路由不会自动对 Agent 开放。
- **会话 Cookie 按实例与端口命名**：每个安装有 `<data>/instance-id` 里的稳定 id，Cookie 名为 `hdsl_session_<id12>_<port>`，`SessionCookies.name()` 是唯一真源——WS 网关、终端、升级检查、`/plain` 都从它取名字，同一主机的两个面板不再互相覆盖登录。
- **明文下的证书引导例外**：TLS 未生效、且请求也没有可信反代声明 HTTPS 时，`DeveloperGuardFilter` 对 `/api/settings/{tls,certificates,acme}` 不做开发者第二因子检查（`DeveloperGuardFilter.tlsBootstrapPath`），否则明文面板没法完成第一次 TLS 启用。代价与撤销方式见 [../../security.md §2.10](../../security.md#210-证书acme-凭据与-sni)；启用 TLS 后恢复完整门禁。
- **自杀闸**：`PeerIdentity` 从内核连接信息推导调用者所在实例；无法定位时按保守策略处理（停、删、接管自己所在实例返回 `409 self_operation_refused`）。
- **开发者提权**：`DeveloperGuardFilter` 加在 `AuthFilter` 之后，负责终端、E-Stop、敏感设置等路由的二次确认；未登录仍应先得到 401，而不是 guard 的拒绝。`/i/*`、应急 Agent（`/rescue`、`/api/rescue/*`）与原生 Pi（`/pi`、`/api/pi-native/*`）在 `proxy` 及以上档位全部锁开发者提权。**WebSocket 升级不经过 servlet Filter**：`/i/*` 由 Jetty 核心 WS 升级处理器 `createRelay` 校验会话/E-Stop/守卫，面板自建的 `/ws`（含 `/ws/pi-native/{id}`）由升级前的 `WsUpgradeAuthGate` 处理器检查会话（`/ws/terminal/{ticket}` 靠一次性 ticket 在端点自验）；Pi 原生 WS 还在握手时检查 E-Stop 与 `developer_guard.scope.coversProxy()`。
- **审计**：放行和拒绝都写 `audit.jsonl`；Agent 请求记录 `agent:<label>`、scopes、grant id，不记录票据本身。
