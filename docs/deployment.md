# HDSL-web 部署细节

面向「已经跑起来，准备接到公网或长期运行」的场景。快速开始与配置字段见 [../README.md](../README.md)。

- [1. 再套一层反向代理（nginx / Caddy）](#1-再套一层反向代理nginx--caddy)
- [2. TLS 证书轮换](#2-tls-证书轮换)
- [3. 备份与恢复](#3-备份与恢复)
- [4. 多架构构建（buildx）](#4-多架构构建buildx)
- [5. 升级与回滚](#5-升级与回滚)
- [6. 运行期下载源（面板设置）](#6-运行期下载源面板设置)
- [7. 自签证书与容器健康检查（`Invalid SNI`）](#7-自签证书与容器健康检查invalid-sni)
- [8. 宿主 inotify 配额（多实例）](#8-宿主-inotify-配额多实例)
- [9. 用 IP 直连（没有域名、没有反代）](#9-用-ip-直连没有域名没有反代)

---

## 1. 再套一层反向代理（nginx / Caddy）

HDSL-web 自带边缘代理、自带证书，可以不用外层代理直接对公网。
但如果你已经有一台 nginx/Caddy（共享 443、统一证书、统一日志），把它放在前面也完全支持。

### 唯一的硬约束：`Host` 必须原样透传

dsh 的浏览器信任栅栏会比较 `Origin` 与 `Host`（以及 `--trusted-host` 白名单，**无通配符**）。
外层代理如果把 `Host` 改写成 `127.0.0.1:3080`，请求会直接被 dsh 以 **403** 拒绝。
`proxy_pass http://127.0.0.1:3080;` 在 nginx 里**默认就会改写 Host**（改成 `$proxy_host`），
所以必须显式写出来。

同时把反代后的公网地址写进 `server.yaml`：

```yaml
public_base_url: https://dsh.example.com
```

HDSL-web 用它给自签证书加 SAN，并在启动 dsh 实例时传 `--trusted-host dsh.example.com`。

### 先定一件事：谁终结 TLS

两条路都支持，但**只能选一条**。混着来就是下面这类事故的根源。

| | A. 外层代理终结（推荐：已有 nginx/Caddy、共享 443） | B. 面板自己终结 |
|---|---|---|
| 证书在谁手里 | nginx/Caddy（Let's Encrypt 等） | HDSL-web（`server.yaml` 的 `https.*`，或面板「设置 → HTTPS 证书」上传 / 生成自签） |
| 面板的 `https.enabled` | **保持 `false`** | `true` |
| `https.trust_forwarded_proto` | **`true`**（否则面板以为自己在 HTTP 上） | 不需要 |
| `proxy_pass` 指向 | `http://127.0.0.1:3080` | `https://127.0.0.1:3080` + `proxy_ssl_verify off;`（自签/内网证书） |
| 面板的 `https.redirect_http` | **必须关闭**（80 归 nginx，别抢） | 不需要（跳转由 nginx 做） |

三条铁律，占一条就可能出现「明明配了 HTTPS，还是走 HTTP」：

1. **只让一方终结 TLS**。nginx 已经 `listen 443 ssl` 了，面板就不要再开 `https.enabled`；
   反过来面板开了 HTTPS，`proxy_pass` 就必须写 `https://`，不能还写 `http://`。
2. **`proxy_pass` 的协议和端口必须等于面板真实监听的**。默认是 `127.0.0.1:3080`——写成
   `http://127.0.0.1:80` 是常见错误：80 通常是 nginx 自己的明文入口，请求要么打到别的站点、
   要么循环回自己，要么 502。面板换过 `HDSL_PORT`/`port` 时这里也要跟着改。
3. **子路径挂载（`/hdsl/`）必须剥前缀**：`proxy_pass http://127.0.0.1:3080/;` 结尾那个
   斜杠就是"剥掉 location 前缀"。漏了它，面板收到的是 `/hdsl/api/health`，直接 404。

### A. nginx 终结 TLS（面板纯 HTTP）

面板侧（`<HDSL_DATA>/server.yaml`，或环境变量）：

```yaml
https:
  enabled: false              # 证书在 nginx，面板不碰
  trust_forwarded_proto: true # 让面板认 X-Forwarded-Proto: https
network:
  trusted_proxies: ["127.0.0.1", "::1"] # 同机反代：安全判定按真实客户端，而不是按 127.0.0.1
```

`network.trusted_proxies` 只管**客户端地址**，与 `trust_forwarded_proto` 管**协议**是两件事。
不配它，反代后所有外部请求在面板眼里都是本机：agent 的 loopback 限制失效、开发者守卫的
明文升级不触发、登录节流变成全站共享预算。只在面板确实只经这些反代暴露时配置；
直连暴露时配置它反而会让客户端伪造 `X-Forwarded-For` 绕过限制。

nginx，**根路径挂载**：

```nginx
map $http_upgrade $connection_upgrade {
    default upgrade;
    ''      close;
}

server {
    listen 80;
    server_name dsh.example.com;
    return 308 https://$host$request_uri;      # 80 只做跳转
}

server {
    listen 443 ssl;
    http2 on;
    server_name dsh.example.com;

    ssl_certificate     /etc/nginx/certs/fullchain.pem;
    ssl_certificate_key /etc/nginx/certs/privkey.pem;

    client_max_body_size 210m;                 # 整合包上传上限 200 MiB

    location / {
        proxy_pass http://127.0.0.1:3080;      # 面板的真实地址：不是 :80，也不是 https://
        proxy_http_version 1.1;
        proxy_set_header Host $http_host;      # 必须原样透传（dsh 的信任栅栏会比对 Origin/Host）
        proxy_set_header X-Real-IP $remote_addr;
        proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;
        proxy_set_header X-Forwarded-Proto $scheme;

        proxy_set_header Upgrade $http_upgrade;
        proxy_set_header Connection $connection_upgrade;
        proxy_read_timeout 3600s;
        proxy_send_timeout 3600s;
        proxy_buffering off;                   # SSE 与流式输出不要缓冲
    }
}
```

nginx，**子路径挂载 `/hdsl/`**（面板侧设 `HDSL_BASE_PATH=/hdsl`）：

```nginx
server {
    listen 443 ssl;
    http2 on;
    server_name dsh.example.com;
    ssl_certificate     /etc/nginx/certs/fullchain.pem;
    ssl_certificate_key /etc/nginx/certs/privkey.pem;
    client_max_body_size 210m;

    location /hdsl/ {
        proxy_pass http://127.0.0.1:3080/;     # 结尾斜杠 = 剥掉 /hdsl 前缀
        proxy_http_version 1.1;
        proxy_set_header Host $http_host;
        proxy_set_header X-Forwarded-Proto $scheme;
        proxy_set_header Upgrade $http_upgrade;
        proxy_set_header Connection $connection_upgrade;
        proxy_read_timeout 3600s;
        proxy_buffering off;
    }
}
```

子路径形态下面板自己会带着 `/hdsl` 生成链接、静态资源、`/ws` 和 `/ws/terminal/*`，
nginx 只需要**剥前缀 + 透传升级头**，不需要额外 rewrite。`/i/<id>/` 实例页也在同一个
location 下，同样自动适用。

### B. 面板自己终结 TLS（自签或上传证书）

面板侧：

```yaml
https:
  enabled: true
  # 方式 A：上传证书（面板「设置 → HTTPS 证书」会回写这段）
  cert_file: certs/fullchain.pem
  key_file:  certs/privkey.pem
  # 方式 B：不配证书，首启自动生成自签（SAN 已含 public_base_url 与所有网卡地址）
  redirect_http: false        # 80 交给 nginx，别让面板也去监听 80
```

nginx 到面板这一段也要说 TLS（`proxy_ssl_verify off` 是因为上游是自签/内网证书，
身份由内网保证）：

```nginx
location /hdsl/ {
    proxy_pass https://127.0.0.1:3080/;   # 注意：https，不是 http；端口仍是 3080
    proxy_ssl_verify off;
    proxy_http_version 1.1;
    proxy_set_header Host $http_host;
    proxy_set_header Upgrade $http_upgrade;
    proxy_set_header Connection $connection_upgrade;
    proxy_read_timeout 3600s;
    proxy_buffering off;
}
```

这种拓扑下 `trust_forwarded_proto` 不需要开：面板自己就在讲 TLS。也不要再在面板里
「生成自签名证书」——如果开了 `trust_forwarded_proto` 又想生成自签，后端会用 409
`tls_terminated_upstream` 拒绝，免得把「代理 → 面板」这段改成 TLS 之后反代连不上。

### Caddy（更少的坑：默认透传 Host）

外层终结 TLS：

```caddyfile
dsh.example.com {
    encode zstd gzip
    reverse_proxy 127.0.0.1:3080 {
        header_up Host {host}
        flush_interval -1          # SSE 立即刷新
    }
}
```

Caddy 自动签发/续期证书，面板侧按 A 配置（`https.enabled: false` +
`trust_forwarded_proto: true`）。子路径挂载用 `handle_path /hdsl/*`（`handle_path` 会剥前缀）：

```caddyfile
dsh.example.com {
    handle_path /hdsl/* {
        reverse_proxy 127.0.0.1:3080
    }
}
```

### 排错对照表

| 症状 | 多半是 |
|---|---|
| `/hdsl/api/health` 直接 404 | 反代没剥前缀（`proxy_pass` 少了结尾斜杠），或面板没设 `HDSL_BASE_PATH` |
| 浏览器打开是 `http://`，证书没生效 | nginx 的 80 段没有 `return 308 https://…`；或者 `proxy_pass` 写成了 `http://127.0.0.1:80` 打到了明文入口 |
| `curl https://…` 报 502 / 连不上 | `proxy_pass` 的协议或端口和面板不一致：面板开了 HTTPS 但写的是 `http://`，或端口不是 3080 |
| 面板自己的自签证书在浏览器里报错，同时 nginx 也有证书 | 两个 HTTPS 叠着用了：要么让 nginx 终结（面板关 HTTPS），要么让面板终结（nginx 用 `https://` + `proxy_ssl_verify off`） |
| 页面能用，但状态不刷新、终端连不上 | 没透传 `Upgrade`/`Connection` |
| 终端与开发者模式报 403 `insecure_transport` | 反代终结了 TLS 但没发 `X-Forwarded-Proto`，或面板没开 `trust_forwarded_proto` |
| 实例网页突然要开发者密码 | 面板开了开发者守卫（`developer_guard.scope`），这是预期；要么在开发者页提权，要么把作用域调回 `off` |
| 实例网页 / 终端全部 503 `emergency_stop` | 有人按了紧急停机；冷却 1 小时或重启面板进程/容器，之后在开发者页解除 |
| 同域名不同端口登录互相挤掉 | Cookie 不区分端口，旧版都叫 `hdsl_session`；新版按实例 id + 端口命名（`hdsl_session_<id12>_<port>`），两个面板的会话互不覆盖。升级后重新登录一次 |
| 同域名同端口不同子路径登录互相挤掉 | 旧版 `Path=/` 互相覆盖；新版按挂载点收敛，Cookie 的 `Path` 是挂载点本身 |
| `Set-Cookie` 里是 `Path=/hdsl` | 正常：会话 Cookie 跟着挂载点走，两个面板互不覆盖 |
| `Set-Cookie` 的名字不是 `hdsl_session` | 正常：名字带实例 id 和端口（如 `hdsl_session_a1b2c3d4e5f6_3080`），这是不同面板/不同端口互不干扰的隔离键 |

### 验收命令

```bash
# 1) 面板活着，且经过反代可达（子路径时要带前缀）；返回体里的 instance 是面板实例 id
curl -sS https://dsh.example.com/hdsl/api/health

# 2) 80 是否只做跳转（期望 308 / 301，Location 是 https）
curl -sSI http://dsh.example.com/hdsl/api/health | head -3

# 3) 登录后的 Cookie（期望名字形如 hdsl_session_<id12>_<port>，Path=/hdsl）
curl -sS -D- -o /dev/null https://dsh.example.com/hdsl/api/auth/login   -H 'Content-Type: application/json'   -d '{"username":"admin","password":"<口令>"}' | grep -i '^set-cookie'

# 4) WebSocket 能不能升级（没有会话 cookie 时会被拒，但能看出路由到了面板而不是别的站点）
curl -sS -i -N https://dsh.example.com/hdsl/ws   -H 'Connection: Upgrade' -H 'Upgrade: websocket'   -H 'Sec-WebSocket-Version: 13'   -H 'Sec-WebSocket-Key: x3JJHMbDL1EzLkh9GBhXDw==' | head -1
```

### 端口与可达性

- 面板：容器内 `3080`，HTTPS 开启时同端口直接说 TLS（`redirect_same_port` 默认开：同一端口
  收到明文请求会 308 跳到 https）。
- dsh 实例：容器内回环 `3081–4081`，**只监听回环、不要发布**，一切经 `/i/<id>/` 走 3080。
- MC 服务端：**默认一个游戏端口都不发布**。它说的是二进制 TCP，反代帮不上忙，要玩就得把
  宿主端口映射进来，而且 **容器内端口必须等于该实例的 `server-port`**（面板分配范围见
  `mc.port_start` / `mc.port_end`，默认 `25565–25665`）。多实例就是多行。三种开法：
  - `docker-install.sh` 交互时问一次（回车 = 不开），或 `--mc-ports 25565-25575`；
  - compose 里按实例加 `- "25565:25565"`（`docker-compose.override.yml` 是留给这种本机差异的）；
  - 已经起好的容器：`docker run` 那行改不了，只能 `./docker-install.sh --recreate` 重来。
- `https.redirect_http: true` 会让面板额外监听 `redirect_port`（默认 80）做 308→HTTPS 跳转；
  **外层代理已经占着 80 时不要开它**，否则两个进程抢同一个端口。跳转交给 nginx 更省事。


### 容器侧建议

```yaml
services:
  hdsl-web:
    # 只发布到宿主机回环，公网入口交给外层代理
    ports:
      - "127.0.0.1:3080:3080"
    environment:
      HDSL_BIND_HOST: "0.0.0.0"   # 容器内仍需 0.0.0.0 才能被宿主 127.0.0.1 映射访问
    volumes:
      # MC 服务端的存档与服务端程序（docs/minecraft.md §7）。不挂这个，
      # 重建容器就等于删世界——世界是这里唯一不可再生的数据。
      - hdsl-mc:/home/hdsl/mc
```

### 源码部署：`docker-install.sh`

仓库根目录的向导脚本把上面这些事问一遍（数据目录、工作区、MC 数据、**MC 端口**、面板端口、
绑定地址、镜像源），然后在原地 `docker build` + `docker run`。它不依赖 compose，适合 NAS 这类
只装了 docker 的机器。五条容易踩的规则由它代劳：

| 规则 | 为什么 |
|---|---|
| 宿主目录的属主由容器入口校正 | 入口每次启动把 `/data`、`/home/hdsl`（含 `workspace`、`mc` 两个挂载点）交给 uid 1000，再把 `auth/`、`certs/`、`logs/`、`server.yaml` 收回 root；脚本自己不再做整卷 chown（那会把秘密交回去） |
| 端口内外同号 | `HDSL_PORT` 同时决定端口映射、容器内监听和 healthcheck，只改宿主侧会得到「running 但一直 unhealthy」 |
| 工作区只能挂到 `/home/hdsl/workspace` | 挂 `/home/hdsl` 整层会盖掉 entrypoint 每次启动重写的 pnpm 配置；不挂则重建容器时工作区里的文件会丢 |
| MC 默认挂到 `/home/hdsl/mc`（`volume:hdsl-mc`） | 世界存档与 `server.jar` 在那儿；不挂 = 存档随容器一起没。`--mc /srv/mc` 换成宿主目录，`--mc none` 明确不挂 |
| **MC 端口默认不发布** | 开服是暴露面。要开就在配置里填 `25565`（或 `25565-25575`），或者 `--mc-ports 25565`；宿主与容器同号，实例的 `server-port` 要跟它一致 |
| **JVM 堆自适应 + 可配置内存上限** | 默认传 `HDSL_JAVA_HEAP_MAX=2g` 且不再硬写 `JAVA_OPTS=-Xmx1g`，由镜像入口按容器 cgroup 内存收缩堆；`--heap-max 4g` 改堆封顶，`--memory 8g` 加 `docker run --memory` 容器内存硬上限，`--java-opts "..."` 显式指定 `JAVA_OPTS`（含 `-Xmx` 时以它为准）。旧版脚本写的 `JAVA_OPTS=-Xmx1g` 在重跑 `--recreate` 时会自动清掉 |

同名容器已存在时它先问「重启 / 重建容器（不重编）/ 重新构建镜像」，不会静默覆盖；
`--yes` 加参数即可非交互执行，`--dry-run` 只打印计划。

**先体检**：`./docker-install.sh --doctor` 不改任何东西，只把 docker / 守护进程 / buildx /
compose / 磁盘 / 面板端口 / MC 端口逐条列出来，缺什么就给这台机器上能用的那条命令。
「照着提示做完还是跑不通」多半是提示缺了一步——Ubuntu 的 `docker.io` 不带 buildx 就是
典型，所以提示是按本机包管理器现算的。

> 仓库里这个脚本的权限位曾经记成 `100644`，新克隆下来 `./docker-install.sh` 会直接
> `Permission denied`。如果你的克隆早于这一版，先 `chmod +x docker-install.sh`。

---

## 2. TLS 证书轮换

证书与凭据的存放位置：

| 文件 | 来源 |
|---|---|
| `/data/certs/registry.json` | 证书注册表：主域名分组、每张证书的 `active`、ACME 设置（0600） |
| `/data/certs/<id>/fullchain.pem`、`privkey.pem` | 每张受管证书的 PEM 与私钥（0600） |
| `/data/certs/self-signed.pem`、`self-signed-key.pem` | 首启自动生成（`https.enabled: true` 且未配证书） |
| `/data/certs/uploaded.pem`、`uploaded.key` | 旧版上传的 PEM（仅在没有 registry 时沿用） |
| `/data/certs/uploaded.p12` | 旧版上传的 PKCS#12（旧加载顺序里优先级最高，registry 接管后不再参与选择） |
| `/data/certs/acme/fullchain.pem`、`privkey.pem` | 旧版 ACME 结果；升级迁移后保留，但不再自动续期 |
| `/data/auth/acme.json` | DNS provider token / AccessKey 与 CA EAB 凭据（0600 root） |

> v0.6.93 起，只要 `certs/registry.json` 存在，实际生效的证书就由注册表里的 `active`
> 决定；旧的 `https.pkcs12_file` / `cert_file` / `https.acme` 只在迁移时读取。

### 面板上传：热切换，不重启

「设置 → TLS 证书」上传 PEM（证书链 + 私钥）或 `.p12`（+ 口令）。服务器会：

1. 把选择写回 `/data/server.yaml`（`https.enabled: true` + 对应文件键，并清掉另一种类型的键，避免旧 `pkcs12_file` 盖住新 PEM）；
2. 已经在 HTTPS → `SslContextFactory.reload()`，**新证书立即生效，连接不断**；
3. 还是 HTTP → 运行时把明文连接器换成 TLS 连接器（同主机同端口）；
4. 切换失败 → 回滚成明文，响应带 `restartRequired: true`；`server.yaml` 已经写好，**重启容器即生效**。

### 明文第一次启用 TLS 的 bootstrap 例外

**当前连接器不是 TLS（TLS 未生效）时，证书路由不要求开发者第二因子。** 这是为了在明文
面板上先配置证书/CA、完成第一次 TLS 启用而刻意保留的**便利取舍**，不是因为提权离不开
HTTPS——明文下 `POST /api/developer/password` 与 `/api/developer/elevate` 都可直接
使用。带着登录会话，明文下可以：

- `GET /api/settings/tls`、`/api/settings/certificates`、`/api/settings/acme` 读取证书与 ACME 状态
  （过滤器豁免名单里另有 `dns-credentials`，但当前没有对应路由）；
- `POST /api/settings/tls`（PEM / PKCS#12）或 `POST /api/settings/tls/self-signed`
  上传/生成证书并当场切到 HTTPS。

代价：**明文暴露给不可信网络时，这些路由只要求登录会话，不再要求开发者第二因子**。
接口层面并不一致：`/api/settings/certificates*` 的上传/签发/切换与 ACME 配置/凭据写入
仍会因明文被 servlet 以 `tls_required` 拒绝，但读取与 `POST /api/settings/tls` /
`/tls/self-signed` 不受第二因子保护。完整契约见
[security.md §2.10](security.md#210-证书acme-凭据与-sni)。启用 HTTPS 后例外自动失效。
若不需要这个便利，也可以恢复无条件提权（移除该豁免）。

可执行验收（用临时面板；`<jar>` 换成 `build/libs/hdsl-web-0.7.30.jar`）：

```bash
# 明文 + 已设开发者密码 + developer_guard=all：
# 未提权的 ACME 读取被允许，且不影响其它 gated 设置（仍 403）
HDSL_SMOKE_HTTPS=false ./scripts/security-smoke.sh <jar>   # 期望 PASS

# 启用 TLS 后：同一读取在未提权时必须 403，且凭证写入走完整 HTTPS 门禁
HDSL_SMOKE_HTTPS=true ./scripts/security-smoke.sh <jar>    # 期望 PASS
```

脚本会断言明文分支的这条 `200` 与 HTTPS 分支的 `403`；两者的差别就是 bootstrap 例外
生效与失效的分界。

### ACME 自动签发与续期（DNS-01）

面板内置 ACME，默认关闭；启用后自己签发和续期，不需要 certbot，也不需要开放 80 端口。

- 入口：设置 →「HTTPS 证书」→ ACME，或直接写 `server.yaml` 的 `https.acme`。
- 已实现的 DNS provider：Cloudflare、阿里云 DNS、DNSPod（旧版 `id,token`）、
  腾讯云 DNSPod API 3.0（SecretId/SecretKey + TC3-HMAC-SHA256）、GoDaddy、
  DigitalOcean、Vultr。华为云、Route 53、Namecheap、Gandi、Porkbun、RFC 2136、
  acme-dns 出现在列表里但尚未实现，选了会 400。
- 每家 provider 的凭据类型不同（Token / AccessKey / SecretId+SecretKey），
  添加凭证时页面会显示「去哪申请 + 最小权限」的说明；保存前可用「测试凭证」
  做一次只读校验，提前暴露凭据类型错误或权限不足。
- CA：Let's Encrypt（含 staging）、ZeroSSL、Google Trust Services、Buypass、
  HARICA、SSL.com、自定义 ACME 目录；通配符靠 DNS-01，必须用支持通配符的 CA。
- 只支持 DNS-01：不需要公网 80/443 入站，但需要能出站访问 CA 与 DNS provider API，
  并且域名在所选 provider 的 zone 里。`domains` 留空时从 `public_base_url` 取主机名。
- 凭据：DNS token / AccessKey 存在 `<data>/auth/acme.json`（0600 root），**不进
  `server.yaml`、不回显 API**；CA 的 EAB 也在这里。备份 `/data` 时它是敏感数据。
- 建议先用 staging（`use_staging: true`）跑通，再切生产；`POST /api/settings/acme/issue`
  是异步的，立即返回，DNS-01 挑战在后台跑，状态看 `GET /api/settings/acme`。
- 证书管理（设置 → HTTPS 证书 → 证书管理）按**主域名**分组：一个主域名下可以有多张证书，
  默认一张 ACME 自动续期证书；子域名只是这张证书的成员，增删后提示「待重新签发」，由用户
  手动触发。列表里能看到每张证书覆盖的域名、来源、到期和当前是否生效；上传的证书会作为
  同组的一张「备用」出现，可以在列表里切成当前使用。注册表在
  `<data>/certs/registry.json`（0600），私钥在 `<data>/certs/<id>/privkey.pem`（0600）。
- DNS 凭证只保存 Secret（AccessKey / Token），**不保存 zone**：签发时自动把证书的主域名
  当作 zone，同一个凭证可以服务多个主域名。凭据校验失败、修改权限不足的报错会直接显示
  在签发弹窗里。
- **staging 证书不要让浏览器访问**：staging 证书不被浏览器信任，设为某个主域名的默认后
  面板会被拦截。默认策略是「staging 签发的证书不会自动成为默认」，手动切换也会二次确认。
  万一已经切过去了：用局域网地址进来切回可信证书；或者停容器，把
  `certs/registry.json` 里那张 staging 证书的 `"active"` 改成 `false`、可信那张改成
  `true`，再启动。
- 升级时会自动迁移：`https.acme` 变成一张 ACME 证书，`https.pkcs12_file` / `cert_file`
  导出成一张上传证书；迁移后旧证书文件保留，新的自动续期只由证书列表管理，不会再出现
  「每次重启都重签一张」。
- DNS-01 会等 TXT 记录在解析器里可见（最多 3 分钟）。系统解析器 20 秒仍看不到时，
  会用 223.5.5.5 / 1.1.1.1 / 8.8.8.8 复核——容器内置 DNS 与家用路由的负缓存是
  “记录明明写进去了却一直说不可见”的常见原因。签发失败也会删掉自己写的 TXT；
  只有 provider 拒绝删除时才需要去控制台手工清理。
- 失败不会删旧证书：当前自签或已上传的证书继续服务，错误写进状态与审计；
  续期在到期前 `renew_before_days`（7–60）触发。
- 签发结果写入注册表对应的 `/data/certs/<id>/fullchain.pem` 与 `privkey.pem`；加载/
  热切换走上传证书同一条路径。旧的 `/data/certs/acme/*` 只用于迁移兼容。
  写配置/凭据要求 HTTPS + 开发者提权；写凭据还要面板密码二次确认。
  裸 HTTP 下 ACME 接口返回 `tls_required`。

最小配置：

```yaml
https:
  enabled: true
  acme:
    enabled: true
    ca: letsencrypt
    email: admin@example.com
    domains: [dsh.example.com, "*.dsh.example.com"]
    provider: cloudflare
    renew_before_days: 30
    use_staging: true
    accept_terms: true
```

DNS token 通过面板写入（不要写进 YAML）：

```bash
# 登录、提权后
curl -k -b cookie -X PUT https://panel/api/settings/acme/credentials \
  -H 'Content-Type: application/json' \
  -d '{"provider":"cloudflare","dns":{"apiToken":"…"},"panelPassword":"…"}'
```

> 仍然推荐外层反代终结 TLS 的部署；ACME 是给「面板自己对外」或「没有 Caddy」的场景。
> 真实签发前先读 [`security.md` §6.1](security.md)：DNS token 泄漏等于域名被接管。

### 证书管理：多主域名、多证书与 SNI（v0.6.93）

「设置 → HTTPS 证书 → 证书管理」是这一版的主入口。它不再把证书当成一个全局开关：

- **按主域名分组**：一个主域名（例如 `example.com`）下可以有多张证书——默认一张 ACME，
  上传的 PEM/PKCS#12 作为同组备用。列表显示覆盖的域名、来源、到期、是否当前使用；
  子域名只是成员，增删成员后提示「待重新签发」，由用户手动触发。
- **每个主域名各选一张默认证书**：`certs/registry.json` 里的 `active` 是每个主域名各一份，
  不再全局只有一张。多个主域名同时存在时，Jetty 按 SNI 返回各自的证书；首次签发的证书
  自动成为该主域名的默认。
- **申请与上传**：申请证书时按填写的完整域名自动归入主域名；上传已签发证书同样自动归组。
  两者都支持手动指定主域名：已有就并入，新的就单独成组；手动指定覆盖不了证书里的域名时
  退回自动分析。
- **总览与详情**：顶部总览显示主域名/证书/覆盖域名数量、30 天内到期数量、每个主域名的
  当前默认证书、最近一次签发结果与下次检查时间。点选某张证书，下方显示 Subject、Issuer、
  SAN、到期时间与 SHA-256 指纹（从该证书自己的文件解析）。
- **staging 保护**：staging 证书不会自动成为默认，手动切换会二次确认，列表标 `staging`。
  万一已经切到 staging：用局域网地址进入切回可信证书；或停容器，把 `certs/registry.json`
  里那张 staging 的 `"active"` 改成 `false`、可信那张改成 `true`，再启动。
- **迁移**：升级时把 `https.acme` 变成一张 ACME 证书，把 `https.pkcs12_file` /
  `cert_file` 导出成一张上传证书；迁移后旧文件保留，后续续期只由证书列表管理。
- **数据**：注册表 `certs/registry.json`（0600）是唯一事实来源；每张证书的 PEM 与私钥在
  `certs/<id>/`（0600）。备份 `/data` 时它们都是敏感数据。

### 运行时 JDK 安全（Java4Shell / CVE-2026-114938）

容器入口只在**同时满足**两件事时给 JVM 追加 `-XX:-UseBASE64Intrinsics`：**x86-64 且 CPU
暴露 `avx512_vbmi`**，并且运行时 JDK 早于修复版。它只关受影响的 intrinsic，不碰其他
AVX-512 codegen。该兜底不替代 JDK 补丁：

- 修复版：17.0.22+ / **21.0.13.1+** / 25.0.6+ / 27.0.2+（Java 11 不受影响）。
  **本镜像的 Debian trixie JDK 是 21.0.13.1+2，已含修复**，所以在现代 Xeon/Zen4 上也不会
  再加这个参数；其他运行时 base（Fedora/openSUSE）从 `java -version` 读版本，落后时才兜底。
  版本读不出来按未修复处理；`HDSL_JAVA4SHELL_GUARD=0` 可强制关闭。
- **裸 jar** 不在容器入口里，受影响的机器需要自己加 `-XX:-UseBASE64Intrinsics`
  （Java 9+），或换已修复的 JDK。
- 核查：容器内 `jcmd 1 VM.flags | grep UseBASE64` 应包含
  `-XX:-UseBASE64Intrinsics`；裸 jar 再用 `lscpu | grep -o avx512_vbmi` 判断是否在
  攻击面上。
- 细节与未认证解码路径见 [`security.md` §6.2](security.md)。

### 手工替换 + 重启

也可以直接把新 PEM 覆盖到 `/data/certs/`，或改 `server.yaml` 指到别处（绝对路径/相对 `HDSL_DATA` 都行），
然后 `docker compose restart hdsl-web`。重启会重新加载并校验证书；证书与私钥不匹配、文件缺失都会**启动失败**并指出原因。

---

## 3. 备份与恢复

### 备份：停容器，拷 `/data`

一致性来自「先把进程停下」：运行中的 dsh 实例会写 `home/`、pnpm 会写 store 与 `node_modules`，
热拷贝可能拿到半截状态。

```bash
# 1) 停
docker compose stop hdsl-web

# 2) 打包卷（用镜像自带的 tar，避免权限/uid 漂移）
#    -u 0:0：卷里的 auth/ 等目录是 0700，root 才读得全；产物属主是 root，必要时自行 chown
docker run --rm -u 0:0 \
  -v hdsl-data:/data \
  -v "$PWD":/backup \
  --entrypoint tar hdsl-web:latest \
  czf "/backup/hdsl-data-$(date +%F-%H%M).tgz" -C /data .

# 3) 起回来
docker compose start hdsl-web
```

只要 `/data` 就够了：`server.yaml`、证书、账号哈希、全部实例、pnpm store、corepack 缓存都在里面。
`/data/pnpm-store` 与 `/data/corepack` 可以还原后重建（重新下载），嫌大的话备份时排除它们。

聊天也在这条边界里：`/data/chat/` 是 `chat.mv.db`（纯 Java H2，v0.7.30 起弃用 SQLite）与按 sha256 去重的附件，`/data/backup/`
是面板自己做的聊天备份（`chat-backup-<时间>/`，含 `chat.sql` SQL 快照、附件 `files/` 与 `manifest.json`）。两者都随
`/data` 一起拷走；如果聊天设置里把备份目录改到了别处，那个目录要单独备份。

> 聊天数据里有供应商 API key 与全部会话，按敏感数据对待：目录是 0700，备份产物的属主要
> 自己确认。**只想恢复聊天时**（v0.7.30 起备份里是 `chat.sql`，不再有 `chat.db` 文件可直接替换）：
>
> 1. 停面板，先把现有 `/data/chat/chat.mv.db` 移走备份（否则新库不会落到干净文件上）。
> 2. 用 fat jar 内嵌的 H2 `RunScript` 或 H2 Shell，按面板**完全相同的 JDBC 连接参数**把备份的
>    `chat.sql` 导入生成新的 `/data/chat/chat.mv.db`（基础路径不带 `.mv.db` 后缀）：
>
>    ```bash
>    java -cp <hdsl-web.jar> org.h2.tools.RunScript \
>      -url "jdbc:h2:/data/chat/chat;MODE=LEGACY;DATABASE_TO_UPPER=FALSE;NON_KEYWORDS=KEY,VALUE;AUTO_SERVER=FALSE" \
>      -user sa -script /data/backup/chat-backup-<时间>/chat.sql
>    ```
>
>    （H2 Shell / SQL 客户端里等价执行 `RUNSCRIPT FROM '/data/backup/chat-backup-<时间>/chat.sql'`，连接 URL 同上。）
> 3. 将备份里的 `files/` 覆盖合并回 `/data/chat/files/`（保持属主/权限可读），再启动面板。
> 详见 [chat.md §6.5](chat.md) 与迁移规则（若目标上 `chat.mv.db` 不存在，`chat.db` 旧迁移不会自动触发，必须先放好恢复好的 `chat.mv.db`）。

### 恢复：空卷 + 解包 + 修属主

```bash
docker compose stop hdsl-web

# 用一个新的空卷（或先清空现有卷）
docker volume create hdsl-data-restore

docker run --rm -u 0:0 \
  -v hdsl-data-restore:/data \
  -v "$PWD":/backup:ro \
  --entrypoint tar hdsl-web:latest \
  xzf /backup/hdsl-data-2026-10-03-1200.tgz -C /data

# 解包是以 root 做的，把属主对齐镜像里的运行用户 hdsl(1000)
docker run --rm -u 0:0 -v hdsl-data-restore:/data --entrypoint chown hdsl-web:latest -R 1000:1000 /data
```

然后在 `docker-compose.yml` 里把卷指到 `hdsl-data-restore`（或者在原卷上恢复）再启动。
恢复后口令、证书、实例、会话记录原样回来，不需要重新登录配置。

### 迁移到另一台机器

同上：目标机器 `docker compose up -d` 一次（创建卷）→ 停 → 解包覆盖 → 起。
`/data` 的内容基本与 CPU 架构无关（jar 和实例数据都是），唯一例外是 `/data/hdsl/runtimes/` 里
**自下载**的 Node 二进制——镜像已内置 Node，一般没有这层数据；真跨架构迁移时删掉它、让新容器重新下载即可。
镜像本身用 [buildx](#4-多架构构建buildx) 为目标架构构建。

---

## 4. 多架构构建（buildx）

Dockerfile 对 `amd64` 与 `arm64` 都是自适应的：Node 按 `uname -m` 选 tarball（下载源可换镜像），
校验钉在 ARG 里的官方 sha256（`NODE*_SHA256_*`，不随下载源走）；三段里前两段钉在构建机架构（`node:22-bookworm-slim`、`eclipse-temurin:21-jdk`），
第三段的底座由 `HDSL_BASE` 决定（默认 `debian:trixie-slim`，也可换 Fedora / openSUSE，见 §4.1）。CI（`.github/workflows/docker.yml`）发布的就是
`linux/amd64` + `linux/arm64` 双架构 manifest；构建阶段钉在 `$BUILDPLATFORM`，
只有 runtime 阶段在目标架构下执行。下面的命令用于本地复现：

```bash
# 一次性准备 builder
docker buildx create --name hdsl-builder --use --bootstrap

# 构建并推送双架构（--push 才保留多架构 manifest；--load 一次只能装一个平台）
docker buildx build \
  --platform linux/amd64,linux/arm64 \
  --build-arg NPM_REGISTRY=https://registry.npmjs.org/ \
  --build-arg RELEASE_VERSION=0.1.0 \
  -t yourname/hdsl-web:0.1.0 \
  -t yourname/hdsl-web:latest \
  --push .
```

要点：

- 非本机架构走 QEMU 模拟，Gradle 与 Vite 都会明显变慢；急的话先在本机架构上验证，再跑双架构。
- **两个架构都必须能构建**：`nodejs.org` 与 npm registry 都要可达；`corepack prepare` 会下载 pnpm。
- `--build-arg RELEASE_VERSION=…` 才会让 jar 带上发布版本号（缺省 `0.1.0-dev`）；它同时写进 jar 的 manifest，
  面板显示的版本来自这里。
- 本地构建出来的镜像**不是发布产物**：`RELEASE_VERSION` 只决定 jar 里的版本字符串，不保证
  jar 与 GitHub Release 的资产一致（拿旧源码配新版本号重建很常见）。核对时比
  `docker exec <容器> sha256sum /app/hdsl-web.jar` 与 Release 里的 `SHA256SUMS.txt`；
  排障或升级优先用 `ghcr.io/nas200-timmy/hdsl-web:<版本>`。
- 想省下 SPA 阶段的重复劳动可以用 registry cache：`--cache-from/--cache-to type=registry,ref=…`。
- 架构用 `uname -m` 判断，不再问 `dpkg`：换底座时同一条指令照样成立。

### 4.1 换运行时底座（Debian / Fedora / openSUSE）

同一颗 jar 在三个底座上都验过（见 `report-2026-10-31-base-compat.md`）：api-smoke 39/39，
实例创建 → 安装 → 启动 → 反代 200 → 停止 → 删除全通，Fedora 上还验了真 PTY。
**只有一个 Dockerfile**：runtime 阶段按 `/etc/os-release` 分派包管理器，其余阶段与底座无关。

```bash
docker build --build-arg HDSL_BASE=fedora:44 \
             --build-arg HDSL_ENCODERS=optional \
             -t hdsl-web:fedora .

./docker-install.sh --base fedora     # 或者用向导，debian 是默认
```

三个**已知差异**，都不是 bug：

| 差异 | 处置 |
|---|---|
| `tini` 路径：Debian/Fedora 在 `/usr/bin`，openSUSE 在 `/usr/sbin` | 镜像里统一软链到 `/usr/local/bin/tini`，`ENTRYPOINT` 只认那个 |
| ffmpeg 编码器：Debian 的 `libavcodec-extra` 带 x264/x265；Fedora 的 `ffmpeg-free`、openSUSE 的 `ffmpeg-7` 只有专利-free 集合（完整版在 RPM Fusion / Packman，镜像不引第三方仓库） | 非 Debian 底座传 `HDSL_ENCODERS=optional`，构建期打印缺哪几个而不是失败 |
| JDK：Fedora 44 没有 OpenJDK 21 | 退到 25（实测跑 0.6.40 无问题）；要钉 21 就用 Fedora 42 或更早 |

体积差距明显：Debian 2.28 GB、Fedora 2.38 GB、openSUSE 3.59 GB（`-devel`/`rust`/`go` 的依赖闭合更大）。

### 4.2 Docker Hub 不可达时（构建拉不到底座）

构建要用三个**底座镜像**：`node:22-bookworm-slim`（前端）、`eclipse-temurin:21-jdk`（编译
jar）、以及运行时底座（默认 `debian:trixie-slim`）。Docker Hub 被墙、被限流、或被出口策略挡掉
时，构建第一步就会失败：

```
ERROR: failed to solve: node:22-bookworm-slim: failed to resolve source metadata for
docker.io/library/node:22-bookworm-slim: … dial tcp 208.77.47.172:443: connect: connection refused
```

**默认已经避开了这条路**：向导在「国内镜像源」这一项上默认选 `docker.m.daocloud.io`，三个底座
都从那里拉（镜像站会代理到 Docker Hub，三个底座的多架构 manifest 实测都在）。向导会把这一项
弹成一个上下键菜单，一次把 npm、Node、底座三件事一起定下来：

```
镜像源（↑/↓ 选择，回车确认）
❯ 国内镜像（推荐）｜npm→npmmirror，Node→腾讯，底座→docker.m.daocloud.io
  国内镜像（备选）｜npm→npmmirror，Node→腾讯，底座→docker.1ms.run
  官方源｜npm→npmjs.org，Node→nodejs.org，底座→Docker Hub
```

其它入口：

```bash
./docker-install.sh                          # 菜单：国内（推荐/备选）/ 官方
./docker-install.sh --no-mirror              # 官方源：npmjs / nodejs.org / Docker Hub
./docker-install.sh --base-registry docker.1ms.run   # 只换底座仓库，npm/Node 照旧
./docker-install.sh --pull 0.7.30            # 不构建，直接拉已发布的镜像

# 手工构建时对应三个 ARG
docker build --build-arg HDSL_WEB_BASE=<仓库>/library/node:22-bookworm-slim \
             --build-arg HDSL_BUILD_BASE=<仓库>/library/eclipse-temurin:21-jdk \
             --build-arg HDSL_BASE=<仓库>/library/debian:trixie-slim .
```

底座仓库会被记进状态文件（`.docker-install.state` 的 `INSTALL_BASE_REGISTRY`），下次重跑不用再
给；`--no-mirror`（官方源）会清掉它。`--pull` 拉的是 `ghcr.io/nas200-timmy/hdsl-web:<版本>`
（多架构 manifest，amd64/arm64 自动挑对），拉下来后按本地镜像名打标签，所以 `--no-build`、
`--recreate` 等后续操作照旧认它。也可以在 `/etc/docker/daemon.json` 配 `registry-mirrors`——
那是全局设置，配一次所有 `docker pull` 都受益（包括构建时的底座）。

### 4.2.1 构建慢：apt 是另一半（`--apt-mirror`）

换掉底座仓库之后**构建仍可能很慢**，因为容器里的 `apt` 还是直连 `deb.debian.org`：
`apt-get update` 要拉 ~10 MB 索引，装包再拉几百 MB（工具链 + 两个 JDK），这一段和底座仓库
是两个完全不同的来源。国内网络下的典型表现是构建停在

```
#28 2.799 Get:4 http://deb.debian.org/debian trixie/main amd64 Packages [9678 kB]
```

现在两项都做了：

- **`--apt-mirror <scheme://host>`**（`--mirror` 在国内模式下自动带上 TUNA，
  `--no-mirror` 清掉，也可单独 `--no-apt-mirror`）：构建期把 Debian/Ubuntu 的 sources 主机
  换成它，路径不变（`…/debian`、`…/debian-security` 都对得上）。只影响 Debian/Ubuntu 底座。
- **apt 缓存挂载**：`/var/cache/apt` 与 `/var/lib/apt/lists` 是 BuildKit cache mount，
  索引和 `.deb` 留在构建器里、不进镜像。改一行 Dockerfile 不会再重新下载整个工具链。

实测口径（一台国内网络机器，`dists/trixie/main/binary-amd64/Packages.xz`）：

```
deb.debian.org   20 s 只下到 2.86 MB（142 KB/s）
TUNA              1.09 s 下完 9.68 MB（8.9 MB/s）   ← 62 倍
```

热缓存之后重复构建这一步直接 `CACHED`。

```bash
./docker-install.sh --mirror …                      # apt + npm + Node + 底座，一次到位
./docker-install.sh --apt-mirror http://mirrors.ustc.edu.cn …
docker build --build-arg APT_MIRROR=http://mirrors.tuna.tsinghua.edu.cn .
```

中断也不白等：已建好的层与 apt 缓存都留着，重跑从断点继续。

### 4.3 构建还需要 buildx

`Dockerfile` 里用了 `RUN --mount=type=cache`（BuildKit 语法），而 **Docker 23 起 `docker build`
本身就是 buildx**——插件不在，命令直接报：

```
ERROR: BuildKit is enabled but the buildx component is missing or broken.
```

发行版的 `docker.io` 包不一定把插件带上（Ubuntu 24.04 上 `docker-buildx` 是独立包；更老的
Ubuntu 连这个包名都没有）。按本机的包管理器装：

```bash
sudo apt-get install -y docker-buildx          # Ubuntu 23.10+ / Debian 12+
sudo dnf install -y docker-buildx-plugin       # Fedora / RHEL（Docker 官方源）
sudo zypper install -y docker-buildx           # openSUSE
sudo pacman -S --needed docker-buildx          # Arch
sudo apk add docker-cli-buildx                 # Alpine
```

老的 Ubuntu / Debian 没有 `docker-buildx` 这个包时，用官方源里的 `docker-buildx-plugin`
（先按 <https://docs.docker.com/engine/install/> 加源），或者把插件二进制直接放进用户目录——
任何发行版通用，不需要包管理器：

```bash
docker create --name buildx-tmp docker/buildx-bin:latest \
  && docker cp buildx-tmp:/buildx ~/.docker/cli-plugins/docker-buildx \
  && docker rm buildx-tmp && chmod +x ~/.docker/cli-plugins/docker-buildx
docker buildx version
```

不想装 buildx 也有一条路：`--pull <版本>` 只做 `docker pull` / `docker tag` / `docker run`，
用不到构建，也就用不到 buildx。

**先体检再动手**：`./docker-install.sh --doctor` 会把 docker、守护进程、buildx、compose、磁盘、
面板端口、MC 端口逐条过一遍，缺什么直接给这台机器上能用的那条命令（只读，不装任何东西）。
`--install-docker` 会在装 docker 时顺带补 buildx。

---

## 5. 升级与回滚

```bash
# 升级：重新构建镜像 → 换容器 → 卷不变
docker compose build --pull
docker compose up -d

# 指定版本（build arg）
docker compose build --build-arg RELEASE_VERSION=0.2.0
```

- 数据全部在 `/data`，换容器（甚至换镜像）不会丢；`HDSL_ADMIN_PASSWORD` 只在**首次**创建账号时有用，
  升级时传不传都行。
- 升级前建议按上面第 3 节做一次备份。
- 回滚就是把旧 tag 的镜像重新 `up -d`；如果新版本写过 `server.yaml` 的新字段，旧版本会给出
  「unknown key … ignored」警告而不影响启动。

### 5.1 容器升级：面板从 `hdsl` 用户切到 root（v0.6.44 起）

v0.6.44 起，镜像不再 `USER hdsl`，面板以 root 跑、每个 agent 进程用 `setpriv` 降到 uid 1000。
目的是把 `auth/`、`certs/`、`logs/`、`server.yaml` 归 root，让 agent 改不动面板的凭据。
**卷不用迁，属主在容器启动时自动校正**；但有四件事要知道：

1. **首次启动会做一次 chown**：入口把 `/data` 与 `/home/hdsl` 交给 1000，再把
   `auth/`、`certs/`、`logs/`、`server.yaml` 收回 root。只在属主不对时递归，之后每次启动
   只做 `stat`，不会遍历大卷。老卷升级后第一次启动会慢几秒（目录大的话更久），属正常。
2. **`docker exec` 默认用户变了**：以前默认是 `hdsl`，现在是 root。脚本里凡是靠"默认用户"
   进容器的都要显式写 `-u 1000`（例如 `docker exec -u 1000 … sh /tmp/verify-privilege-split.sh`）。
3. **`--user 1000` 覆盖仍然可用**，但降权就失效了（面板自己就是 1000），行为退回"裸部署"那一套：
   agent 与面板同 uid，秘密文件彼此可写。要这套隔离就别覆盖用户。
4. **验收**：脚本不在镜像里（它在仓库的 `scripts/`），先拷进去再跑：
   `docker cp scripts/verify-privilege-split.sh <容器>:/tmp/ && \
    docker exec -u 1000 <容器> sh /tmp/verify-privilege-split.sh`。先建一个实例，
   否则"实例目录可写"那条会跳过。期望 `auth/`、`logs/` 读写都被拒，实例目录与 pnpm store 可写。

5. **默认工作区不再跟着 root 跑**：面板是 root 之后 `user.home` 是 `/root`，工作区若按它解析
   会落到 `/root/workspace`（0700，agent 进不去，终端起来 44 ms 就退出）。本版按 `HOME` 解析
   （镜像里是 `/home/hdsl`），与挂载点一致；`HDSL_WORKSPACE` 仍然可以覆盖。
6. **ACL 管理的存储要当心**：入口会自检"agent 能不能写 `auth/`"，能写就打 WARNING——那说明
   这台机器的文件系统不认 mode 位（QNAP trimacl 一类），隔离不成立。要么换存储，要么用
   `--build-arg HDSL_AGENT_UID=1001` 重建镜像，详见 `security.md §2.8`。

供应商 API key 不在这层保护里（agent 与 ACP 要用），见 `docs/design-notes.md §7.5.1`。

---

## 6. 运行期下载源（面板设置）

「设置 → 下载源」改的是**运行期**用哪个 npm registry，和构建镜像时的 `--build-arg NPM_REGISTRY` 是两回事：

| | 构建期 `NPM_REGISTRY`（build-arg） | 运行期「下载源」（面板设置） |
|---|---|---|
| 作用范围 | `docker build` 期间：SPA 阶段的 `npm ci`、corepack 下载 pnpm 本体 | 容器运行期间：dsh 实例安装/升级、插件安装、ZCode 构建 |
| 改完怎么生效 | 重新构建镜像（`docker compose build`） | 保存即生效，不用重启容器 |
| 存在哪 | 只在构建过程里，不进镜像 | `/data/hdsl/launcher-settings.json`（随 `/data` 一起备份） |

**优先级：面板设置 > 环境变量 `NPM_CONFIG_REGISTRY` > 官方默认 `https://registry.npmjs.org/`。**
想在面板之外钉死一个源，就把面板里的下载源设成「跟随部署环境（默认）」——那正是「清空设置、只用环境变量」的开关。

### 怎么改、什么时候生效

预设给的是几个公开镜像，也可以填自己的 URL：

| 预设 id | 地址 |
|---|---|
| `environment` | 跟随部署环境（默认；清空设置，回到环境变量 / 官方） |
| `npmjs` | `https://registry.npmjs.org`（官方） |
| `npmmirror` | `https://registry.npmmirror.com` |
| `ustc` | `https://npmreg.proxy.ustclug.org`（中科大） |
| `tencent` | `https://mirrors.cloud.tencent.com/npm`（腾讯云） |
| `huawei` | `https://repo.huaweicloud.com/repository/npm`（华为云） |

内网的 Nexus、Verdaccio 这类 `http://192.0.2.10:8081/repository/npm/` 是允许的——这一版要防的是**注入**，
不是强制 TLS，所以 `http` 只校验、不拒绝。保存前服务端会校验：只允许 `http`/`https`、必须能解析出主机名、
禁止用户口令 / 查询串 / 片段，以及空白、控制字符、`"` `'` `` ` `` `\` `#` `$` `;` `|` `&` `@`，长度 ≤ 200，
尾斜杠自动去掉；不合法直接 400 且**设置保持不变**。

保存后对**之后产生**的 pnpm/npm 子进程生效：新建或重装的实例、插件安装、面板内构建都会用新源；
已经装好的实例不会因此重装（要重装/升级才会走新源）。容器重启后设置仍在，入口脚本先生成
`config.yaml`、面板启动时再按设置重写一次。

### 它会重写 pnpm 的全局配置

pnpm 11 **不读环境变量**，registry 只来自它自己的全局配置 `~/.config/pnpm/config.yaml`
（容器内是 `/home/hdsl/.config/pnpm/config.yaml`，镜像里没有任何 `.npmrc`）。所以面板在**启动时**和**每次保存**都会
按生效值重写这份文件：逐行保留其它设置（`storeDir` 不会丢）、只重写 `registry` 一行，值经 YAML 引号、
写临时文件后原子替换、权限 0600；若本来没有 `storeDir`，还会按 `PNPM_STORE_DIR` 补一行。
同时面板还给子进程注入 `npm_config_registry` / `NPM_CONFIG_REGISTRY`（npm 系读它），
并在自己起的 pnpm 上显式加 `--registry=`（dsh 安装、ZCode 构建，日志里能看到实际用的源）。

**后果**：手工挂载或手改的 `config.yaml` 里的 `registry` 会被覆盖——即使面板里选的是「跟随部署环境（默认）」，
写进去的也是环境变量或官方默认，而不是你手写的那一行（`storeDir` 等其它行原样保留）。
想自己维护这个键，就得让这个文件别被面板碰：目前没有开关，只能改完文件后别在面板里保存下载源。
另外这份文件在容器 home 下、**不在 `/data` 卷里**：容器重建会回到入口脚本生成的那份，所以面板每次启动都会重写一次。

> corepack 下载 pnpm 本体走的是它自己的 `COREPACK_NPM_REGISTRY`（由入口脚本从 `NPM_CONFIG_REGISTRY` 派生）：
> 面板设置只写 pnpm 那份 config.yaml、不碰这个变量，所以完全离线的内网部署仍需用环境变量把 corepack 也指到位。

---

## 7. 自签证书与容器健康检查（`Invalid SNI`）

面板启用 HTTPS、而证书的主机名是 `dsh.example.com` 这类域名时，`curl https://127.0.0.1:3080/api/health`
这种「按地址访问」的请求不带 SNI；Jetty 默认的 SNI 主机校验会把它判成 `400 Invalid SNI`，
于是容器健康检查一直失败、`docker compose ps` 里永远 `unhealthy`（服务其实是好的）。

HDSL-web 已经把这项校验关掉——单证书面板，这个校验只会误伤本机探针：

```java
// web/server/HdslServer.java：两个 TLS 连接器共用的定制器
customizer.setSniHostCheck(false);   // sniRequired 保持默认 false
```

所以 compose 里的健康检查可以直接写 `https://127.0.0.1:${HDSL_PORT}/api/health`。
若你的部署里探针仍然失败，退一步也可以让探针带上证书里的主机名：

```bash
curl -fsSk --resolve dsh.example.com:3080:127.0.0.1 https://dsh.example.com:3080/api/health
```

排查时先手动跑一次上面的命令：返回 `{"status":"ok"}` 就说明服务没问题，是探针的 SNI 不对。

---

## 8. 宿主 inotify 配额（多实例）

**跑两个以上实例之前值得先看一眼这一节**：实例启动失败的一种常见原因在这里，而它的现象完全不指向这里。

### 它是什么

dsh 启动时会用文件监视器（chokidar）盯着自己的 `profiles/<profile>` 目录。内核为此设了一个上限
`fs.inotify.max_user_watches`（默认 65536），而这个数字**是按用户（uid）算的，容器之间不隔离**：
**实例进程**以 uid 1000 运行（面板自己是 root，配额另算），于是宿主上**任何同样以 uid 1000
运行的程序**——编辑器/IDE 服务、文件同步客户端、别的容器——所监视的每一个目录，都从这个数字里扣。一个递归监视整棵工作树的程序
就能把 65536 吃干。

### 配额用尽时的现象

都不像「配额不足」，所以容易查错方向：

- **实例起来就消失**：进程崩了，它的日志（面板实例页的「日志」标签）里是
  `Error: ENOSPC: System limit for number of file watchers reached, watch '…/profiles/web'`
  ——node 的 `fs.watch` 拿不到监视器就直接退出；
- **实例永远停在「启动中」**：进程活着、端口在监听，但启动项因为拿不到监视器而永不结束，
  于是**就绪行一直不打印**，面板拿不到地址，`/i/<id>/` 返回 502。

两种现象都跟「另一个实例先跑起来了」强相关，因为争夺的是同一个共享数字——谁先谁后决定谁被拒，
不是某个实例本身有问题（`instance`、`dsh-…` 只是运气不同的那一个）。

### 怎么看

面板「设置 → 运行环境」（也就是 `GET /api/doctor`）里的 **File watchers** 一行：
它用一次真实的注册探测给出「还剩多少」，低于阈值会标 `[SHORTAGE]` 并打印下面这条命令。
想看原始数字也可以直接问内核：

```bash
# 上限（所有 uid 1000 的进程共用的那个数字；面板自己是 root，不占这份）
cat /proc/sys/fs/inotify/max_user_watches
# 谁在占（容器里的进程要进各自的容器里数）
docker exec <容器> sh -c 'for p in /proc/[0-9]*; do n=0; for f in $p/fdinfo/*; do \
  [ -f "$f" ] && n=$((n+$(grep -c "^inotify wd:" "$f" 2>/dev/null))); done; \
  [ "$n" -gt 0 ] && echo "$n $(tr -d "\0" < $p/cmdline | cut -c1-60)"; done'
```

### 怎么修

在**宿主**上把上限调大（容器里改不动这个内核参数）：

```bash
echo 'fs.inotify.max_user_watches=524288' | sudo tee /etc/sysctl.d/99-inotify.conf
echo 'fs.inotify.max_user_instances=1024'  | sudo tee -a /etc/sysctl.d/99-inotify.conf
sudo sysctl --system
```

- 524288 是这类工具的常见建议值，够跑若干个实例；宿主上真有一棵几十万目录的树被递归监视时再往上调。
- 已经在监视的文件不受影响，**容器不用重启**；但已经崩掉或卡在「启动中」的实例要回面板重新启动。
- 不想动配额，还有两条路：让那个吃配额的程序少监视一点（多数编辑器/IDE 服务都有「排除监视目录」
  之类的设置，把 `node_modules`、构建产物这类大目录排除掉）；或者**给面板容器换一个独立的 uid**，
  让它有自己完整的一份配额。换 uid 不只是 compose 里加一行 `user:`——实测至少还有两处要可写：
  入口脚本要往 `$HOME`(`/home/hdsl`) 写 pnpm 配置，面板要在 `/data/auth` 下建账号文件，
  所以 `/data` 卷得先 `chown` 给新 uid，`$HOME` 也要 chown 或者干脆挂一个属于该 uid 的卷。

### 顺带一提：两个实例的 localStorage 是共用的

这一条与上面的配额无关，但也是「两个实例互相影响」的一个来源，值得记下来：面板把两个实例放在**同一个
origin** 下，而浏览器只按 origin（协议 + 域名 + 端口）隔离 `localStorage` / `sessionStorage`，
**完全不看路径**——所以两个实例的网页端会读写同一批键（dsh 自己的客户端状态、界面偏好等）。
面板目前只处理了 cookie 的 `Path`，没管 storage。目前没有证据表明它导致过实例起不来；
真出现「界面串台」时再往这个方向查。



---

## 9. 用 IP 直连（没有域名、没有反代）

这是最常见的部署形态——地址就是一串 IP，没有证书里的域名，也没有外层代理。两件事都要成立：

### ① 明文请求自动跳 HTTPS（`https.redirect_same_port`，默认开）

浏览器在地址栏里只看到 `192.168.1.6` 时会**按 http 发请求**；如果那个端口说的是 TLS，浏览器
只会甩一句 `ERR_INVALID_HTTP_RESPONSE`（明文撞上 TLS 监听），既没有页面也没有线索。打开这个
开关后，**同一个 TLS 端口也接明文**，一律回
`308 Location: https://<同主机>:<同端口><同路径>`，浏览器自动跳过去。

内容永远不会以明文发出：非 TLS 请求只会得到这个 308（由 `HdslServer.HttpsRedirectHandler`
统一处理，TLS 请求直接放行）。会话 Cookie 带 `Secure`（HTTPS 打开时由 `AuthFilter` 设置），
也不会在明文请求里被带上。

- 想要一个纯粹的、只认 TLS 的端口：`redirect_same_port: false`。此时明文撞上来仍会失败
  （这是那条报错的原样复现，测试 `RedirectTest.cleartextOnTheTlsPortIsRefusedWhenTheRedirectIsOff` 钉着它）。
- 想再开一个固定的明文端口（容器里另映射 80）：`redirect_http: true` + `redirect_port: 80`。

### ② 自签证书带上本机地址

生成的 SAN 含 `localhost`、`127.0.0.1`、**本机所有网卡地址**与主机名（外加 `public_base_url`
的 host），所以 `https://192.168.1.6:3080` 只会是"自签证书不受信任"这一条告警（点继续即可），
不会变成"证书主机名不匹配"。换了网段/VPN 之后重新生成即可：删掉 `<数据目录>/certs/` 下的自签对，
或从面板「设置 → TLS 证书」重新上传。

> 反向代理放在前面时（§1）另外注意：外层代理必须**原样透传 Host**，否则 dsh 的浏览器信任栅栏会以
> 403 拒掉实例页面——这与面板自己是否开 TLS 无关。实例的信任名单是启动时按当时的访问地址算的，
> 换域名/换地址之后重新启动一次实例即可。

---

## 10. 裸部署（systemd）

> **libc 基线：glibc 优先，musl（Alpine）已覆盖主要运行时。** ComfyUI（PyTorch）、
> Octop 便携包与 glibc 版自举工具链仍按 glibc 构建，在 musl 上会被自举层拦截并提示改用
> 系统包（如 `apk add git`），不会下载后无法启动。
> **托管 Node** 在 musl 上自动改用 Node.js 非官方构建站（`unofficial-builds.nodejs.org`）的
> `linux-x64-musl` / `linux-arm64-musl` 归档（同样校验 SHASUMS256），所以「设置 → Node.js」
> 可以像 glibc 主机一样一键安装；其它架构仍需系统包。非官方 musl 归档动态链接
> `libstdc++.so.6` 与 `libgcc_s.so.1`，Alpine 底包没有这两个库，因此首次使用或安装 Node 前，
> 面板的 musl 运行时闭包会自动下载固定版本的 Alpine `libstdc++` / `libgcc` 并注入子进程环境
> （宿主已有则优先用宿主的；也可手动 `apk add libstdc++ libgcc`）。
> **托管 CPython** 同样钉了 `linux-x64-musl` / `linux-arm64-musl` 归档（python-build-standalone
> 的 musl 构建，SHA-256 校验），需要 Python 的品牌可直接复用共享 CPython 3.12；其它架构仍需
> `apk add python3`。
> **托管 JDK** 在 musl 上只提供 Eclipse Temurin，并通过 Adoptium API 的 `os=alpine-linux`
> 获取 musl 构建（Microsoft / OpenJDK 参考构建没有 musl 包，在列表与安装接口上会被过滤并说明）；
> 安装后执行 `java -version` 校验可运行性。宿主 `/usr/lib/jvm` 的扫描会跳过 `jre -> .` 这类符号链接环。
> **ffmpeg** 的二进制目录仍只有 glibc 条目：musl 上请在 Alpine 用 `apk add ffmpeg` 后选系统运行时，
> 或用完整源码构建（需先 `apk add cmake`；面板会使用静态 musl GCC 工具链，其中已包含 pkgconf 与 nasm 源码构建）。
> 实例安装器在 musl 上会按品牌自动调整：原生提供 musl 构建的品牌（OpenCode `-musl`、MiMo `-musl`）
> 以及纯 Node 品牌（Kimi Code、PI WEB、Infinite Canvas、Claude Web、MoeKoe、Qwen、MiniMax）
> 直接使用系统 Node 安装；Hermes（锁定 glibc CPython 3.14）、ComfyUI（PyTorch 无 musl wheel）、
> Octop（playwright / sqlite-vec / pynput 等依赖没有 musl 轮子）与 Grok Build（无 musl 平台包）
> 会在安装前明确拦截并说明原因。需要现场编译原生 npm 模块
> （如 MiniMax 的 `better-sqlite3`）时，可在「自举」页安装**静态 musl GCC 工具链**
> （Alpine v3.21 GCC 14.2 + binutils + make + pkgconf + musl sysroot）。
> 精简 musl 环境缺少真正的 util-linux `setpriv` 时，面板会自动安装 24KB 的 musl 原生 `setpriv`
> （自动识别并拒绝 BusyBox 硬链接副本，绝不复用 glibc `setpriv`）；`uv` 在 musl 上使用钉死摘要的
> musllinux 构建；系统 Node 自带 pnpm 缺失或低于 10.9 时，自动用系统 `npm` 将 pnpm 11 安装到
> `<data>/toolchains/pnpm/`，不改动系统目录。不要用 Zig 的 musl 目标去“绕” glibc 运行时。

极简镜像（slim、busybox、无编译工具的 Windows）缺什么，都可以在「设置 → 运行环境 → 自举」按需补齐，
全部固定版本 + SHA-256 校验、root 持有落盘，安装是显式点击，不在后台自动下载：

- **运行时闭包 / CA / CPython / uv**：Node 依赖库与 `setpriv`、统一根证书、共享解释器与包管理器。
  bundled `setpriv` 自身也依赖 `libcap-ng.so.0`：若系统库在容器重建后丢失而只往子进程环境注入
  `LD_LIBRARY_PATH`，`setpriv` 二进制在启动阶段就会 exit 127。`Privileges` 现在会把 bundled
  `setpriv` 同级 `../lib`（确认存在 `libcap-ng.so.0` 时）前置到传给 `setpriv` 的 `LD_LIBRARY_PATH`，
  只在实际使用该 bundle 的 `setpriv` 时生效，系统自带 `setpriv` 不受影响。
  自举包与通用解包的压缩流解码统一走归档引擎的 `ArchiveFormat.openCompressorStream`（`.xz`/`.gz`/`.bz2`）。
- **Locales 与 terminfo**：宿主没有 UTF-8 locale 或 `xterm-256color` 时，提供预编译的
  `C.UTF-8` / `en_US.UTF-8` / `zh_CN.UTF-8` 与 terminfo（注入 `LOCPATH` / `TERMINFO_DIRS`，不覆盖宿主已有配置）。
- **Git（双层）**：面板自身的补丁应用（Octop 源码注入）与 `ls-remote` 走进程内 JGit，不依赖外部 `git`；
  「原生 Git 运行时」（Windows MinGit / Linux `git-core` + 依赖库）供 agent 终端与 `node-gyp` 使用，
  仅当宿主 `PATH` 没有 `git` 时才注入。
- **构建工具链**：glibc Linux / Windows 默认轻量组合（Windows w64devkit / Linux Zig + make + pkgconf + nasm）；
  glibc Linux 可选「完整 GCC 工具链」（GCC 10 + binutils + glibc sysroot，含 OpenMP 与 Sanitizer，
  以及自举编译器 / 编译 Linux 内核所需的 `gmp`/`mpfr`/`mpc` 开发头文件、`flex`、`bison`、`bash`、
  `gawk`、`diffutils`、`libelf`、`openssl` 开发包；自动注入 `PKG_CONFIG_SYSROOT_DIR`、`HOSTCFLAGS`、
  `HOSTLDFLAGS`、`BISON_PKGDATADIR` 与 `M4`），安装后可在页面切换默认便携工具链
  （`POST /api/bootstrap/preference`）；musl Linux 则提供「静态 musl GCC 工具链」
  （Alpine GCC + binutils + make + pkgconf + musl sysroot），并自动拦截所有 glibc 自举包
  （glibc GCC/Zig、locales、原生 git）；托管 Node 与 CPython 改从 musl 归档安装，
  托管 JDK 使用 Temurin alpine-linux，ffmpeg 二进制仍走系统包或完整源码构建（需系统 cmake）。

不用容器、直接 `java -jar` 的 Linux 部署通常交给 systemd。最小单元：

```ini
# /etc/systemd/system/hdsl-web.service
[Unit]
Description=HDSL-web
After=network-online.target

[Service]
Type=simple
User=hdsl
# systemd 的系统服务默认不注入 HOME。pnpm / node 的生命周期脚本会因此失败，而 pnpm 只报
# ERR_PNPM_EXECUTOR_LIFECYCLE_SCRIPT_FAILED（koffi 的 cnoke.cjs 直接抛 "Missing HOME"），
# 面板日志里只剩截断的堆栈尾部——很难查。面板自己已在 HOME 缺失时退回 JVM 的 user.home
# 兜底（DshCommand），这一行是双保险，也让其它手工命令拿到一致的 HOME。
Environment=HOME=/srv/hdsl
Environment=HDSL_DATA=/srv/hdsl/data
Environment=HDSL_PORT=3080
ExecStart=/usr/bin/java -Xmx1g -jar /srv/hdsl/hdsl-web.jar
Restart=on-failure
RestartSec=5

[Install]
WantedBy=multi-user.target
```

- `HOME` 与 `HDSL_DATA` 指向的目录要属于 `User=`（面板要在其中写账号、证书、实例与 pnpm store）。
- 参数多时用 `EnvironmentFile=/etc/hdsl-web.env`（一行一个 `KEY=value`）；`HDSL_ADMIN_PASSWORD`
  建议放那里并 `chmod 600`。
- 数据目录里的 `auth/` 是 0700，备份/迁移要用 root 读（见 §3）。
- 升级：换掉 jar 后 `systemctl restart hdsl-web`，`HDSL_DATA` 不动即可。
- 想直接监听 1024 以下的端口（例如 443）要给 `AmbientCapabilities=CAP_NET_BIND_SERVICE`，
  或者照 §1/§9 在前面放反代。
- `journalctl -u hdsl-web -f` 看服务日志；面板自己的日志同时在 `<HDSL_DATA>/logs/` 下。

### 10.0 身份模型：裸部署是单用户，没有隔离

> 威胁、误配清单与免责见 [`security.md`](security.md)。

面板和被它启动的每一个 agent（dsh、品牌工具、MC 服务端、终端）在裸部署里都是**同一个系统
用户**。这意味着 agent 能改面板的配置、凭据与审计日志——同 uid 下权限位不提供保护
（`auth/` 是 0700，但 agent 就是那个 owner）。

这是有意的取舍：要隔离就必须有两个身份，而在宿主机上"面板能 setuid"就等于"面板是 root"，
那比现状危险得多。**要隔离请用容器部署**（镜像里面板是 root、agent 是 uid 1000、秘密文件
0700），或者把不同信任级别的 agent 放到不同机器/容器。

不改身份也能做的硬化（追加到上面的 `[Service]`）：

```ini
ProtectSystem=strict
ReadWritePaths=/srv/hdsl /srv/minecraft
ProtectHome=read-only
NoNewPrivileges=yes
PrivateTmp=yes
RestrictSUIDSGID=yes
```

- `ProtectSystem=strict`：整个文件系统只读，只有 `ReadWritePaths` 可写，面板被攻破也碰不到
  `/etc` 和别人的家目录；
- `NoNewPrivileges=yes` 是这份清单里最值钱的一行：连 sudo/setuid 都堵死；
- 这些限制对 agent 同样生效——它们本来就是面板派生的进程。

容器部署不需要这些参数，镜像自己做（见 `docs/design-notes.md §7.5`）；容器里的验收用
`scripts/verify-privilege-split.sh`（以 uid 1000 跑，先 `docker cp` 进容器）。

**供应商 API key 不在这层保护之内**：它在 `<用户目录>/launcher-settings.json` 的 `accounts`
里，agent 读得到（ACP 会话要用它调模型）。这是有意保留的暴露，缓解手段是"一台机器一套 key、
额度按机器给、能撤销能轮换"。详见 `docs/design-notes.md §7.5.1`。

### 10.1 只有 jar 的机器：Node 与 pnpm 从哪来

**JRE 不能替你完成这件事。** 面板是 Java 写的，但 dsh 本体、插件、品牌工具都是 npm 包，
要用 `pnpm`（它自己又是 `node` 上的包）去装。所以裸部署有两个必须满足的依赖：

| 依赖 | 谁需要它 | 缺了会怎样 |
|---|---|---|
| `node` `^22.19.0 \|\| >=24.0.0`（dsh 0.3.0 起声明 `^24.22.3 \|\| >=26.13.1`） | 装 dsh 版本、插件、品牌工具、ZCode 构建 | 面板在创建实例 / 开始安装之前就会预检，直接回 `409 node_missing`（首页「部署检查」卡片也会标出来）；绕过预检时安装任务会失败，错误里写的是「Node.js was not found on PATH and no panel-managed runtime is installed」；**版本不够**时是另一条：安装会先被拒，启动则报「outside the supported range」，品牌工具会在自己的 ESM loader 里崩（`node:zlib has no export named createZstdDecompress`）——分发版仓库的 `nodejs` 包常常就是 18/20，这两条报错都不会主动点出"版本"这个词，面板启动横幅会。0.3 这条线丢了 Node 22：实测 0.3.0-alpha.1 仍能在 22.23.1 上启动并服务，所以面板只按它声明的范围提示，不拦启动 |
| `pnpm` | `pnpm install` / `pnpm add`，插件管理也转发给它 | 任务失败在 `pnpm` 这一步；`npm` 单独存在没用 |

**三条路，按省事排序：**

1. **面板自己装（不用 root）**：实例页顶部会挂一条「缺少 Node.js 工具链」提示，点一键安装；
   等价入口是「设置 → Node.js」。运行时下载到 `<HDSL_DATA>/hdsl/runtimes/<版本>/`，
   pnpm 由该运行时自带的 `npm` 装进同一个目录，面板的其它部分按需把它放到 `PATH` 前面——
   系统里的 node 不受影响。默认走 npmmirror，官方源是备选。自动挑选的是**最新稳定版**
   （`-alpha` / `-rc` 之类的预发布会被跳过；要装预发布得在接口里显式给版本号）。
2. **系统包管理器**：`sudo apt install nodejs npm && sudo npm i -g pnpm`。
   注意 Debian/Ubuntu 仓库里的 node 常常偏旧，低于 22.19 时 dsh 会拒绝安装，
   这时回到第 1 条更省事。
3. **容器**：官方镜像里已经带好 Node 22 + pnpm，见 README「方式一」。

**首页的「部署检查」卡片**把首次部署要过的四关摆在一起：Node.js（含 pnpm）、npm 下载源、
HTTPS 证书、开发者密码。状态全部来自服务端实时探测，不是让人自己打勾；点「一键安装」会走
上面第 1 条，装完自动刷新。卡片可以收成一行，也可以从侧栏的「部署检查」再打开；
「设置 → 通用」里的开关只控制显示，**不控制硬拦**——缺 Node 时创建/启动实例仍会被挡住。

**"系统里有 node" 不等于 "能装东西"。** 装 dsh 版本、改启动库、装插件、装品牌工具走的都是
`pnpm`，所以这几条路径挑工具链时会**优先挑带 pnpm 的那个**：`PATH` 上的 node 有 pnpm 就用它，
没有就用手上面板的托管运行时（它自带 pnpm），两者都没有才报错——报错会点名是哪个 node、
缺的是 pnpm、以及两条出路。原先只看 `PATH` 上的 node 在不在，于是"装了系统 node、没装 pnpm"
的机器一律失败在 "pnpm was not found on PATH"，而数据目录里那个能干活儿的托管运行时根本没人问。
启动 dsh 本身仍然只要求 node（`PATH` 优先，其次托管运行时），那一步不需要 pnpm。

> **精简基础镜像要补 `libatomic1`**。Node 26 起的官方二进制链接 `libatomic.so.1`，而
> `debian:*-slim`、`ubuntu:*-minimal` 这类镜像不带它。缺了的表现是"装得上、跑不起来"：
> 解包正常、版本号正常，一执行就 `error while loading shared libraries`。面板现在会在安装
> 结束时真跑一次 `node --version`，跑不起来就删掉那份运行时并把 loader 原话报出来；生产镜像
> 也预装了 `libatomic1`。自己裁镜像时请加上它（Fedora/openSUSE 的包名是 `libatomic`）。

面板启动时会把检测结果打到控制台（`docker logs` 里同样能看到）：

```
runtime  : node MISSING, pnpm MISSING
!! installing dsh versions / plugins / brand tools needs
!! node + pnpm. Either:
!!   1. one-click a panel-managed runtime (Settings -> Node.js);
!!   2. or install Node.js LTS yourself: https://nodejs.org
```

排查时先看这一行：`node 22.23.3, pnpm 11.x` 就是齐了；只有 node 没有 pnpm，
说明当时是用 `npm i -g pnpm` 之外的方式装的 node（比如 corepack 未启用）。

### 10.2 Windows 裸部署：MC 的 Java、目录与服务形态

MC 服务端是**独立于面板的 Java 进程**，所以裸部署要分清两件事：

- **面板自己的 JRE 已经存在**——你能双击/注册服务把 `hdsl-web.jar` 跑起来，就至少有一个
  Java 运行时。`mc.java_path` 留空时，MC 默认就用这一个（`java.home/bin/java.exe`），
  不需要先装第二份 JDK。
- 但**版本可能不够**：1.20.5+ 需要 Java 21，而面板最低支持 JDK 17。设置页的“MC 服务端”
  卡片会显示当前 Java 的路径、版本与来源；创建实例时如果所选版本要求更高，会当场提示。
  自备 Java 21+ 后，把绝对路径填进 `server.yaml` 的 `mc.java_path`，或设
  `HDSL_MC_JAVA_PATH`。面板**不代管、也不随包分发 JRE**。

**目录**：默认 `%USERPROFILE%\mc`（`$HOME/mc`），可用 `mc.dir` 或 `HDSL_MC_DIR` 改。
设置页在功能关闭时就显示实际根目录与来源；每个实例在 `<root>/<id>/`，存档、
`server.jar`、日志都在那里。**改配置不会搬动已建实例**，旧实例页面仍显示各自的真实路径。
Windows 上注意：

- 不要用 SYSTEM / LocalSystem 跑面板：`%USERPROFILE%` 会落到
  `C:\Windows\system32\config\systemprofile`，启动日志会明确警告。用专用非管理员账户。
- 路径尽量短；超过 120 字符会警告（Windows 默认 `MAX_PATH=260`）。
- 不要放网络盘/FAT；用本地 NTFS。

**服务形态**：NSSM / WinSW / 计划任务。服务停止方式要能让 JVM 走 shutdown hook，面板会
先对所有 MC 实例写 `stop` 再退出；直接 `TerminateProcess` 会跳过世界保存。

**控制台**：Windows 没有 PTY，MC 是“日志 + 命令输入框”，不是交互终端。设置页与实例页
都会在打开前说明；功能本身可用，只是形态与 Linux/macOS 不同。

## 11. 把 agent 当对手：三条真边界

面板的凭据（`auth/users.json`、`developer.json`、证书私钥）都是 0600，**这只挡别的用户**。agent 以面板
用户的身份跑，同一 uid 下它可以直接重写这些文件，也能从 `/proc/<pid>/environ` 读到面板进程的环境变量。
面板侧加任何检查都挡不住（校验和与签名密钥也在它读得到的地方），所以这一节讲的是 OS/容器层的边界。

判断标准很简单：**你信不信任跑在实例里的那个 agent？** 信，就保持现状（默认、单用户、最省事）；
不信，就选下面一条，代价从小到大。

### 11.1 外层再认证一次（最便宜，只解决一半）

面板前面放一层自己的认证（nginx `auth_basic`、Authelia、SSO、VPN 白名单）。
它挡不住"改 `users.json`"这件事，但能保证**偷到面板密码也进不来**，并让"面板被人从网络上摸到"变成
"面板只对内网/VPN 可见"。见 §1 的反代写法，加 `auth_basic` 即可。

### 11.2 拆容器：面板与实例分开（推荐给 Docker 部署）

- 面板容器只挂 `auth/`、`certs/`、`logs/`；实例容器只挂实例目录（`hdsl/instances/`、pnpm store）。
- 两边**不共享** `auth/`，agent 也就没有可改的面板凭据。
- 代价：`/i/<id>/` 反代要跨容器访问实例端口（容器网络里的服务名），实例的 `$DSH_HOME` 与 pnpm store
  要重新规划；两个容器都要有相同的 uid 约定（比如都用 1000）。
- 好处：升级、重启、甚至面板整个换掉，都不影响实例；E-Stop 也只需管自己那半边。

### 11.3 不同 uid 跑实例（Linux 裸部署，最彻底）

- 面板以 `hdsl` 用户跑，`/srv/hdsl/data/auth` 保持 `hdsl:hdsl 0700`；实例进程由面板
  **降权**为 `dsh-agent` uid（或用 systemd 的 `User=dsh-agent` 跑一个每实例的 unit）。
- agent 读写自己的 `$DSH_HOME`、工作区、pnpm store，但进不去 `auth/`，也读不到面板的
  `/proc/<pid>/environ`。
- 代价：`$DSH_HOME`、pnpm store、终端 PTY 的属主都要迁；**Windows 没有等价的 uid 语义**，
  这条路在 Windows 上不可用。
- 目前面板没有内置"实例降权"开关（见 `docs/design-notes.md` §7.2 为什么不做假防线）；
  要用就自己用 `sudo -u dsh-agent` / systemd unit 包一层，并接受终端与文件属主的手工维护。

### 11.4 明确不做的事

- 不做"哈希文件保护"（校验和、签名、内存基线告警）：同 uid 下都是剧场，只会让下一个人误以为
  这里有边界。
- 不做"给 agent 少一点权限但还能干活"的中间态：它要么能写自己的 home（那就一样能写面板数据，
  只要同 uid），要么根本跑不起来。

## 12. FreeBSD（裸 jar，实验）

面板是单 jar，FreeBSD 上用系统 JDK 21 + 系统 Node/pnpm 就能跑；没有官方容器镜像，也不在
CI 的构建矩阵里——属于「能用，但没纳入发布验收」的平台。

已验证（FreeBSD 15.1 + openjdk21，amd64）：

| 能力 | 状态 |
|---|---|
| 面板、登录、设置、品牌列表 | 正常 |
| 交互式终端（Web Shell） | **支持**：`Pty.spawn` 走 `PosixPty`（`openpty` + `posix_spawn`），真机验证 openpty / resize / stdin / 退出码 |
| 转码 | 正常（ffmpeg 软件编码；没有 GPU 直通） |
| 托管 Node | **不可用**：nodejs.org 不发布 FreeBSD 构建，面板会明确拒绝，不会下载 Linux ELF；用系统 Node |
| dsh 实例 | **不可用**：`node-addon-require-builtin` 原生模块没有 FreeBSD 构建，上游源码也没有 FreeBSD 的 context reader，而 `dsh-app-boot` 启动时强依赖它；面板会直接拒绝安装 |
| opencode | **不可安装**：上游只发布 Linux / macOS / Windows 的二进制包，没有 FreeBSD 构建；品牌页会直接给出原因 |
| ZCode | **不可构建**：构建要装 Electron 桌面端，而 Electron 没有 FreeBSD 构建；实验性品类在 FreeBSD 上直接拒绝 |
| Minecraft 控制台 | pipe（日志 + 命令框），不是 PTY；启动横幅会写「PTY console not enabled」 |
| 系统指标页 | 大部分为空：CPU / 磁盘 / 网络 / GPU 依赖 `/proc`、`/sys`，FreeBSD 默认不挂 procfs |
| uid 探测与属主保护 | **支持**：`euid()` 与属主/权限检查走 `HostPlatform` 与 POSIX 属性（不依赖 `/proc`）；root 裸机运行时新文件会交还父目录非 root 属主 |
| 子进程降权到固定 uid 1000 | 仅容器内 root + util-linux `setpriv` 生效；裸机（非容器）上面板与 agent 同用户运行，不做固定 uid 1000 降权 |

### 12.1 OpenBSD（裸 jar，实验）

OpenBSD 是独立的 `OperatingSystem.OPENBSD` 枚举，不会落进 Linux 下载分支：

- **可用**：面板 HTTP/REST/WS 与登录设置、纯 JS 网页品牌（Kimi 等 `installableOn` 放行的品牌）与
  Web Shell PTY（`openpty` 优先 libc、libutil 兜底，`F_DUPFD_CLOEXEC` 使用 OpenBSD 值 **10**）、
  `pkg_add` 系统包管理（救援 root `pkg` 工具的 OpenBSD 支持）与系统 ffmpeg（`pkg_add ffmpeg`）。
- **明确不可用/拒绝**：托管 Node（用系统 `pkg_add node` + npm/corepack pnpm）、dsh 实例
  （原生 `node-addon-require-builtin` 无 OpenBSD 构建）、OpenCode 与 Grok（上游无二进制包）、
  Hermes 与 ComfyUI（无对应锁定 Python/glibc 依赖）、ZCode（Electron 无 OpenBSD 构建）、Octop
  （无 portable，且源码构建只允许 Linux/macOS）、MC 托管 JDK 自动下载（foojay 无 OpenBSD 源）。
  上述限制同时在品牌 `installableOn` / `DshVersionManager.installableOn` / `ZcodeBuilder` 与
  「平台兼容性」卡片里给出原因。
- **权限与指标**：euid 探测与属主保护可用；裸机非容器不降权到固定 uid 1000；未挂 procfs 时系统
  指标页大部分为空。OpenBSD 未纳入 CI 发布验收矩阵，未做真机回归背书。

这张表在面板里也有一份：**设置 → 通用 → 平台兼容性**（`GET /api/system/platform`），
显示当前内核版本、整体结论和逐项差异；`procfs` 是否挂载会在运行时探测（挂了就不再报
「系统指标为空」）。未纳入发布验收的平台（FreeBSD / OpenBSD / UNKNOWN）会展开这张卡。

准备：

```sh
pkg install openjdk21 node npm python3 ffmpeg gmake
# node 版本由 ports 决定；pnpm 可用 corepack 或 npm i -g pnpm
```

开机自启可以用 rc.d，把下面这段存成 `/usr/local/etc/rc.d/hdsl_web`（`chmod +x`）：

```sh
#!/bin/sh
# PROVIDE: hdsl_web
# REQUIRE: NETWORKING
# KEYWORD: shutdown
. /etc/rc.subr
name=hdsl_web
rcvar=hdsl_web_enable
pidfile="/home/dev/hdsl/hdsl.pid"
load_rc_config $name
: ${hdsl_web_enable:="NO"}

start_cmd="${name}_start"
stop_cmd="${name}_stop"
status_cmd="${name}_status"

hdsl_web_start() {
    /usr/bin/su dev -c "cd /home/dev && HOME=/home/dev \
      PATH=/home/dev/hdsl/bin:/usr/local/bin:/usr/bin:/bin \
      HDSL_DATA=/home/dev/hdsl/data HDSL_PORT=3080 \
      nohup /usr/local/bin/java -jar /home/dev/hdsl-web.jar \
      >> /home/dev/hdsl/hdsl.log 2>&1 & echo \$! > /home/dev/hdsl/hdsl.pid"
}
hdsl_web_stop() {
    [ -s "${pidfile}" ] && kill "$(cat "${pidfile}")" 2>/dev/null
    sleep 2
    [ -s "${pidfile}" ] && kill -9 "$(cat "${pidfile}")" 2>/dev/null
    rm -f "${pidfile}"
}
hdsl_web_status() {
    if [ -s "${pidfile}" ] && kill -0 "$(cat "${pidfile}")" 2>/dev/null; then
        echo "${name} is running as pid $(cat "${pidfile}")."
    else
        echo "${name} is not running."
        return 1
    fi
}
run_rc_command "$1"
```

升级：停服务 → 覆盖 `/home/dev/hdsl-web.jar` → 起服务。`/data` 不动。

## 13. Windows 自带运行时的可执行包（绿色版 + 安装器）

这个包**只给 Windows 用**：**exe 带着自己的 `runtime/`**，数据目录就在程序旁边，
整个目录拷走就是一次迁移。其它平台直接用 `hdsl-web-<版本>.jar`。

发布形态有两个，**绿色版是主产物**：

| 产物 | 形态 | 用途 |
|---|---|---|
| `HDSL-web-<版本>-windows-<arch>.exe` | **单文件绿色版**：exe 内嵌整套 app-image；首次双击在它旁边解出 `HDSL/` 并启动，之后直接启动 | **Windows 产物里 Release 只挂它**：单个 exe，不写注册表、不装东西，删 `HDSL/` 即卸载 |
| `HDSL-web-<版本>-windows-<arch>-setup.exe` | jpackage 安装器（需要 WiX 3.x） | 只进 CI artifact，不上 Release——避免用户点开安装向导 |

exe 是一个 Go 写的启动器（`packaging/portable-launcher`），内嵌 app-image 与版本标记：

- 旁边没有 `HDSL/`，或标记里的版本与 exe 不一致 → 先解压/覆盖，再启动；
- 已经装好且版本一致 → 跳过解压，直接起 `HDSL/HDSL.exe`；
- 升级只覆盖程序文件，`HDSL/data/` 原样保留；解压先写临时文件再改名，失败不会留半个 exe。

解出来的 `HDSL.exe` 带控制台窗口（`--win-console`）：面板是服务，那个窗口就是日志；
关掉窗口等于停止面板。

> 打包脚本：`package.cmd`（Windows）一键出单文件绿色版 exe（自检 JDK 17+ / jpackage /
> jlink / Node 20+ / npm / Go，版本取最近 git tag；没有 Go 时退回落 zip）；`package.sh`
> 在 Linux/macOS 出宿主格式的 app-image zip，只用于本机自测。细分任务仍是 `./gradlew jpackageImage`（免安装目录）/
> `jpackageInstaller`（安装器）。
> **jlink 与 jpackage 都不是跨平台的**——Windows 的 exe 必须在 Windows 上跑，所以
> CI 里 `.github/workflows/package.yml` 在 windows-latest（amd64）与
> windows-11-arm（arm64）各出完整产物，文件名带架构后缀。手动触发只留 artifact；
> tag 上绿色版 exe 挂到对应 Release（安装器只留 artifact）。

### 13.1 数据目录：跟着程序走

解析顺序（启动日志会打印选中的那条和来源）：

| 顺序 | 条件 | 数据目录 |
|---|---|---|
| 1 | 设了 `HDSL_DATA` | 它（空白值不算设） |
| 2 | 自包含包（`<install>/app/*.jar` 旁边有 `<install>/runtime/`） | `<install>/data` |
| 3 | 程序目录下有 `hdsl-portable` 这个空文件 | `<程序目录>/data` |
| 4 | 以上都不是 | `./data`（工作目录，一直以来的行为） |

第 2 条就是 exe 的情形：双击 `HDSL.exe` → 数据落在 `HDSL/data/`，不需要任何配置。
第 3 条让**普通 jar 今天就能当便携版用**：

```bash
mkdir hdsl && cp hdsl-web.jar hdsl/ && touch hdsl/hdsl-portable
cd /   # 从别处启动也一样
java -jar ~/hdsl/hdsl-web.jar    # 数据在 ~/hdsl/data/，不在 /data
```

容器与 systemd 部署不受影响：Dockerfile 里 `ENV HDSL_DATA=/data` 是显式设的，
systemd 单元也写了 `Environment=HDSL_DATA=...`，第 1 条永远优先。

**安装目录不可写时**（Windows 安装器默认 Program Files），第 2 条会改放到
`%LOCALAPPDATA%\HDSL-web`，并在启动日志里写明原因。装到用户可写目录时仍是便携模式。

### 13.1.1 怎么构建，以及验过什么

先备好前端与两套 Pi Agent Host 依赖（Gradle 的 `processResources` 会把它们一起打进 jar，缺
`brands/pi-web/out/host/manifest.json` 或 `brands/pi-agegr/out/host/manifest.json` 会被对应检查任务拒绝）：

```powershell
Push-Location web; npm ci; Pop-Location
Push-Location brands/pi-web; npm ci; Pop-Location
Push-Location brands/pi-agegr; npm ci --ignore-scripts; Pop-Location

.\gradlew.bat jpackageImage -PreleaseVersion=0.7.30    # build/jpackage/out/HDSL/
.\gradlew.bat jpackageInstaller -PreleaseVersion=0.7.30 # build/jpackage/installer/HDSL-0.7.30.exe
```

CI 再把 `HDSL/` 内嵌进 Go 启动器，产出单文件 `HDSL-web-<版本>-windows-<arch>.exe`。一键脚本
`package.sh` / `package.cmd` 会自动安装 `web`、`brands/pi-web` 和 `brands/pi-agegr` 三处依赖后再调 Gradle。
Linux/macOS 本地跑 `./gradlew shadowJar` 同样要先在 `web` 与 `brands/pi-web` 执行 `npm ci`，并在
`brands/pi-agegr` 执行 `npm ci --ignore-scripts`（或先在两个 Pi 目录各跑一次 `npm run build` 留下 `out/host`）。

不带 `-PreleaseVersion` 时版本是开发版 `0.1.0`（jpackage 只收数字）；CI 从 tag 自动传。

Windows 的 layout 是 `<install>/app/*.jar` + `<install>/runtime/`，
`PortableInstall.bundleHome()` 把 `<install>` 认出来，数据落 `<install>/data`
（不会钻进 `app/` 或 `runtime/`）。

**app-image 的启动链路在 Linux 上用同一套 jlink 模块表与 jpackage 参数验证过**
（产物是宿主格式，不等于 Windows 包本身）：

- 产物 251 MB（runtime 104 MB + app 148 MB，jar 里含前端与 Studio）
- `PATH` 里**完全没有 java** 也能启动并响应 `/api/health`——确实跑在自带 runtime 上
- 数据落在 `<安装目录>/data/`（auth / certs / chat / logs …），不需要任何配置
- 启动日志没有「缺少模块」的告警
- 同一个进程里 MC 那行老实地报 `Cannot run program "java"`——**没有**偷偷拿包内
  runtime 去跑第三方程序（§13.2.1 的默认关闭策略生效）

**Windows 的 exe 由 CI 在 windows-latest / windows-11-arm 上构建**；第一次拿到包时
请至少确认：双击能起、控制台有日志、`<安装目录>/data` 出现、浏览器能打开首页。
控制台若中文乱码，先 `chcp 65001`——那是控制台的代码页，日志文件
（`<data>/logs/`）始终是 UTF-8。

图标：`scripts/make-ico.mjs` 从 256×256 PNG 生成 .ico（PNG 内嵌是 Vista 起的合法
形式，不需要 ImageMagick）。

### 13.2 运行时模块：jlink 裁剪必须带的清单

`PortableInstall.REQUIRED_MODULES` 是 `--add-modules` 的依据，分两半。

**前半：面板自己要的。** 两个 jar 的 `jdeps --multi-release 21 --print-module-deps`
实测并集，加上 jdeps 看不见的三项（反射 / 服务提供者加载，漏了只会在用到时才炸）：

| 模块 | 谁在用 | 缺了的症状 |
|---|---|---|
| `java.logging` | Studio 的 slf4j 绑定是 `slf4j-jdk14`，运行时才绑到 JUL | Studio 起不来或日志全丢 |
| `jdk.crypto.ec` | ACME 签发的证书多为 ECDSA | HTTPS 握手失败，报错了与「模块」二字无关 |
| `jdk.localedata` | 日期/数字本地化 | 中文界面退化成英文格式 |

**后半：通用 JRE。** 自带运行时的包要能在**离线环境**兜底跑 Minecraft 服务端
（`mc.allow_bundled_java`，默认关，见 §13.2.1），所以清单放宽到「第三方 Java 程序
基本够用」：`java.compiler`、`java.prefs`、`java.scripting`、`java.sql.rowset`、
`java.xml`、`jdk.charsets`、`jdk.zipfs`、`jdk.unsupported`、`jdk.jfr`、`jdk.httpserver`、
`jdk.naming.dns`、`jdk.attach`、`jdk.jdwp.agent` 等。

这不是拍脑袋，是量过的（JDK 21 的 jlink，`--compress=zip-6`）：

| 清单 | 体积 | 跑 MC 1.21.11 |
|---|---|---|
| 只有前半（15 个模块） | 69 MB | ❌ `NoClassDefFoundError` ← `No jar file system provider found`（缺 `jdk.zipfs`） |
| 前半 + 通用 JRE | **86 MB** | ✅ `Done (1.581s)!`，空转 60 秒后正常 pause |

差 17 MB，换来的是「离线兜底真的能起服务端」。而那个失败正说明了为什么必须量：
报错里一个「模块」都没提，用户只会看到几屏类加载异常。

**两条纪律**：

- **jdeps 是静态分析**，改依赖后要重跑；清单必须用真实包冒烟过才算数——启动 +
  出一张缩略图（`java.desktop`）+ 连一次 TLS（`jdk.crypto.ec`）+ 开一次 Studio
  （`java.sql`）+ **起一个 MC 服务端**。启动时面板会点一遍名（`missingModules()`），
  缺哪个直接 WARN 出来说缺哪个。
- **别写 `java.se`**。它是聚合模块、自己没有包，在 classpath 启动的 JVM 里不一定在
  boot layer，`missingModules()` 会误报缺它。把成员逐个列出来更准。

**版本是另一回事**：包内 runtime 跟着打包用的 JDK 走。JDK 21 的 runtime 跑不了要
Java 25 的 MC 26.x——那不是清单能解决的，联网环境仍然该走托管 JRE（它会按 MC 版本
下对应的 JDK）。

### 13.2.1 包内 runtime 只给面板自己用（离线兜底是按需出现的开关）

jlink 裁出来的 runtime 是**按面板的依赖**裁的。模块清单已经放宽到通用 JRE 级别
（§13.2，实测能跑 MC 1.21.11），但它仍然**不是**受支持的 MC 运行时：版本跟着打包用
的 JDK 走（JDK 21 跑不了要 Java 25 的 MC 26.x），也没有人在真机上长期验证过。

所以拿它跑 Minecraft 服务端是一条**默认关闭、按需出现**的离线兜底：

| 谁在用 | 用包内 runtime 吗 | 为什么 |
|---|---|---|
| 面板自己的子进程（socket 查询 helper、Studio） | **用** | 只依赖面板已有的模块，用包内 runtime 反而保证版本一致 |
| Minecraft 服务端 / 整合包（第三方程序） | **默认不用** | 缺模块的报错跟「模块」两个字毫无关系；版本也可能不够 |

`McRuntime.resolveJava` 在自包含包里的顺序：显式配置的 `mc.java_path` → `JAVA_HOME` →
`PATH` → 失败（日志指出「设置 → Java 运行时」或把 java 放进 PATH）。
`PortableInstall.isBundledRuntime()` 是这条分叉的唯一判据，靠 `app/` + `runtime/`
布局识别，不靠猜；普通 jar 形态下顺序不变（面板跑在哪个 java 上就用哪个）。

**设置项只在三个条件同时成立时出现**（`GET /api/mc/java/runtimes` 的 `bundled` 字段，
前端据此决定渲染不渲染）：

1. `present` —— 跑在自包含包里；
2. `noOtherJava` —— `JAVA_HOME`/`PATH` 没有 java，**且**托管目录是空的；
3. `offline` —— 托管 JRE 的来源连不上（HEAD 一下 Adoptium API，2 秒超时，结果缓存
   5 分钟；探的是真实来源，不是随便 ping 一个公网地址——能连上别的网站不等于下得了 JDK）。

前两条是事实，第三条会随网络变。探测可能误判（内网镜像、代理、白名单出口），所以
`POST /api/mc/java/bundled` 接受 `confirmOffline: true`——那是运维在说「探测不算数，
这台机器确实没有外网」，界面上对应「点此确认并允许包内 Java」。关掉无条件允许。

改动**立即生效**（`McRuntime.refreshJavaBin`），不用重启面板——离线环境恰恰最不方便
重启。它只重算「默认值」那一层：实例自己 pin 的、运维在 `mc.java_path` 里显式写过的
都不受影响。

实测（把 jar 放进 `app/` 并造一个 `runtime/` 目录，即等价于 exe 布局）：

```
bundled: { present: true, noOtherJava: false, offline: false, usable: false }
POST {"enabled":true} → 409 bundled_java_not_needed
```

三个条件缺一，开关既不显示也打不开。

### 13.3 Studio 怎么找到 java

`StudioSource.javaExecutable()` 用的是面板自己这个运行时的 `java.home/bin/java`
（Windows 上优先 `java.exe`）。自包含包里 `java.home` 就指向包内 `runtime/`，
所以 Studio 天然跟着用同一份运行时，不需要宿主装 JDK，也不用额外配置。

### 13.4 Windows 地板：终端要 10 1809，面板本身不拦

**先分清两件事**：浏览器终端的地板 ≠ 面板的地板。

| | 地板 | 低于它会怎样 |
|---|---|---|
| 浏览器终端 | Windows 10 1809（build 17763） | 终端不可用（`CreatePseudoConsole` 1809 才有） |
| 面板（jar） | 取决于 JVM | **照常跑**——Win7 装了能用的 JVM 就该让它起来 |

所以启动时**只警告、不退出**。低于 1809 时日志里出现一条：

```
这个系统低于 Windows 10 1809（build 17763），浏览器终端不可用——它依赖
CreatePseudoConsole，1809 才引入。面板其余功能照常。这台机器报告的是 Windows 6.3（build 9600）。
```

终端真被用到时还有两道兜底：`ConPty.detect()` 直接判定不支持，终端路由返回 409 并带
`ConPty.UNSUPPORTED_MESSAGE`。拦在启动那一步是错的——会为一个用不上的功能拖垮整台面板。

判定刻意保守（`PortableInstall.terminalUnavailableOnWindows`）：只在**确定**太旧时说话——
`major < 10` 一定没有 ConPTY；`major == 10` 且报得出 build 才按 build 判；报不出 build
（`os.version` 只有 `major.minor`）时不说，交给终端自己报。Windows 11 报 `10.0.22000`，
所以 `major == 10` 这一路同时覆盖 10 和 11。

**exe 那边保证不了，这是预期的**：自带运行时的包继承 JDK 21 自己的 Windows 10 地板
（JDK 21 的认证平台就是 Windows 10 x64），在 Win7 上可能连 JVM 都起不来——那时用户看到的
是 JVM/Windows 的报错，轮不到我们说话。要让安装器在那之前拦住，得靠安装器声明最低系统
版本（MSI / Inno Setup 的 `MinVersion`）；jpackage 本身不暴露 PE 的 subsystem version，
留到写打包脚本时处理。

一句话：**jar 随地大小跑（有能用的 JVM 就行），终端要 1809，exe 只保证 Win10+。**
