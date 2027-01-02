import { useEffect, useRef, useState } from "react";
import { api } from "../api";
import { toast } from "../store";
import type { CodexLoginStatus, ExternalInstance } from "../types";
import { errMsg } from "../utils";
import { Dialog } from "./Dialog";

/// Codex 实例的登录弹窗：不打开 TUI 也能完成登录。凭据写在实例自己的
/// `CODEX_HOME/auth.json`（实例卷内，重启/重建容器不丢），同实例的 TUI 与
/// Web 工作台共享。
///
/// 两种方式：
/// - **设备码**（ChatGPT 账号）：后端拉起 `codex login --device-auth`，这里
///   展示授权 URL 与用户码，新标签打开官方授权页；轮询状态直到 auth.json
///   出现。关掉弹窗时若流程未完成则取消（后端的流程本身也有 15 分钟 TTL）。
/// - **API key**：走后端 `codex login --with-api-key`（stdin 传递，不落地、
///   不回显）。
export function CodexLoginDialog({
  inst,
  onClose,
}: {
  inst: ExternalInstance | null;
  onClose: () => void;
}) {
  const [status, setStatus] = useState<CodexLoginStatus | null>(null);
  const [busy, setBusy] = useState(false);
  const [apiKey, setApiKey] = useState("");
  const [tab, setTab] = useState<"device" | "apikey">("device");
  const idRef = useRef<string | null>(null);
  idRef.current = inst?.id ?? null;

  useEffect(() => {
    if (!inst) {
      setStatus(null);
      setApiKey("");
      return;
    }
    let alive = true;
    const load = async () => {
      try {
        const next = await api.codexLoginStatus(inst.id);
        if (alive) setStatus(next);
      } catch (e) {
        if (alive) toast("error", `读取 Codex 登录状态失败：${errMsg(e)}`);
      }
    };
    void load();
    // 设备码流程进行中才轮询；完成（auth.json 出现）后停。
    const timer = window.setInterval(() => {
      setStatus((cur) => {
        if (cur?.device?.running && !cur.loggedIn) void load();
        return cur;
      });
    }, 2000);
    return () => {
      alive = false;
      window.clearInterval(timer);
    };
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [inst?.id]);

  const close = async () => {
    // 未完成的设备码流程随弹窗关闭取消；已登录的无流程可取消。
    const id = idRef.current;
    if (id && status?.device?.running && !status.loggedIn) {
      try {
        await api.codexLoginCancel(id);
      } catch {
        // 后端流程自己有 TTL，取消失败不阻塞关闭。
      }
    }
    onClose();
  };

  const startDevice = async () => {
    if (!inst) return;
    setBusy(true);
    try {
      const next = await api.codexLoginStart(inst.id, { mode: "device" });
      setStatus(next);
      if (next.device?.url) window.open(next.device.url, "_blank", "noopener");
    } catch (e) {
      toast("error", `发起设备码登录失败：${errMsg(e)}`);
    } finally {
      setBusy(false);
    }
  };

  const submitApiKey = async () => {
    if (!inst || !apiKey.trim()) return;
    setBusy(true);
    try {
      const next = await api.codexLoginStart(inst.id, { mode: "api-key", key: apiKey.trim() });
      setStatus(next);
      setApiKey("");
      if (next.loggedIn) toast("success", "Codex 已登录");
      else toast("error", `登录未成功${next.output ? `：${next.output}` : ""}`);
    } catch (e) {
      toast("error", `API key 登录失败：${errMsg(e)}`);
    } finally {
      setBusy(false);
    }
  };

  const device = status?.device;
  return (
    <Dialog
      open={inst !== null}
      title={`Codex 登录 · ${inst?.name ?? ""}`}
      onClose={() => void close()}
    >
      {inst && (
        <div style={{ display: "grid", gap: 12 }}>
          <div className="comp-row">
            <span className="comp-label">状态</span>
            <span className="comp-value">
              {status == null ? "读取中…" : status.loggedIn ? "已登录" : "未登录"}
              {status?.loggedIn && (
                <span style={{ fontSize: 12, color: "var(--monet-on-surface-variant)" }}>
                  {"　"}凭据在实例目录内，TUI 与 Web 工作台共享
                </span>
              )}
            </span>
          </div>

          <div style={{ display: "flex", gap: 8 }}>
            <button
              className={`btn ${tab === "device" ? "btn-raised" : "btn-outline"} ripple-host`}
              style={{ height: 30 }}
              onClick={() => setTab("device")}
            >
              设备码（ChatGPT 账号）
            </button>
            <button
              className={`btn ${tab === "apikey" ? "btn-raised" : "btn-outline"} ripple-host`}
              style={{ height: 30 }}
              onClick={() => setTab("apikey")}
            >
              API key
            </button>
          </div>

          <div className="hint" style={{ fontSize: 12, lineHeight: 1.6 }}>
            想使用面板账户体系里已配好的第三方模型（如 DeepSeek、通义千问、OpenRouter 等 OpenAI 兼容账户）：关闭本弹窗，在下方实例卡片上的「账户」下拉框选择账户并保存，然后启动/重启实例即可生效。无需在新窗口重复填密钥；Anthropic 原生协议账户需要协议转换中转，暂不支持直连。
          </div>

          {tab === "device" && (
            <div style={{ display: "grid", gap: 8 }}>
              {device?.running && !status?.loggedIn ? (
                <>
                  {device.url && (
                    <div className="comp-row">
                      <span className="comp-label">授权页</span>
                      <span className="comp-value mono" style={{ wordBreak: "break-all" }}>
                        <a href={device.url} target="_blank" rel="noreferrer noopener">
                          {device.url}
                        </a>
                      </span>
                    </div>
                  )}
                  {device.code && (
                    <div className="comp-row">
                      <span className="comp-label">用户码</span>
                      <span className="comp-value mono" style={{ fontSize: 18, letterSpacing: 2 }}>
                        {device.code}
                      </span>
                    </div>
                  )}
                  {!device.url && (
                    <span style={{ fontSize: 12 }}>正在等待 CLI 输出授权地址…</span>
                  )}
                  <span style={{ fontSize: 12, color: "var(--monet-on-surface-variant)" }}>
                    在打开的页面里完成授权，这里会自动变成「已登录」。
                  </span>
                </>
              ) : (
                <span style={{ fontSize: 13, lineHeight: 1.7 }}>
                  适合浏览器能打开 OpenAI 授权页的场景：点「发起设备码登录」会新标签打开官方
                  授权页，把这里显示的用户码填进去即可。
                </span>
              )}
              {device?.output && (
                <pre className="mono" style={{ fontSize: 11, maxHeight: 120, overflow: "auto", margin: 0, whiteSpace: "pre-wrap" }}>
                  {device.output}
                </pre>
              )}
              <div>
                <button
                  className="btn btn-raised ripple-host"
                  style={{ height: 32 }}
                  disabled={busy || (device?.running && !status?.loggedIn)}
                  onClick={() => void startDevice()}
                >
                  {device?.running && !status?.loggedIn ? "等待授权中…" : "发起设备码登录"}
                </button>
              </div>
            </div>
          )}

          {tab === "apikey" && (
            <div style={{ display: "grid", gap: 8 }}>
              <span style={{ fontSize: 13, lineHeight: 1.7 }}>
                粘贴 OpenAI API key。key 只通过子进程标准输入传给 `codex login`，面板不保存、
                不回显。
              </span>
              <input
                className="input"
                type="password"
                placeholder="sk-..."
                value={apiKey}
                disabled={busy}
                onChange={(e) => setApiKey(e.target.value)}
                onKeyDown={(e) => {
                  if (e.key === "Enter") void submitApiKey();
                }}
              />
              <div>
                <button
                  className="btn btn-raised ripple-host"
                  style={{ height: 32 }}
                  disabled={busy || !apiKey.trim()}
                  onClick={() => void submitApiKey()}
                >
                  {busy ? "登录中…" : "用 API key 登录"}
                </button>
              </div>
            </div>
          )}
        </div>
      )}
      <div className="dialog-actions">
        <button className="btn btn-text dim" onClick={() => void close()}>
          关闭
        </button>
      </div>
    </Dialog>
  );
}
