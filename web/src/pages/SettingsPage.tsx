import { lazy, Suspense, useEffect, useReducer, useState } from "react";
import { useNavigate, useSearchParams } from "react-router-dom";
import { api, ApiError, isNotImplemented, type NetworkTrust } from "../api";
import { ConfirmDialog, Dialog } from "../components/Dialog";
import { BrandManagementPanel } from "../components/BrandManagementPanel";
import { LegalCard } from "../components/LegalCard";
import { McAboutCard } from "../components/McAboutCard";
import { LogsCard } from "../components/LogsCard";
import { SystemMonitorCard } from "../components/SystemMonitorCard";
import { StorageCard } from "../components/StorageCard";
import { PlainSurfaceCard } from "../components/PlainSurfaceCard";
import { FileDropInput } from "../components/FileDropInput";
import { ProgressBar } from "../components/ProgressBar";
import {
  AddIcon,
  CheckCircleIcon,
  CheckIcon,
  CloseIcon,
  DeployedCodeFillIcon,
  DeployedCodeIcon,
  DownloadIcon,
  ErrorIcon,
  ExtensionIcon,
  InfoFillIcon,
  InfoIcon,
  KeepIcon,
  LocalCafeFillIcon,
  LocalCafeIcon,
  RefreshIcon,
  StadiaControllerFillIcon,
  StadiaControllerIcon,
  StyleFillIcon,
  StyleIcon,
  TuneIcon,
  WarningIcon,
  PublicIcon,
  PhotoCameraIcon,
} from "../components/icons";
import { SubSideBar } from "../components/SideBar";
import { McJavaRuntimeCard } from "../components/McJavaRuntimeCard";
import { rescueApi, type RescueStatus } from "../rescue/rescueApi";
import { requestDeveloperPassword, isElevationRequired } from "../elevation";
import { refreshSetupStatus, setSetupHidden, setupSummary, useSetupHidden, useSetupStatus } from "../setup";
import { I18N } from "../i18n";
import { logout, setState, toast, useAppState } from "../store";
import { bindSystemThemeListener, DEFAULT_SEED, resetSeed, setSeed, setThemeMode, useThemeMode, useThemeSeed, type ThemeMode } from "../theme";
import {
  deleteWallpaper,
  refreshWallpapers,
  setWallpaperId,
  uploadWallpaper,
  useWallpaperId,
  useWallpapers,
} from "../wallpaper";
import type {
  AgentGrantRow,
  AgentPasswordStatus,
  AcmeSettings,
  AcmeCredentialProfile,
  CertificateEntry,
  CertificateInput,
  CertificatesResponse,
  DeveloperGuardScope,
  TerminalMouseMode,
  DeveloperStatus,
  DoctorCheck,
  DoctorReport,
  BootstrapReport,
  EmergencyStopPreview,
  PanelInfo,
  PlatformCompatibility,
  Health,
  RegistrySettings,
  RegistryTestResult,
  TlsSettings,
  TlsUploadResult,
  DeveloperInstall,
  ForceStopResult,
} from "../types";
import { errMsg, formatDateTime, formatUptime, registryError } from "../utils";
import { savePageScreenshot } from "../screenshot";
import { useServerVersion } from "../version";

/// 开发者守卫四档的中文名，按钮与状态行共用。
const GUARD_SCOPE_LABEL: Record<DeveloperGuardScope, string> = {
  off: "关闭",
  proxy: "只反代",
  instance: "反代 + 实例操作",
  all: "全部 API",
};

/// 把剩余秒数写成 "47 分 12 秒" / "58 秒"。
function formatRemaining(seconds: number | undefined): string {
  const total = Math.max(0, Math.floor(seconds ?? 0));
  if (total <= 0) return "0 秒";
  const minutes = Math.floor(total / 60);
  const rest = total % 60;
  return minutes > 0 ? `${minutes} 分 ${rest} 秒` : `${rest} 秒`;
}

type SettingsTab =
  | "general"
  | "node"
  | "java"
  | "appearance"
  | "download-source"
  | "brands"
  | "tls"
  | "developer"
  | "doctor"
  | "about";

const TLS_SOURCE_LABEL: Record<string, string> = {
  none: "HTTP 明文",
  "self-signed": "自签证书",
  uploaded: "上传证书（PEM）",
  pkcs12: "上传证书（PKCS#12）",
  acme: "ACME 证书",
};

export function SettingsPage() {
  const [searchParams, setSearchParams] = useSearchParams();
  const tabParam = searchParams.get("tab");
  const tab: SettingsTab = (
    [
      "general",
      "node",
      "java",
      "appearance",
      "download-source",
      "brands",
      "tls",
      "developer",
      "doctor",
      "about",
    ] as SettingsTab[]
  ).includes(tabParam as SettingsTab)
    ? (tabParam as SettingsTab)
    : "general";
  const setTab = (t: SettingsTab) => setSearchParams({ tab: t }, { replace: true });
  const version = useServerVersion();
  const [capturing, setCapturing] = useState(false);

  useEffect(() => bindSystemThemeListener(), []);

  const capture = async () => {
    if (capturing) return;
    setCapturing(true);
    try {
      toast("success", await savePageScreenshot(I18N["settings"], version));
    } catch (e) {
      toast("error", `截图失败：${e instanceof Error ? e.message : String(e)}`);
    } finally {
      setCapturing(false);
    }
  };

  return (
    <div className="page-with-sidebar">
      <SubSideBar
        activeKey={tab}
        onSelect={(k) => setTab(k as SettingsTab)}
        bottom={
          <button
            className="side-item ripple-host"
            disabled={capturing}
            title="把当前设置页导出为长图"
            onClick={() => void capture()}
          >
            <span className="side-graphic">
              <PhotoCameraIcon size={20} />
            </span>
            <span className="side-text">
              <span className="side-title">{capturing ? "正在生成…" : "长截图"}</span>
            </span>
          </button>
        }
        sections={[
          {
            items: [
              {
                key: "general",
                title: I18N["dsh.settings.general"],
                icon: <StadiaControllerIcon size={20} />,
                iconActive: <StadiaControllerFillIcon size={20} />,
              },
              {
                key: "node",
                title: I18N["dsh.node.title"],
                icon: <LocalCafeIcon size={20} />,
                iconActive: <LocalCafeFillIcon size={20} />,
              },
              {
                key: "java",
                title: "Java 运行时",
                icon: <DeployedCodeIcon size={20} />,
                iconActive: <DeployedCodeFillIcon size={20} />,
              },
            ],
          },
          {
            title: I18N["launcher"],
            items: [
              {
                key: "appearance",
                title: I18N["dsh.settings.appearance"],
                icon: <StyleIcon size={20} />,
                iconActive: <StyleFillIcon size={20} />,
              },
              {
                key: "download-source",
                title: I18N["settings.launcher.download_source"],
                icon: <DownloadIcon size={20} />,
              },
              {
                key: "brands",
                title: "品牌实例",
                icon: <ExtensionIcon size={20} />,
              },
              {
                key: "tls",
                title: "证书管理",
                icon: <KeepIcon size={20} />,
              },
              {
                key: "developer",
                title: "开发者模式",
                icon: <DeployedCodeIcon size={20} />,
                iconActive: <DeployedCodeFillIcon size={20} />,
              },
            ],
          },
          {
            title: I18N["help"],
            items: [
              {
                key: "doctor",
                title: "运行环境",
                icon: <CheckCircleIcon size={20} />,
              },
              {
                key: "about",
                title: I18N["about"],
                icon: <InfoIcon size={20} />,
                iconActive: <InfoFillIcon size={20} />,
              },
            ],
          },
        ]}
      />
      <div
        className="page-content scroll"
        key={tab}
        data-screenshot-root
        style={{ gap: 8, animation: "slide-up-fade-in 400ms var(--ease)" }}
      >
        {tab === "general" && <GeneralTab />}
        {tab === "node" && <NodeTab />}
        {tab === "java" && <JavaTab />}
        {tab === "appearance" && <AppearanceTab />}
        {tab === "download-source" && <DownloadSourceTab />}
        {tab === "brands" && <BrandManagementPanel />}
        {tab === "tls" && <TlsTab />}
        {tab === "developer" && <DeveloperTab />}
        {tab === "doctor" && <RuntimeTab />}
        {tab === "about" && <AboutTab />}
      </div>
      {capturing && (
        <div className="capture-mask" role="status" aria-live="polite">
          <span className="spinner" />
          <span>正在生成长图…</span>
        </div>
      )}
    </div>
  );
}

/* ---------------- 通用：服务器信息 + 账户会话 ---------------- */

const PLATFORM_LEVEL_LABEL: Record<PlatformCompatibility["level"], string> = {
  supported: "支持",
  limited: "受限",
  unsupported: "不支持",
};

const PLATFORM_LEVEL_TONE: Record<PlatformCompatibility["level"], string> = {
  supported: "running",
  limited: "warn",
  unsupported: "failed",
};

/** 通用页里的部署检查开关：只控制显示，不控制检测与硬拦。 */
function SetupCheckCard() {
  const hidden = useSetupHidden();
  const status = useSetupStatus();
  return (
    <>
      <div className="section-caption">
        <InfoIcon size={16} />
        首次使用
      </div>
      <div className="card">
        <div className="comp-row">
          <span className="comp-label">显示部署检查</span>
          <span className="comp-value">
            <label className="input-check">
              <input
                type="checkbox"
                checked={!hidden}
                onChange={(event) => setSetupHidden(!event.target.checked)}
              />
              <span>首页状态卡片和侧栏入口（硬拦不受影响）</span>
            </label>
          </span>
        </div>
        <div className="comp-row">
          <span className="comp-label">检查结果</span>
          <span className="comp-value" style={{ fontSize: 12, color: "var(--monet-on-surface-variant)" }}>
            {status ? setupSummary(status) : "读取中…"}
          </span>
          <button className="btn btn-text" style={{ height: 28 }} onClick={() => void refreshSetupStatus(true)}>
            重新检查
          </button>
        </div>
      </div>
    </>
  );
}

function GeneralTab() {
  const s = useAppState();
  const nav = useNavigate();
  const [health, setHealth] = useState<Health | null>(null);
  const [panel, setPanel] = useState<PanelInfo | null>(null);
  const [platform, setPlatform] = useState<PlatformCompatibility | null>(null);
  const [loadedAt, setLoadedAt] = useState(0);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);
  const [, tick] = useReducer((x: number) => x + 1, 0);

  const load = async () => {
    setLoading(true);
    setError(null);
    try {
      const h = await api.health();
      setHealth(h);
      setLoadedAt(Date.now());
      // 面板坐标是补充信息：拿不到也不该让整张卡变成错误。
      api.panelInfo().then(setPanel).catch(() => undefined);
      // 平台声明同理：老面板没有这个端点（404）时保持空白。
      api.platformCompatibility().then(setPlatform).catch(() => undefined);
    } catch (e) {
      setError(errMsg(e));
    } finally {
      setLoading(false);
    }
  };

  useEffect(() => {
    void load();
  }, []);

  useEffect(() => {
    if (!health) return;
    const timer = window.setInterval(() => tick(), 1000);
    return () => window.clearInterval(timer);
  }, [!!health]);

  const healthy = !!health && /^ok$/i.test(health.status);
  const uptime = health ? health.uptimeSec + Math.max(0, (Date.now() - loadedAt) / 1000) : null;

  const doLogout = async () => {
    await logout();
    nav("/login", { replace: true });
  };

  return (
    <>
      <div className="section-caption">
        <InfoIcon size={16} />
        服务器信息
      </div>
      <div className="card">
        {loading && !health ? (
          <div style={{ display: "flex", alignItems: "center", gap: 10, padding: 12 }}>
            <span className="spinner" />
            <span>正在获取服务器信息…</span>
          </div>
        ) : error && !health ? (
          <div style={{ display: "flex", alignItems: "center", gap: 8, padding: 12 }}>
            <ErrorIcon size={16} style={{ color: "var(--monet-error)" }} />
            <span>获取服务器信息失败:{error}</span>
            <button className="btn btn-outline ripple-host" style={{ marginLeft: "auto" }} onClick={() => void load()}>
              重试
            </button>
          </div>
        ) : health ? (
          <>
            <div className="comp-row">
              <span className="comp-label">状态</span>
              <span className="comp-value">
                <span className={`tag ${healthy ? "running" : "failed"}`}>{healthy ? "正常" : health.status}</span>
              </span>
            </div>
            <div className="comp-row">
              <span className="comp-label">服务端版本</span>
              <span className="comp-value">{health.version}</span>
            </div>
            <div className="comp-row">
              <span className="comp-label">运行时长</span>
              <span className="comp-value">{uptime != null ? formatUptime(uptime) : "—"}</span>
            </div>
            <div className="comp-row">
              <span className="comp-label">监听地址</span>
              <span className="comp-value mono">
                {panel ? `${panel.bindHost}:${panel.port}` : "—"}
              </span>
            </div>
            <div className="comp-row">
              <span className="comp-label">访问基址</span>
              <span className="comp-value mono">{panel ? panel.basePath || "/" : "—"}</span>
            </div>
            <div className="comp-row">
              <span className="comp-label">数据目录</span>
              <span className="comp-value mono" style={{ fontSize: 12, wordBreak: "break-all" }}>
                {panel?.dataDir ?? "—"}
              </span>
            </div>
            <div className="comp-row">
              <span className="comp-label">公开地址</span>
              <span className="comp-value mono" style={{ fontSize: 12, wordBreak: "break-all" }}>
                {panel?.publicBaseUrl || "—"}
              </span>
            </div>
            <div className="comp-row">
              <span className="comp-label">运行环境</span>
              <span className="comp-value mono">
                {panel ? `Java ${panel.java}` : health.java ? `Java ${health.java}` : "—"}
              </span>
            </div>
            <div className="comp-row">
              <span className="comp-label">平台</span>
              <span className="comp-value">
                {platform ? (
                  <span style={{ display: "inline-flex", alignItems: "center", gap: 8 }}>
                    <span className="mono" style={{ fontSize: 12 }}>
                      {platform.os} {platform.version} · {platform.arch}
                    </span>
                    {platform.level !== "supported" && (
                      <span className={`tag ${PLATFORM_LEVEL_TONE[platform.level]}`}>
                        {PLATFORM_LEVEL_LABEL[platform.level]}
                      </span>
                    )}
                  </span>
                ) : "—"}
              </span>
            </div>
            <div style={{ display: "flex", justifyContent: "flex-end", paddingTop: 6 }}>
              <button className="btn btn-text ripple-host" disabled={loading} onClick={() => void load()}>
                <RefreshIcon size={15} />
                {I18N["button.refresh"]}
              </button>
            </div>
          </>
        ) : null}
      </div>

      {platform && platform.level !== "supported" && (
        <>
          <div className="section-caption">
            <InfoIcon size={16} />
            平台兼容性
          </div>
          <div className="card">
            <div className="comp-row" style={{ alignItems: "flex-start" }}>
              <span className="comp-label">结论</span>
              <span className="comp-value" style={{ fontSize: 12, color: "var(--monet-on-surface-variant)" }}>
                {platform.summary}
              </span>
            </div>
            {platform.items.map((item) => (
              <div className="comp-row" key={item.id} style={{ alignItems: "flex-start" }}>
                <span className="comp-label" style={{ display: "flex", alignItems: "center", gap: 8 }}>
                  <span className={`tag ${PLATFORM_LEVEL_TONE[item.level]}`}>
                    {PLATFORM_LEVEL_LABEL[item.level]}
                  </span>
                  {item.title}
                </span>
                <span className="comp-value" style={{ fontSize: 12, color: "var(--monet-on-surface-variant)" }}>
                  {item.detail}
                </span>
              </div>
            ))}
          </div>
        </>
      )}

      <SetupCheckCard />

      <SystemMonitorCard />

      <StorageCard />

      <PlainSurfaceCard />

      <div className="section-caption">
        <InfoIcon size={16} />
        日志
      </div>
      <LogsCard />

      <div className="section-caption">
        <TuneIcon size={16} />
        修改密码
      </div>
      <PasswordCard />
      <div className="section-caption">
        <InfoIcon size={16} />
        修改用户名
      </div>
      <UsernameCard />

      <div className="section-caption">
        <InfoIcon size={16} />
        当前用户
      </div>
      <div className="card">
        <div className="comp-row">
          <span className="comp-label">用户名</span>
          <span className="comp-value">{s.username ?? "—"}</span>
        </div>
        <div className="comp-row">
          <span className="comp-label">账户</span>
          <span className="comp-value">
            <button className="btn btn-text" style={{ height: 28 }} onClick={() => nav("/accounts")}>
              {I18N["account"]}
            </button>
          </span>
        </div>
        <div style={{ display: "flex", justifyContent: "flex-end", paddingTop: 6 }}>
          <button className="btn btn-text danger ripple-host" onClick={() => void doLogout()}>
            退出登录
          </button>
        </div>
      </div>

      <div className="section-caption">
        <PublicIcon size={16} />
        界面语言
      </div>
      <div className="card">
        <div className="comp-row">
          <span className="comp-label">语言</span>
          <span className="comp-value">
            <select className="input" disabled style={{ maxWidth: 240 }} value="zh-Hans">
              <option value="zh-Hans">简体中文</option>
            </select>
          </span>
        </div>
        <p style={{ fontSize: 12, color: "var(--monet-on-surface-variant)", padding: "4px 8px 8px" }}>
          目前只提供中文界面。这里的位置是为将来接入其它语言留的——接口和文案表已经分开，加语言时这里会出现选项。
        </p>
      </div>
    </>
  );
}

/* ---------------- 修改用户名 ---------------- */

function UsernameCard() {
  const s = useAppState();
  const [name, setName] = useState(s.username ?? "");
  const [formError, setFormError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);

  // 用户名在别处变化（如重新登录）时同步输入框
  useEffect(() => setName(s.username ?? ""), [s.username]);

  const submit = async () => {
    const trimmed = name.trim();
    if (!trimmed || /\s/.test(trimmed) || trimmed.length > 32) {
      setFormError("用户名需为 1–32 位且不含空白字符");
      return;
    }
    setFormError(null);
    setBusy(true);
    try {
      const r = await api.changeUsername(trimmed);
      setState((st) => ({ ...st, username: r.username }));
      toast("success", trimmed === s.username ? "用户名未变化" : "用户名已更新");
    } catch (e) {
      toast("error", `修改用户名失败：${errMsg(e)}`);
    } finally {
      setBusy(false);
    }
  };

  return (
    <div className="card">
      <div className="comp-row">
        <span className="comp-label">新用户名</span>
        <span className="comp-value">
          <input
            className="input"
            style={{ flex: 1, minWidth: 220, fontWeight: 400 }}
            autoComplete="username"
            value={name}
            onChange={(e) => setName(e.target.value)}
            disabled={busy}
          />
        </span>
      </div>
      {formError && <div className="form-error">{formError}</div>}
      <div style={{ display: "flex", justifyContent: "flex-end", paddingTop: 6 }}>
        <button
          className="btn btn-raised ripple-host"
          disabled={busy || !s.username || name.trim() === s.username}
          onClick={() => void submit()}
        >
          {busy ? "提交中…" : "更新用户名"}
        </button>
      </div>
      <p style={{ fontSize: 12, color: "var(--monet-on-surface-variant)", padding: "4px 8px 0" }}>
        修改成功后，该账号在其它浏览器中的会话会被退出。
      </p>
    </div>
  );
}

/* ---------------- 修改密码 ---------------- */

function PasswordCard() {
  const [current, setCurrent] = useState("");
  const [next, setNext] = useState("");
  const [confirm, setConfirm] = useState("");
  const [formError, setFormError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);

  const submit = async () => {
    if (!current || !next) {
      setFormError("请输入当前密码和新密码");
      return;
    }
    if (next.length < 6) {
      setFormError("新密码至少 6 位");
      return;
    }
    if (next !== confirm) {
      setFormError("两次输入的新密码不一致");
      return;
    }
    setFormError(null);
    setBusy(true);
    try {
      await api.changePassword(current, next);
      setCurrent("");
      setNext("");
      setConfirm("");
      toast("success", "密码已更新");
    } catch (e) {
      const msg = e instanceof ApiError && e.status === 403 ? "当前密码错误" : errMsg(e);
      toast("error", `修改密码失败：${msg}`);
    } finally {
      setBusy(false);
    }
  };

  return (
    <div className="card">
      <div className="comp-row">
        <span className="comp-label">当前密码</span>
        <span className="comp-value">
          <input
            className="input"
            style={{ flex: 1, minWidth: 220, fontWeight: 400 }}
            type="password"
            autoComplete="current-password"
            value={current}
            onChange={(e) => setCurrent(e.target.value)}
            disabled={busy}
          />
        </span>
      </div>
      <div className="comp-row">
        <span className="comp-label">新密码</span>
        <span className="comp-value">
          <input
            className="input"
            style={{ flex: 1, minWidth: 220, fontWeight: 400 }}
            type="password"
            autoComplete="new-password"
            value={next}
            onChange={(e) => setNext(e.target.value)}
            disabled={busy}
          />
        </span>
      </div>
      <div className="comp-row">
        <span className="comp-label">确认新密码</span>
        <span className="comp-value">
          <input
            className="input"
            style={{ flex: 1, minWidth: 220, fontWeight: 400 }}
            type="password"
            autoComplete="new-password"
            value={confirm}
            onChange={(e) => setConfirm(e.target.value)}
            disabled={busy}
          />
        </span>
      </div>
      {formError && <div className="form-error">{formError}</div>}
      <div style={{ display: "flex", justifyContent: "flex-end", paddingTop: 6 }}>
        <button className="btn btn-raised ripple-host" disabled={busy} onClick={() => void submit()}>
          {busy ? "提交中…" : "更新密码"}
        </button>
      </div>
      <p style={{ fontSize: 12, color: "var(--monet-on-surface-variant)", padding: "4px 8px 0" }}>
        修改成功后，该账号在其它浏览器中的会话会被退出。
      </p>
    </div>
  );
}

/* ---------------- Node.js 工具链（裸部署一键供给） ---------------- */

function NodeTab() {
  const [status, setStatus] = useState<import("../api").NodeStatus | null>(null);
  const [installing, setInstalling] = useState<string | null>(null);
  const [taskMsg, setTaskMsg] = useState("");
  const [source, setSource] = useState<"mirror" | "official">("mirror");
  const [busy, setBusy] = useState(false);

  const reload = () => void api.nodeStatus().then(setStatus).catch((e) => toast("error", `读取状态失败：${errMsg(e)}`));
  useEffect(() => {
    reload();
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);

  // 任务轮询：node-install 走 TaskService，进度经 WS 进 store，但这里
  // 简单起见直接轮询任务列表（此页打开时才轮询）
  useEffect(() => {
    if (!installing) return;
    const timer = setInterval(() => {
      void api.tasks().then((tasks) => {
        const t = tasks.find((x) => x.id === installing);
        if (!t) return;
        setTaskMsg(`${t.state}: ${t.message ?? ""}`);
        if (t.state === "done" || t.state === "failed") {
          setInstalling(null);
          setTaskMsg("");
          toast(t.state === "done" ? "success" : "error", t.message ?? t.state);
          reload();
        }
      }).catch(() => undefined);
    }, 1000);
    return () => clearInterval(timer);
  }, [installing]);  // eslint-disable-line react-hooks/exhaustive-deps

  const doInstall = async () => {
    setBusy(true);
    try {
      const r = await api.nodeInstall({ source });
      setInstalling(r.taskId);
      setTaskMsg("running: …");
    } catch (e) {
      toast("error", `启动安装失败：${errMsg(e)}`);
    } finally {
      setBusy(false);
    }
  };

  const doUninstall = async (version: string) => {
    setBusy(true);
    try {
      await api.nodeUninstall(version);
      toast("success", `已卸载 Node.js ${version}`);
      reload();
    } catch (e) {
      toast("error", `卸载失败：${errMsg(e)}`);
    } finally {
      setBusy(false);
    }
  };

  const doInstallBun = async () => {
    setBusy(true);
    try {
      const r = await api.bunInstall();
      setInstalling(r.taskId);
      setTaskMsg("running: …");
    } catch (e) {
      toast("error", `启动 Bun 下载失败：${errMsg(e)}`);
    } finally {
      setBusy(false);
    }
  };

  const doUninstallBun = async (version: string) => {
    setBusy(true);
    try {
      await api.bunUninstall(version);
      toast("success", `已卸载 Bun ${version}`);
      reload();
    } catch (e) {
      toast("error", `卸载 Bun 失败：${errMsg(e)}`);
    } finally {
      setBusy(false);
    }
  };

  const doDefault = async (selection: string) => {
    setBusy(true);
    try {
      await api.nodeDefault(selection);
      toast("success", `全局默认已设为 ${selection === "auto" ? "自动" : selection}`);
      reload();
    } catch (e) {
      toast("error", `设置默认失败：${errMsg(e)}`);
    } finally {
      setBusy(false);
    }
  };

  const doDisable = async (version: string, disabled: boolean) => {
    setBusy(true);
    try {
      await api.nodeDisable(version, disabled);
      toast("success", `${disabled ? "已禁用" : "已启用"} Node.js ${version}`);
      reload();
    } catch (e) {
      toast("error", `${disabled ? "禁用" : "启用"}失败：${errMsg(e)}`);
    } finally {
      setBusy(false);
    }
  };

  const doUpdateChannel = async (name: string) => {
    setBusy(true);
    try {
      const r = await api.nodeChannelUpdate(name);
      if (r.taskId) {
        setInstalling(r.taskId);
        setTaskMsg(`更新 Node ${name} → ${r.version}`);
        toast("success", `开始安装 Node ${r.version}`);
      } else {
        toast("success", `Node ${name} 已指向 ${r.version}`);
        reload();
      }
    } catch (e) {
      toast("error", `更新失败：${errMsg(e)}`);
    } finally {
      setBusy(false);
    }
  };

  const doGc = async () => {
    if (!window.confirm("删除未使用且超出保留数的 Node.js 运行时？被实例、品牌或回退锚点占用的不会删除。")) {
      return;
    }
    setBusy(true);
    try {
      const r = await api.nodeGc(2);
      toast("success", r.removed.length > 0 ? `已清理：${r.removed.join("、")}` : "没有可清理的运行时");
      reload();
    } catch (e) {
      toast("error", `清理失败：${errMsg(e)}`);
    } finally {
      setBusy(false);
    }
  };

  const doMigrate = async (channel: string, consumers: import("../api").NodeConsumer[]) => {
    setBusy(true);
    try {
      for (const consumer of consumers) {
        if (consumer.kind === "instance") {
          await api.patchInstance(consumer.id, { nodeRuntime: channel });
        } else if (consumer.kind === "brand-instance" && consumer.brand) {
          await api.patchBrandInstance(consumer.brand as import("../types").BrandId, consumer.id, {
            nodeRuntime: channel,
          });
        }
      }
      toast("success", `已迁移 ${consumers.length} 个消费者到 Node ${channel}`);
      reload();
    } catch (e) {
      toast("error", `迁移失败：${errMsg(e)}`);
    } finally {
      setBusy(false);
    }
  };

  const changeConsumer = async (consumer: import("../api").NodeConsumer, value: string) => {
    setBusy(true);
    try {
      if (consumer.kind === "instance") {
        await api.patchInstance(consumer.id, { nodeRuntime: value });
      } else if (consumer.kind === "brand-instance" && consumer.brand) {
        await api.patchBrandInstance(consumer.brand as import("../types").BrandId, consumer.id, {
          nodeRuntime: value,
        });
      }
      toast("success", "已更新 Node.js 选择（下次启动生效）");
      reload();
    } catch (e) {
      toast("error", `更新失败：${errMsg(e)}`);
    } finally {
      setBusy(false);
    }
  };

  const currentDefault = status?.default === "system" ? "auto" : status?.default ?? "auto";
  const defaultKnown = currentDefault === "auto"
    || (status?.channels ?? []).some((c) => c.name === currentDefault && c.installed)
    || (status?.runtimes ?? []).some((r) => r.version === currentDefault);
  const consumerRows = (status?.consumers ?? []).filter(
    (c) => c.kind === "instance" || c.kind === "brand-instance",
  );

  return (
    <>
      <div className="section-caption">
        <LocalCafeIcon size={16} />
        {I18N["dsh.node.title"]}
      </div>

      <div className="card" style={{ display: "grid", gap: 8, padding: 12 }}>
        <div className="comp-row" style={{ padding: "6px 0" }}>
          <span className="comp-label" style={{ width: "auto", flex: "none" }}>全局默认</span>
          <span className="comp-value" style={{ display: "flex", gap: 8, alignItems: "center", flexWrap: "wrap" }}>
            <select
              className="input node-select"
              style={{ minWidth: 240, minHeight: 32 }}
              disabled={busy || status === null}
              value={currentDefault}
              onChange={(e) => void doDefault(e.target.value)}
            >
              <option value="auto">自动（PATH 优先，回落到托管）</option>
              {(status?.channels ?? []).filter((c) => c.installed).map((c) => (
                <option key={c.name} value={c.name}>
                  Node {c.name}{c.lts ? "（LTS）" : ""}{c.resolved ? ` · ${c.resolved}` : ""}
                </option>
              ))}
              {(status?.runtimes ?? []).map((r) => (
                <option key={r.version} value={r.version}>精确 {r.version}</option>
              ))}
              {!defaultKnown && currentDefault !== "auto" && (
                <option value={currentDefault}>{currentDefault}（未安装）</option>
              )}
            </select>
            <span style={{ fontSize: 12, color: "var(--monet-on-surface-variant)" }}>
              安装 dsh 版本、插件与品牌工具需要 Node.js：{status?.requirement ?? "…"}
            </span>
          </span>
        </div>

        <div className="comp-row" style={{ padding: "6px 0" }}>
          <span className="comp-label" style={{ width: "auto", flex: "none" }}>系统 PATH</span>
          <span className="comp-value" style={{ fontSize: 13 }}>
            {status === null ? "检测中…" : status.system
              ? `node ${status.system.nodeVersion}${status.system.npmVersion ? ` · npm ${status.system.npmVersion}` : ""}${status.system.pnpmVersion ? ` · pnpm ${status.system.pnpmVersion}` : " · pnpm 缺失"}`
              : "未检测到 node"}
          </span>
        </div>
      </div>

      <div className="section-caption">
        <span>大版本</span>
      </div>
      {(status?.channels ?? []).length === 0 && (
        <div className="card" style={{ fontSize: 13, color: "var(--monet-on-surface-variant)" }}>
          还没有面板托管的运行时。下面可以一键安装一个，安装后会按大版本出现在这里。
        </div>
      )}
      {(status?.channels ?? []).map((channel) => {
        const exact = (status?.runtimes ?? []).filter((r) => r.version.split(".")[0] === channel.name);
        const stale = (status?.consumers ?? []).filter((c) =>
          (c.kind === "instance" || c.kind === "brand-instance")
          && c.resolved != null
          && c.selector === c.resolved
          && c.resolved !== channel.resolved
          && c.resolved.split(".")[0] === channel.name);
        return (
          <div key={channel.name} className="card" style={{ display: "grid", gap: 6, padding: 12 }}>
            <div className="toolbar-row">
              <span style={{ fontSize: 15, fontWeight: 600 }}>Node {channel.name}</span>
              {channel.lts && <span className="tag running">LTS</span>}
              {channel.installed ? (
                <span className={`tag ${channel.healthy ? "running" : "plain"}`}>
                  {channel.healthy ? "健康" : "不可运行"}
                </span>
              ) : (
                <span className="tag plain">未安装</span>
              )}
              {channel.installed && !channel.supported && (
                <span className="tag plain" title="低于面板支持的 Node 范围">低于面板要求</span>
              )}
              {channel.disabled && <span className="tag plain">已禁用</span>}
              <span className="spacer" />
              <span style={{ fontSize: 12, color: "var(--monet-on-surface-variant)" }}>
                当前 {channel.resolved ?? "未安装"}
                {channel.tracked && channel.tracked !== channel.resolved ? ` · 指针 ${channel.tracked}` : ""}
              </span>
              <button
                className="btn btn-text ripple-host"
                style={{ height: 28 }}
                disabled={busy}
                onClick={() => void doUpdateChannel(channel.name)}
              >
                {channel.installed ? "更新到最新" : "安装"}
              </button>
              <button
                className="btn btn-text ripple-host"
                style={{ height: 28 }}
                disabled={busy || !channel.installed}
                onClick={() => void doDefault(channel.name)}
              >
                设为默认
              </button>
            </div>
            <div style={{ fontSize: 12, color: "var(--monet-on-surface-variant)" }}>
              被使用：{channel.consumers.length ? channel.consumers.join("、") : "暂无"}
            </div>
            {stale.length > 0 && (
              <div style={{ fontSize: 12, color: "var(--monet-on-surface-variant)", display: "flex", gap: 8, alignItems: "center", flexWrap: "wrap" }}>
                <span>
                  有 {stale.length} 个精确版本仍停在旧版本：
                  {stale.map((c) => (c.brand ? `${c.brand}/${c.id}` : c.id)).join("、")}
                </span>
                <button
                  className="btn btn-text ripple-host"
                  style={{ height: 24 }}
                  disabled={busy}
                  onClick={() => void doMigrate(channel.name, stale)}
                >
                  迁移到 Node {channel.name}
                </button>
              </div>
            )}
            {exact.map((runtime) => (
              <div key={runtime.version} className="toolbar-row" style={{ padding: "2px 0" }}>
                <span style={{ fontSize: 13 }}>
                  {runtime.version}
                  {!runtime.healthy && <span className="tag plain" style={{ marginLeft: 6 }}>不可运行</span>}
                  {!runtime.supported && <span className="tag plain" style={{ marginLeft: 6 }}>低于面板要求</span>}
                  {runtime.disabled && <span className="tag plain" style={{ marginLeft: 6 }}>已禁用</span>}
                  <span className={`tag ${runtime.pnpm ? "running" : "plain"}`} style={{ marginLeft: 6 }}>
                    {runtime.pnpm ? "pnpm 就绪" : "无 pnpm"}
                  </span>
                  <span
                    className={`tag ${runtime.verified ? "running" : "plain"}`}
                    style={{ marginLeft: 6 }}
                    title={runtime.sha256 ?? "没有记录摘要"}
                  >
                    {runtime.verified ? "校验 ✓" : "未校验"}
                  </span>
                  {runtime.sizeMb >= 0 && (
                    <span style={{ marginLeft: 6, color: "var(--monet-on-surface-variant)" }}>{runtime.sizeMb} MB</span>
                  )}
                </span>
                <span style={{ marginLeft: 10, fontSize: 12, color: "var(--monet-on-surface-variant)" }}>
                  {runtime.usedBy.length ? `被 ${runtime.usedBy.join("、")} 使用` : "空闲"}
                </span>
                <span className="spacer" />
                <button
                  className="btn btn-text ripple-host"
                  style={{ height: 28 }}
                  disabled={busy}
                  onClick={() => void doDisable(runtime.version, !runtime.disabled)}
                >
                  {runtime.disabled ? "启用" : "禁用"}
                </button>
                <button
                  className="btn btn-text ripple-host"
                  style={{ height: 28 }}
                  disabled={busy || runtime.usedBy.length > 0}
                  title={runtime.usedBy.length > 0 ? "仍有消费者，先迁移它们" : ""}
                  onClick={() => void doUninstall(runtime.version)}
                >
                  卸载
                </button>
              </div>
            ))}
          </div>
        );
      })}

      <div className="section-caption">
        <span>使用方</span>
      </div>
      <div className="card" style={{ display: "grid", gap: 4, padding: 12 }}>
        {consumerRows.length === 0 && (
          <span style={{ fontSize: 13, color: "var(--monet-on-surface-variant)" }}>还没有 DSH 或品牌实例。</span>
        )}
        {consumerRows.map((consumer) => {
          const known = consumer.selector === "inherit"
            || consumer.selector === "auto"
            || (status?.channels ?? []).some((c) => c.name === consumer.selector && c.installed)
            || (status?.runtimes ?? []).some((r) => r.version === consumer.selector);
          return (
            <div
              key={`${consumer.kind}:${consumer.brand ?? ""}:${consumer.id}`}
              className="toolbar-row"
              style={{ padding: "3px 0", flexWrap: "wrap", gap: 6 }}
            >
              <span style={{ fontSize: 13 }}>
                {consumer.brand ? `${consumer.brand}/${consumer.id}` : consumer.id}
              </span>
              <span className="tag plain">{consumer.resolved ?? "未解析"}</span>
              {consumer.requirement && <span className="tag plain">要求 {consumer.requirement}</span>}
              {!consumer.compatible && <span className="tag plain">不满足</span>}
              {consumer.running && <span className="tag running">运行中</span>}
              <span className="spacer" />
              <select
                className="input node-consumer-select"
                style={{ minHeight: 30 }}
                value={consumer.selector}
                disabled={busy}
                onChange={(e) => void changeConsumer(consumer, e.target.value)}
              >
                <option value="inherit">跟随默认</option>
                <option value="auto">自动</option>
                {(status?.channels ?? []).filter((channel) => channel.installed).map((channel) => (
                  <option key={channel.name} value={channel.name}>
                    Node {channel.name}
                  </option>
                ))}
                {(status?.runtimes ?? []).map((runtime) => (
                  <option key={runtime.version} value={runtime.version}>精确 {runtime.version}</option>
                ))}
                {!known && <option value={consumer.selector}>{consumer.selector}</option>}
              </select>
            </div>
          );
        })}
        <span style={{ fontSize: 12, color: "var(--monet-on-surface-variant)" }}>
          运行中的实例需要先停止才能切换；品牌默认值在「设置 → 品牌实例」里。
        </span>
      </div>

      <div className="card" style={{ display: "grid", gap: 8, padding: 12 }}>
        <div className="toolbar-row" style={{ padding: "4px 0", flexWrap: "wrap" }}>
          <select className="input node-source-select" style={{ minHeight: 36 }} value={source} onChange={(e) => setSource(e.target.value as "mirror" | "official")}>
            <option value="mirror">国内镜像（npmmirror）</option>
            <option value="official">官方 nodejs.org</option>
          </select>
          <button className="btn btn-raised ripple-host" disabled={busy || installing !== null} onClick={() => void doInstall()}>
            {installing ? "安装中…" : "一键安装最新适配版本"}
          </button>
          <button className="btn btn-text ripple-host" disabled={busy} onClick={() => void doGc()}>
            清理未使用
          </button>
        </div>
        {taskMsg && <span style={{ fontSize: 12, color: "var(--monet-on-surface-variant)" }}>{taskMsg}</span>}
        <div className="hint info" style={{ margin: 0 }}>
          <span style={{ flex: 1 }}>也可以自己装：下载 Node.js LTS（nodejs.org），装完重启面板即可被探测到。</span>
          <button className="btn btn-text ripple-host" style={{ height: 28 }} onClick={() => window.open("https://nodejs.org", "_blank", "noopener")}>
            打开 nodejs.org
          </button>
        </div>
      </div>

      <div className="card" style={{ display: "grid", gap: 8, padding: 12 }}>
        <div className="toolbar-row" style={{ padding: "4px 0", flexWrap: "wrap" }}>
          <span style={{ fontWeight: 600 }}>Bun 运行时（托管工具链）</span>
          <span className="tag plain">钉扎 {status?.bun?.pinned ?? "…"}</span>
          <span className="spacer" />
          <button
            className="btn btn-raised ripple-host"
            disabled={busy || installing !== null}
            onClick={() => void doInstallBun()}
          >
            {installing ? "下载中…" : "下载 Bun"}
          </button>
        </div>
        {(status?.bun?.installed ?? []).map((bun) => (
          <div key={bun.version} className="toolbar-row" style={{ padding: "2px 0" }}>
            <span className="mono">{bun.version}</span>
            <span className="spacer" />
            <button className="btn btn-text ripple-host" disabled={busy} onClick={() => void doUninstallBun(bun.version)}>
              删除
            </button>
          </div>
        ))}
        <span style={{ fontSize: 12, color: "var(--monet-on-surface-variant)" }}>
          只给 OpenCode 2.x 的源码模式构建前端用：不参与 dsh / 品牌启动，也不进自举链。安装前需要 Node.js 的 npm。
        </span>
      </div>

    </>
  );
}

/* ---------------- Java 运行时：MC 专用，和 Node 并列但不混在一起 ---------------- */

function JavaTab() {
  return (
    <>
      <div className="section-caption">
        <DeployedCodeIcon size={16} />
        Java 运行时（Minecraft）
      </div>
      <McJavaRuntimeCard />
    </>
  );
}

/* ---------------- 外观：主题亮暗 + 主题色展示 ---------------- */

function AppearanceTab() {
  const mode = useThemeMode();
  const seed = useThemeSeed();
  const wallpapers = useWallpapers();
  const selectedWallpaper = useWallpaperId();
  const [uploading, setUploading] = useState(false);
  const [deleteTarget, setDeleteTarget] = useState<string | null>(null);
  const [deleteBusy, setDeleteBusy] = useState(false);
  // 手输 hex 时允许停在 "#5C6B" 这种半成品上，但生效的仍是上一个合法值
  const [hexText, setHexText] = useState(seed);

  useEffect(() => {
    setHexText(seed);
  }, [seed]);

  // 用户上传的壁纸只在服务端有：进这一页拉一次
  useEffect(() => {
    void refreshWallpapers();
  }, []);

  const pickWallpaper = async (file: File) => {
    setUploading(true);
    try {
      const created = await uploadWallpaper(file);
      setWallpaperId(created.id);
      toast("success", "壁纸已上传并启用");
    } catch (e) {
      toast("error", e instanceof ApiError ? e.message : `上传失败：${String(e)}`);
    } finally {
      setUploading(false);
    }
  };

  const removeWallpaper = async () => {
    if (!deleteTarget) return;
    setDeleteBusy(true);
    try {
      await deleteWallpaper(deleteTarget);
      setDeleteTarget(null);
      toast("success", "已删除");
    } catch (e) {
      toast("error", `删除失败：${String(e)}`);
    } finally {
      setDeleteBusy(false);
    }
  };

  const modes: { value: ThemeMode; label: string }[] = [
    { value: "auto", label: I18N["dsh.settings.theme.brightness.auto"] },
    { value: "light", label: I18N["dsh.settings.theme.brightness.light"] },
    { value: "dark", label: I18N["dsh.settings.theme.brightness.dark"] },
  ];

  const swatches = [
    { name: "primary", color: "var(--monet-primary)" },
    { name: "primary-container", color: "var(--monet-primary-container)" },
    { name: "secondary-container", color: "var(--monet-secondary-container)" },
    { name: "tertiary", color: "var(--monet-tertiary)" },
    { name: "error", color: "var(--monet-error)" },
    { name: "surface", color: "var(--monet-surface)" },
  ];

  return (
    <>
      <div className="section-caption">
        <StyleIcon size={16} />
        {I18N["dsh.settings.appearance"]}
      </div>
      <div className="card">
        <div className="comp-row">
          <span className="comp-label">{I18N["dsh.settings.theme.brightness"]}</span>
          <span className="comp-value">
            {modes.map((m) => (
              <label key={m.value} className="input-check" style={{ marginRight: 10 }}>
                <input
                  type="radio"
                  name="theme-mode"
                  checked={mode === m.value}
                  onChange={() => setThemeMode(m.value)}
                />
                <span>{m.label}</span>
              </label>
            ))}
          </span>
        </div>
      </div>

      <div className="section-caption">
        <StyleFillIcon size={16} />
        {I18N["dsh.settings.theme_color"]}
      </div>
      <div className="card">
        <div className="comp-row">
          <span className="comp-label">种子色</span>
          <span className="comp-value">
            {/* 取色器直接改运行时样式表里的 --monet-*：整站跟着变，不需要谁配合 */}
            <input
              type="color"
              className="seed-swatch"
              // 原生取色器只认小写 `#rrggbb`，给大写会被静默重置成 #000000
              value={seed.toLowerCase()}
              onChange={(e) => setSeed(e.target.value)}
              title="选一个种子色"
              aria-label="种子色"
            />
            <input
              className="input seed-hex"
              value={hexText}
              spellCheck={false}
              aria-label="种子色十六进制值"
              onChange={(e) => {
                const v = e.target.value.trim().toUpperCase();
                setHexText(v);
                if (/^#[0-9A-F]{6}$/.test(v)) setSeed(v);
              }}
              // 没写完整就离开：回到当前真正生效的那个值，别留一个骗人的输入框
              onBlur={() => setHexText(seed)}
            />
            <button
              className="btn btn-text"
              style={{ height: 28 }}
              disabled={seed === DEFAULT_SEED}
              onClick={() => resetSeed()}
            >
              恢复默认
            </button>
            <span style={{ color: "var(--monet-on-surface-variant)", fontSize: 12 }}>
              （Material You · FIDELITY · Spec 2025）
            </span>
          </span>
        </div>
        <div className="comp-row">
          <span className="comp-label">当前调色板</span>
          <span className="comp-value">
            {swatches.map((sw) => (
              <span
                key={sw.name}
                title={sw.name}
                style={{
                  width: 22,
                  height: 22,
                  borderRadius: 4,
                  background: sw.color,
                  border: "1px solid var(--monet-outline-variant)",
                  display: "inline-block",
                }}
              />
            ))}
          </span>
        </div>
      </div>

      <div className="section-caption">
        <AddIcon size={16} />
        壁纸
      </div>
      <div className="card">
        <div className="wallpaper-grid">
          {wallpapers.map((w) => (
            <div key={w.id} className={`wallpaper-cell${w.id === selectedWallpaper ? " selected" : ""}`}>
              <button
                type="button"
                className="wallpaper-pick ripple-host"
                style={{ backgroundImage: `url(${w.url})` }}
                title={w.builtin ? `内置：${w.name}` : `${w.name}（${w.width}×${w.height}）`}
                onClick={() => setWallpaperId(w.id)}
              >
                <span className="wallpaper-name">
                  {w.builtin ? "内置" : w.name}
                  {w.width ? ` · ${w.width}×${w.height}` : ""}
                </span>
              </button>
              {!w.builtin && (
                <button
                  type="button"
                  className="wallpaper-del"
                  title="删除这张"
                  aria-label={`删除 ${w.name}`}
                  onClick={() => setDeleteTarget(w.id)}
                >
                  <CloseIcon size={12} />
                </button>
              )}
            </div>
          ))}
          <label className={`wallpaper-cell wallpaper-add${uploading ? " busy" : ""}`}>
            <AddIcon size={22} />
            <span className="wallpaper-name">{uploading ? "上传中…" : "上传壁纸"}</span>
            <input
              type="file"
              accept="image/png,image/jpeg"
              disabled={uploading}
              onChange={(e) => {
                const file = e.target.files?.[0];
                e.target.value = "";
                if (file) void pickWallpaper(file);
              }}
            />
          </label>
        </div>
        <div className="hint info" style={{ marginTop: 8 }}>
          只收静态的 JPEG / PNG，最大 12 MiB。SVG 会被拒（它能带脚本），GIF、APNG 同样不收，
          WebP 暂不支持（面板没有它的解码器）。上传的壁纸存在服务器数据目录里，删除后找不回来；
          选中的那张记在本机上，换浏览器就回到默认。
        </div>
      </div>

      <ConfirmDialog
        open={deleteTarget !== null}
        title="删除这张壁纸？"
        danger
        busy={deleteBusy}
        confirmLabel={deleteBusy ? "删除中…" : "删除"}
        cancelLabel="取消"
        message={<div style={{ lineHeight: 1.7 }}>文件会从服务器上删掉，找不回来。若它正被选中，界面会回到默认壁纸。</div>}
        onCancel={() => setDeleteTarget(null)}
        onConfirm={() => void removeWallpaper()}
      />
    </>
  );
}

/* ---------------- 下载源：npm registry ---------------- */

/** effective 是从哪来的——用户最想知道的就是「我改的生效了没」 */
const REGISTRY_SOURCE_LABEL: Record<string, string> = {
  setting: "面板设置",
  environment: "部署环境变量",
  default: "默认",
};

function DownloadSourceTab() {
  const [settings, setSettings] = useState<RegistrySettings | null>(null);
  const [loading, setLoading] = useState(true);
  const [loadError, setLoadError] = useState<string | null>(null);
  const [preset, setPreset] = useState("");
  const [custom, setCustom] = useState("");
  /** 手填框有没有被碰过——空着又没碰过就先不报红 */
  const [customTouched, setCustomTouched] = useState(false);
  const [busy, setBusy] = useState(false);
  const [testing, setTesting] = useState(false);
  const [probe, setProbe] = useState<RegistryTestResult | null>(null);

  const apply = (r: RegistrySettings) => {
    setSettings(r);
    setPreset(r.preset);
    setCustom(r.registry);
  };

  const load = async () => {
    setLoading(true);
    setLoadError(null);
    try {
      apply(await api.getRegistry());
    } catch (e) {
      setLoadError(isNotImplemented(e) ? "后端尚未支持下载源设置" : errMsg(e));
    } finally {
      setLoading(false);
    }
  };

  useEffect(() => {
    void load();
  }, []);

  const customError = preset === "custom" ? registryError(custom) : null;
  // 红字只在填过东西之后出现；保存按钮不看这个门，照旧按 customError 禁用
  const showCustomError = customError != null && (customTouched || custom.trim() !== "");
  const changed =
    settings != null &&
    (preset !== settings.preset ||
      (preset === "custom" && custom.trim().replace(/\/+$/, "") !== settings.registry));
  const selectedPreset = settings?.presets.find((p) => p.id === preset);

  const save = async () => {
    if (customError) return;
    setBusy(true);
    try {
      // 成功时用返回体回读，不再 GET 一次
      apply(await api.setRegistry(preset === "custom" ? { preset, registry: custom.trim() } : { preset }));
      toast("success", "下载源已保存");
    } catch (e) {
      if (isNotImplemented(e)) toast("info", "后端尚未支持下载源设置");
      else toast("error", errMsg(e));
    } finally {
      setBusy(false);
    }
  };

  /** 测的是下拉框当前选中的那个源：预设用它自己的地址（不必先保存），「自定义…」用手填的地址；
   *  两者都没有地址（跟随部署环境、或手填框还空着）时留空，交给服务端测当前生效的那个。 */
  const runProbe = async () => {
    const target = preset === "custom" ? custom.trim() : (selectedPreset?.url ?? "");
    setTesting(true);
    setProbe(null);
    try {
      setProbe(await api.testRegistry(target));
    } catch (e) {
      setProbe({
        registry: target,
        ok: false,
        status: null,
        millis: 0,
        error: isNotImplemented(e) ? "后端尚未支持下载源测速" : errMsg(e),
      });
    } finally {
      setTesting(false);
    }
  };

  return (
    <>
      <div className="section-caption">
        <DownloadIcon size={16} />
        {I18N["settings.launcher.download_source"]}
      </div>
      <div className="card">
        {loading && !settings ? (
          <div style={{ display: "flex", alignItems: "center", gap: 10, padding: 12 }}>
            <span className="spinner" />
            <span>正在获取下载源设置…</span>
          </div>
        ) : loadError && !settings ? (
          <div style={{ display: "flex", alignItems: "center", gap: 8, padding: 12 }}>
            <ErrorIcon size={16} style={{ color: "var(--monet-error)" }} />
            <span>{loadError}</span>
            <button className="btn btn-outline ripple-host" style={{ marginLeft: "auto" }} onClick={() => void load()}>
              重试
            </button>
          </div>
        ) : settings ? (
          <>
            <div className="comp-row">
              <span className="comp-label">{I18N["settings.launcher.download_source.preset"]}</span>
              <span className="comp-value">
                <select
                  className="input"
                  style={{ width: 260, maxWidth: "100%", fontWeight: 400 }}
                  value={preset}
                  disabled={busy || testing}
                  onChange={(e) => {
                    setPreset(e.target.value);
                    setCustomTouched(false);
                    setProbe(null);
                  }}
                >
                  {settings.presets
                    .filter((p) => p.id !== "custom")
                    .map((p) => (
                      <option key={p.id} value={p.id}>
                        {p.label}
                      </option>
                    ))}
                  <option value="custom">{I18N["settings.launcher.download_source.custom"]}</option>
                </select>
                {selectedPreset?.note && (
                  <span style={{ fontSize: 12, color: "var(--monet-on-surface-variant)" }}>
                    {selectedPreset.note}
                  </span>
                )}
              </span>
            </div>
            {preset === "custom" && (
              <div className="comp-row">
                <span className="comp-label">{I18N["settings.launcher.download_source.custom_url"]}</span>
                <span className="comp-value">
                  <input
                    className="input"
                    style={{ flex: 1, minWidth: 0, fontWeight: 400 }}
                    placeholder="https://registry.example.com"
                    value={custom}
                    disabled={busy || testing}
                    onChange={(e) => {
                      setCustom(e.target.value);
                      setCustomTouched(true);
                      setProbe(null);
                    }}
                    onBlur={() => setCustomTouched(true)}
                  />
                </span>
              </div>
            )}
            {showCustomError && <div className="form-error">{customError}</div>}
            <div className="comp-row">
              <span className="comp-label">{I18N["settings.launcher.download_source.effective"]}</span>
              <span className="comp-value mono">
                <span className={`tag ${settings.source === "setting" ? "running" : "plain"}`}>
                  {REGISTRY_SOURCE_LABEL[settings.source] ?? settings.source}
                </span>
                {settings.effective}
              </span>
            </div>
            <div style={{ display: "flex", alignItems: "center", flexWrap: "wrap", gap: 8, paddingTop: 6 }}>
              <button
                className="btn btn-outline ripple-host"
                disabled={testing || busy}
                onClick={() => void runProbe()}
              >
                {testing ? "测速中…" : "测速"}
              </button>
              {probe &&
                (probe.ok ? (
                  <>
                    <span className="tag running">约 {probe.millis} ms</span>
                    <span className="mono" style={{ fontSize: 12, color: "var(--monet-on-surface-variant)" }}>
                      {probe.registry}
                    </span>
                  </>
                ) : (
                  <span className="form-error">失败（{probe.error ?? `HTTP ${probe.status ?? "无响应"}`}）</span>
                ))}
              <button
                className="btn btn-raised ripple-host"
                style={{ marginLeft: "auto" }}
                disabled={busy || !changed || !!customError}
                onClick={() => void save()}
              >
                {busy ? "保存中…" : I18N["button.save"]}
              </button>
            </div>
            <p
              style={{
                fontSize: 12,
                color: "var(--monet-on-surface-variant)",
                padding: "4px 8px 0",
                lineHeight: 1.6,
              }}
            >
              {I18N["settings.launcher.download_source.priority"]}
              保存后对新安装的实例与构建生效；选「跟随部署环境」即清空面板设置。
            </p>
          </>
        ) : null}
      </div>

      <OutboundTlsCard />
    </>
  );
}

/* ---------------- 出站证书（面板自己发出去的 HTTPS） ---------------- */

/// 「下载源」页的最后一块：面板出站请求的证书策略。
///
/// 常态是严格校验。需要放宽只有一种场景——这台机器上有反向代理/抓包工具/GitHub
/// 加速器在中间人转发，它用自己的根证书签名，那张根证书在 Windows 证书库里、不在
/// Java 的 cacerts 里，于是浏览器打得开、面板报 PKIX。这里把"当前是什么状态、
/// 最近一次失败是谁、要不要开一个限时窗口"放在一个人能找到的地方；版本列表因为
/// 证书失败而空时，那里也有同一个按钮。
function OutboundTlsCard() {
  const [state, setState] = useState<NetworkTrust | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);

  const load = async () => {
    try {
      setState(await api.networkTrust.state());
      setError(null);
    } catch (e) {
      setError(errMsg(e));
    }
  };

  useEffect(() => {
    void load();
  }, []);

  const accept = async () => {
    setBusy(true);
    try {
      const current = await api.networkTrust.state();
      setState(await api.networkTrust.accept(60, current.acknowledge));
      toast("success", "已授权 60 分钟：期间无法校验的证书会被接受，日志里会记下每一条");
    } catch (e) {
      toast("error", errMsg(e));
    } finally {
      setBusy(false);
    }
  };

  const revoke = async () => {
    setBusy(true);
    try {
      setState(await api.networkTrust.revoke());
      toast("success", "已恢复严格校验");
    } catch (e) {
      toast("error", errMsg(e));
    } finally {
      setBusy(false);
    }
  };

  const open = state?.mode === "accept_unverified";

  return (
    <>
      <div className="section-caption">
        <PublicIcon size={16} />
        出站证书（面板自己发出的 HTTPS）
      </div>
      <div className="card" style={{ display: "grid", gap: 8, padding: 12 }}>
        <div className="comp-row" style={{ padding: "2px 0" }}>
          <span className="comp-label" style={{ width: "auto", flex: "none" }}>当前策略</span>
          <span className="comp-value" style={{ fontSize: 13 }}>
            {state === null
              ? "检测中…"
              : open
                ? `已放宽到 ${state.acceptedUntil ? formatDateTime(state.acceptedUntil) : "（到期）"}，之后自动恢复严格校验`
                : "严格校验（只认 Java 自带的 cacerts）"}
          </span>
        </div>
        {state?.lastTrouble && (
          <span style={{ fontSize: 12, color: "var(--monet-on-surface-variant)", whiteSpace: "pre-wrap" }}>
            最近一次证书失败：{state.lastTrouble.host}（{formatDateTime(state.lastTrouble.at)}）
            {"\n"}
            {state.lastTrouble.reason}
          </span>
        )}
        {error && <div className="hint error">{error}</div>}
        <div style={{ display: "flex", gap: 8, flexWrap: "wrap", alignItems: "center" }}>
          {open ? (
            <button className="btn btn-outline ripple-host" style={{ height: 30 }} disabled={busy} onClick={() => void revoke()}>
              立即恢复严格校验
            </button>
          ) : (
            <button className="btn btn-raised ripple-host" style={{ height: 30 }} disabled={busy || state === null} onClick={() => void accept()}>
              {busy ? "处理中…" : "我确认：这是我自己的网络代理（60 分钟）"}
            </button>
          )}
          <span style={{ fontSize: 12, color: "var(--monet-on-surface-variant)" }}>
            只在"这台机器上有代理/加速器在转发 HTTPS"时才需要；一次性、最长 24 小时、可随时撤销，
            期间无法校验的证书会被接受并记进日志。
          </span>
        </div>
      </div>
    </>
  );
}

/* ---------------- HTTPS 证书 ---------------- */

function tlsSourceTag(source: string): { cls: string; label: string } {
  const key = (source ?? "").toLowerCase();
  switch (key) {
    case "uploaded":
    case "pkcs12":
    case "acme":
      return { cls: "running", label: TLS_SOURCE_LABEL[key] ?? key };
    case "self-signed":
      return { cls: "warn", label: TLS_SOURCE_LABEL["self-signed"] };
    default:
      return { cls: "plain", label: TLS_SOURCE_LABEL["none"] };
  }
}

function TlsTab() {
  const [tls, setTls] = useState<TlsSettings | null>(null);
  const [tlsLoading, setTlsLoading] = useState(true);
  const [tlsError, setTlsError] = useState<string | null>(null);
  const [tlsMode, setTlsMode] = useState<"pem" | "p12">("pem");
  const [certFile, setCertFile] = useState<File | null>(null);
  const [keyFile, setKeyFile] = useState<File | null>(null);
  const [p12File, setP12File] = useState<File | null>(null);
  const [p12Password, setP12Password] = useState("");
  const [tlsApex, setTlsApex] = useState("");
  const [tlsFormError, setTlsFormError] = useState<string | null>(null);
  const [tlsBusy, setTlsBusy] = useState(false);
  const [redirectIn, setRedirectIn] = useState<number | null>(null);
  const [selfSignedConfirmOpen, setSelfSignedConfirmOpen] = useState(false);
  const [selfSignedBusy, setSelfSignedBusy] = useState(false);

  const loadTls = async () => {
    setTlsLoading(true);
    setTlsError(null);
    try {
      setTls(await api.getTls());
    } catch (e) {
      setTlsError(isNotImplemented(e) ? "后端尚未支持 TLS 管理" : errMsg(e));
    } finally {
      setTlsLoading(false);
    }
  };

  useEffect(() => {
    void loadTls();
  }, []);

  // HTTPS 启用后的跳转倒计时
  useEffect(() => {
    if (redirectIn == null) return;
    if (redirectIn <= 0) {
      window.location.href = window.location.href.replace(/^http:/, "https:");
      return;
    }
    const t = window.setTimeout(() => setRedirectIn((n) => (n == null ? null : n - 1)), 1000);
    return () => window.clearTimeout(t);
  }, [redirectIn]);

  const pickCert = (f: File | null) => {
    setCertFile(f);
    setTlsFormError(f && !/\.(pem|crt|cer|cert)$/i.test(f.name) ? "证书文件应为 .pem / .crt / .cer" : null);
  };

  const pickKey = (f: File | null) => {
    setKeyFile(f);
    setTlsFormError(f && !/\.(pem|key)$/i.test(f.name) ? "私钥文件应为 .pem / .key" : null);
  };

  const pickP12 = (f: File | null) => {
    setP12File(f);
    setTlsFormError(f && !/\.(p12|pfx|jks|keystore)$/i.test(f.name) ? "密钥库应为 .p12 / .pfx / .jks" : null);
  };

  const doUploadTls = async () => {
    const fd = new FormData();
    if (tlsMode === "pem") {
      if (!certFile || !keyFile) {
        setTlsFormError("请选择 PEM 证书和私钥两个文件");
        return;
      }
      fd.append("certFile", certFile);
      fd.append("keyFile", keyFile);
    } else {
      if (!p12File) {
        setTlsFormError("请选择 .p12 证书文件");
        return;
      }
      fd.append("p12File", p12File);
      fd.append("password", p12Password);
    }
    if (tlsApex.trim()) {
      fd.append("apex", tlsApex.trim());
    }
    setTlsFormError(null);
    setTlsBusy(true);
    try {
      const r: TlsUploadResult = await api.uploadTls(fd);
      if (!r.ok) {
        toast("error", `证书上传失败:${r.error ?? "未知错误"}`);
        return;
      }
      if (r.https) {
        toast("success", "HTTPS 已启用，即将跳转到安全地址");
        setRedirectIn(3);
      } else if (r.restartRequired) {
        toast("info", "证书已保存，需重启容器后生效");
        void loadTls();
      } else {
        toast("success", r.apex ? `证书已更新，已归入主域名 ${r.apex}` : "证书已更新");
        void loadTls();
      }
    } catch (e) {
      if (isNotImplemented(e)) toast("info", "后端尚未支持 TLS 管理");
      else toast("error", `证书上传失败:${errMsg(e)}`);
    } finally {
      setTlsBusy(false);
    }
  };

  const doSelfSigned = async () => {
    setTlsFormError(null);
    setSelfSignedBusy(true);
    try {
      const r = await api.enableSelfSignedTls();
      if (!r.ok) {
        setTlsFormError(r.error ?? "自签名证书没能启用，请稍后再试");
        return;
      }
      setSelfSignedConfirmOpen(false);
      toast("success", "已生成自签名证书，即将跳转到 HTTPS");
      setRedirectIn(3);
    } catch (e) {
      setTlsFormError(isNotImplemented(e) ? "后端尚未支持自签名证书" : errMsg(e));
    } finally {
      setSelfSignedBusy(false);
    }
  };

  const tag = tls
    ? (tls.https
        // HTTPS 已启用但来源未记录时，不再给一个和事实冲突的标签；
        // 状态行只显示「HTTPS 已启用」。
        ? (tls.source === "none" ? null : tlsSourceTag(tls.source))
        : { cls: "plain", label: "HTTP 明文" })
    : null;

  return (
    <>
      <div className="section-caption">
        <KeepIcon size={16} />
        手动上传证书
      </div>
      <div className="card">
        {tlsLoading && !tls ? (
          <div style={{ display: "flex", alignItems: "center", gap: 10, padding: 12 }}>
            <span className="spinner" />
            <span>正在获取证书状态…</span>
          </div>
        ) : tlsError && !tls ? (
          <div style={{ display: "flex", alignItems: "center", gap: 8, padding: 12 }}>
            <ErrorIcon size={16} style={{ color: "var(--monet-error)" }} />
            <span>{tlsError}</span>
            <button className="btn btn-outline ripple-host" style={{ marginLeft: "auto" }} onClick={() => void loadTls()}>
              重试
            </button>
          </div>
        ) : tls ? (
          <>
            {tls.source === "self-signed" && (
              <div
                style={{
                  display: "flex",
                  alignItems: "flex-start",
                  gap: 8,
                  margin: "4px 8px 8px",
                  padding: "10px 12px",
                  border: "1px solid var(--monet-error)",
                  borderRadius: 4,
                  color: "var(--monet-error)",
                  fontSize: 12,
                  lineHeight: 1.6,
                }}
              >
                <WarningIcon size={16} style={{ flex: "none", marginTop: 2 }} />
                <span>
                  <strong>自签名证书只是权宜之计。</strong>
                  浏览器会提示证书不受信任，它也无法证明服务器身份，只适合内网或临时使用。
                  正式部署请上传受信任证书，或把面板放到带证书的反向代理后面。
                </span>
              </div>
            )}
            <div className="comp-row">
              <span className="comp-label">当前状态</span>
              <span className="comp-value">
                {tag && <span className={`tag ${tag.cls}`}>{tag.label}</span>}
                {tls.https && <span style={{ fontSize: 12 }}>HTTPS 已启用</span>}
              </span>
            </div>
            {tls.subject && (
              <div className="comp-row">
                <span className="comp-label">Subject</span>
                <span className="comp-value mono" style={{ fontSize: 12 }}>{tls.subject}</span>
              </div>
            )}
            {tls.issuer && (
              <div className="comp-row">
                <span className="comp-label">Issuer</span>
                <span className="comp-value mono" style={{ fontSize: 12 }}>{tls.issuer}</span>
              </div>
            )}
            {tls.sans && tls.sans.length > 0 && (
              <div className="comp-row">
                <span className="comp-label">SAN</span>
                <span className="comp-value mono" style={{ fontSize: 12 }}>{tls.sans.join("、")}</span>
              </div>
            )}
            {tls.expires && (
              <div className="comp-row">
                <span className="comp-label">过期时间</span>
                <span className="comp-value">{formatDateTime(tls.expires)}</span>
              </div>
            )}
            {tls.fingerprintSha256 && (
              <div className="comp-row">
                <span className="comp-label">SHA-256 指纹</span>
                <span className="comp-value mono" style={{ fontSize: 11 }}>{tls.fingerprintSha256}</span>
              </div>
            )}

            {redirectIn != null ? (
              <div style={{ display: "flex", alignItems: "center", gap: 10, padding: 12 }}>
                <span className="spinner" />
                <span>正在跳转到 HTTPS 地址（{redirectIn}s）…</span>
              </div>
            ) : (
              <div style={{ padding: "8px 4px 0", display: "flex", flexDirection: "column", gap: 10 }}>
                {!tls.https && (
                  <div style={{ display: "flex", alignItems: "center", flexWrap: "wrap", gap: 8 }}>
                    <button
                      className="btn btn-outline ripple-host"
                      disabled={tlsBusy || selfSignedBusy}
                      onClick={() => setSelfSignedConfirmOpen(true)}
                    >
                      生成并使用自签名证书
                    </button>
                    <span style={{ fontSize: 12, color: "var(--monet-on-surface-variant)" }}>
                      没有证书时的临时方案；浏览器会提示证书不受信任。
                    </span>
                  </div>
                )}
                <div style={{ display: "flex", gap: 8 }}>
                  <label className="input-check">
                    <input type="radio" checked={tlsMode === "pem"} onChange={() => { setTlsMode("pem"); setTlsFormError(null); }} />
                    <span>PEM 证书 + 私钥</span>
                  </label>
                  <label className="input-check">
                    <input type="radio" checked={tlsMode === "p12"} onChange={() => { setTlsMode("p12"); setTlsFormError(null); }} />
                    <span>密钥库（.p12 / .pfx / .jks）</span>
                  </label>
                </div>
                {tlsMode === "pem" ? (
                  <div style={{ display: "flex", gap: 10, flexWrap: "wrap" }}>
                    <div className="form-row" style={{ flex: 1, minWidth: 200, marginBottom: 0 }}>
                      <span className="form-label">证书文件（.pem / .crt）</span>
                      <FileDropInput file={certFile} onFile={pickCert} accept=".pem,.crt,.cer,.cert" hint="选择或拖入证书文件" disabled={tlsBusy} />
                    </div>
                    <div className="form-row" style={{ flex: 1, minWidth: 200, marginBottom: 0 }}>
                      <span className="form-label">私钥文件（.pem / .key）</span>
                      <FileDropInput file={keyFile} onFile={pickKey} accept=".pem,.key" hint="选择或拖入私钥文件" disabled={tlsBusy} />
                    </div>
                  </div>
                ) : (
                  <div style={{ display: "flex", gap: 10, flexWrap: "wrap" }}>
                    <div className="form-row" style={{ flex: 1, minWidth: 200, marginBottom: 0 }}>
                      <span className="form-label">密钥库文件（.p12 / .pfx / .jks）</span>
                      <FileDropInput file={p12File} onFile={pickP12} accept=".p12,.pfx,.jks,.keystore" hint="选择或拖入 PKCS#12 / JKS" disabled={tlsBusy} />
                    </div>
                    <div className="form-row" style={{ flex: 1, minWidth: 200, marginBottom: 0 }}>
                      <span className="form-label">密钥库密码</span>
                      <input
                        className="input"
                        type="password"
                        placeholder="PKCS#12 / JKS 的密码"
                        value={p12Password}
                        onChange={(e) => setP12Password(e.target.value)}
                        autoComplete="off"
                      />
                    </div>
                  </div>
                )}
                <div className="form-row" style={{ marginBottom: 0 }}>
                  <span className="form-label">归入主域名（可选）</span>
                  <input
                    className="input"
                    value={tlsApex}
                    onChange={(e) => setTlsApex(e.target.value)}
                    placeholder="留空自动分析，如 example.com"
                    disabled={tlsBusy}
                  />
                  <span className="form-hint">
                    上传已签发的证书时可以指定它归哪个主域名管理（填已有主域名就并入，填新的就单独成组）；
                    留空则按证书里的域名自动分析。填了但覆盖不了证书里的域名时，会自动退回自动分析。
                  </span>
                </div>
                {tlsFormError && <div className="form-error">{tlsFormError}</div>}
                <div style={{ display: "flex", justifyContent: "flex-end" }}>
                  <button className="btn btn-raised ripple-host" disabled={tlsBusy} onClick={() => void doUploadTls()}>
                    {tlsBusy ? "上传中…" : "上传并应用"}
                  </button>
                </div>
                <p style={{ fontSize: 12, color: "var(--monet-on-surface-variant)" }}>
                  上传新证书后可能需要重启容器才能生效；若服务端直接切换到 HTTPS，页面会自动跳转。
                </p>
              </div>
            )}
          </>
        ) : null}
      </div>
      <AcmeCard />
      <ConfirmDialog
        open={selfSignedConfirmOpen}
        title="生成并使用自签名证书？"
        danger
        busy={selfSignedBusy}
        confirmLabel={selfSignedBusy ? "生成中…" : "生成并启用"}
        cancelLabel="取消"
        message={
          <div style={{ lineHeight: 1.7 }}>
            <p>将生成一张自签名证书，并在同一端口把面板切换到 HTTPS。</p>
            <ul style={{ paddingLeft: 18, margin: "8px 0" }}>
              <li>浏览器会提示「证书不受信任」，需要手动选择继续访问；</li>
              <li>自签名证书不能证明服务器身份，只适合内网或临时使用；</li>
              <li>切换后当前 HTTP 地址会跳到 https:// 同一地址。</li>
            </ul>
            {tlsFormError && <div className="form-error">{tlsFormError}</div>}
          </div>
        }
        onCancel={() => {
          if (!selfSignedBusy) {
            setSelfSignedConfirmOpen(false);
            setTlsFormError(null);
          }
        }}
        onConfirm={() => void doSelfSigned()}
      />
    </>
  );
}

/* ---------------- 证书管理 ---------------- */

/// 签发阶段：竖向步骤条（不是进度条）。阶段由服务端上报，失败时 phase 停在
/// 出错的那一步，这里据此把对应步骤标红。
const ACME_STEPS = [
  { phase: "preparing", label: "准备配置", hint: "校验域名、CA 与 DNS 凭证" },
  { phase: "order", label: "发送请求", hint: "向 CA 创建证书订单" },
  { phase: "dns", label: "验证域名", hint: "写入 _acme-challenge TXT 记录，等待 CA 校验" },
  { phase: "installing", label: "签发证书", hint: "下载证书并热加载到面板" },
] as const;

type AcmeStepState = "done" | "active" | "pending" | "error";

function acmeStepStates(status: { state?: string; phase?: string } | undefined, issuing: boolean): AcmeStepState[] {
  const phase = status?.phase ?? "";
  const finished = status?.state === "active" || phase === "done";
  const failed = status?.state === "error";
  const index = ACME_STEPS.findIndex((step) => step.phase === phase);
  return ACME_STEPS.map((_, i) => {
    if (finished) return "done";
    if (failed) return index < 0 ? "pending" : i < index ? "done" : i === index ? "error" : "pending";
    if (index < 0) return issuing ? (i === 0 ? "active" : "pending") : "pending";
    if (i < index) return "done";
    return i === index ? "active" : "pending";
  });
}

/// 常见签发错误 → 一句人话。原文仍显示，这里只补“该去改什么”。
function acmeErrorHint(message: string): string | null {
  if (message.includes("SubDomainInvalid.RR")) {
    return "DNS 厂商拒绝了记录名：zone 很可能填错了，应填主域名（如 example.com），不是 www. 开头的完整域名。";
  }
  if (message.includes("did not become visible")) {
    return "TXT 记录还没在解析器里生效：确认域名的 DNS 托管在所选厂商、zone 正确；已写入的记录会被自动清理。";
  }
  if (message.includes("Network error")) {
    return "与 CA 的 HTTPS 连接在签发过程中断开了（常见于网络抖动、代理或防火墙）。轮询请求已经自动重试；仍失败可以点「重试签发」，旧的记录会自动清理。";
  }
  if (message.includes("InvalidAccessKeyId") || message.includes("SignatureDoesNotMatch")) {
    return "AccessKey 无效或权限不足：检查 AccessKey ID / Secret，并确认子账号有该域名的解析权限。";
  }
  if (message.includes("Forbidden.RAM") || message.includes("NoPermission")) {
    return "这个 AccessKey 没有修改该域名解析记录的权限，请补授权。";
  }
  if (message.includes("is not implemented")) {
    return "所选 DNS 厂商还没实现，请换一个已实现的厂商。";
  }
  if (message.includes("requires EAB")) {
    return "这个 CA 需要 EAB：把 CA 给的 Key ID 和 HMAC 一起填上。";
  }
  if (message.includes("credential profile not found") || message.includes("is for provider")) {
    return "凭证与所选厂商不匹配：换回该凭证的厂商，或新建一条凭证。";
  }
  if (message.includes("too many certificates")) {
    return "Let's Encrypt 对『完全相同的域名组合』每 7 天最多签 5 张（重复证书限制）。已签出的证书继续有效；只能等日志里的 retry after 之后重试，或给域名集合加/减一个名字（算新的组合），测试用 staging 不占正式额度。";
  }
  if (message.includes("rate") || message.includes("too many")) {
    return "CA 限流：等一段时间再试，或先用 staging 验证配置。";
  }
  return null;
}


/// 留空时输入框里的示例值，比“新建凭证请填写”更能说明该填什么。
const DNS_FIELD_EXAMPLE: Record<string, string> = {
  zone: "如 example.com（不要填 www.）",
  zoneId: "如 Z1D633PJN98FT9",
  region: "如 us-east-1",
  server: "如 192.0.2.53",
  apiUrl: "如 https://auth.acme-dns.io",
  subdomain: "acme-dns 分配的子域名",
};

function AcmeStageList({ status, issuing }: { status: { state?: string; phase?: string } | undefined; issuing: boolean }) {
  const states = acmeStepStates(status, issuing);
  return (
    <div style={{ display: "flex", flexDirection: "column", margin: "6px 0" }}>
      {ACME_STEPS.map((step, i) => {
        const state = states[i];
        const last = i === ACME_STEPS.length - 1;
        return (
          <div key={step.phase} style={{ display: "flex", gap: 12 }}>
            <div style={{ display: "flex", flexDirection: "column", alignItems: "center", width: 22 }}>
              <span
                style={{
                  width: 20,
                  height: 20,
                  borderRadius: "50%",
                  display: "flex",
                  alignItems: "center",
                  justifyContent: "center",
                  fontSize: 12,
                  lineHeight: 1,
                  color: state === "pending" ? "var(--monet-on-surface-variant)" : "var(--monet-on-primary)",
                  background: state === "done"
                    ? "var(--monet-primary)"
                    : state === "error"
                      ? "var(--monet-error)"
                      : "transparent",
                  border: state === "active"
                    ? "2px solid var(--monet-primary)"
                    : state === "pending"
                      ? "2px solid var(--monet-outline-variant)"
                      : "none",
                  boxSizing: "border-box",
                }}
              >
                {state === "done" && "✓"}
                {state === "error" && "!"}
                {state === "active" && (
                  <span className="spinner small" style={{ width: 14, height: 14, borderWidth: 2 }} />
                )}
              </span>
              {!last && (
                <span
                  style={{
                    width: 2,
                    flex: 1,
                    minHeight: 18,
                    background: state === "done" ? "var(--monet-primary)" : "var(--monet-outline-variant)",
                  }}
                />
              )}
            </div>
            <div style={{ paddingBottom: last ? 0 : 18, flex: 1 }}>
              <div
                style={{
                  fontSize: 14,
                  fontWeight: state === "active" ? 600 : 400,
                  color: state === "error" ? "var(--monet-error)" : "var(--monet-on-surface)",
                }}
              >
                {step.label}
                {state === "error" && "（失败）"}
              </div>
              <div style={{ fontSize: 12, color: "var(--monet-on-surface-variant)", marginTop: 2 }}>{step.hint}</div>
            </div>
          </div>
        );
      })}
    </div>
  );
}

async function withElevation<T>(call: () => Promise<T>): Promise<T> {
  try {
    return await call();
  } catch (e) {
    if (!isElevationRequired(e)) throw e;
    if (!(await requestDeveloperPassword())) throw e;
    return await call();
  }
}

function AcmeCard() {
  const [meta, setMeta] = useState<AcmeSettings | null>(null);
  const [certs, setCerts] = useState<CertificatesResponse | null>(null);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);

  const [openId, setOpenId] = useState<string | null>(null);
  const [creating, setCreating] = useState(false);
  const [apexLocked, setApexLocked] = useState(false);
  const [manualApex, setManualApex] = useState(false);
  const [apexDialog, setApexDialog] = useState<string | null>(null);
  const [selectedId, setSelectedId] = useState<string | null>(null);
  const [confirmActivate, setConfirmActivate] = useState<CertificateEntry | null>(null);
  const [confirmDeleteCert, setConfirmDeleteCert] = useState<CertificateEntry | null>(null);

  // 证书草稿
  const [apex, setApex] = useState("");
  const [domains, setDomains] = useState("");
  const [email, setEmail] = useState("");
  const [ca, setCa] = useState("letsencrypt");
  const [provider, setProvider] = useState("cloudflare");
  const [credentialId, setCredentialId] = useState("");
  const [renewBeforeDays, setRenewBeforeDays] = useState(30);
  const [staging, setStaging] = useState(false);
  const [acceptTerms, setAcceptTerms] = useState(false);
  const [enabled, setEnabled] = useState(true);

  // 签发弹窗
  const [issueId, setIssueId] = useState<string | null>(null);
  const [issueStarted, setIssueStarted] = useState(false);

  // 凭证弹窗
  const [credDialog, setCredDialog] = useState<{ mode: "new" | "edit"; id?: string } | null>(null);
  const [credProvider, setCredProvider] = useState("cloudflare");
  const [credName, setCredName] = useState("");
  const [credDns, setCredDns] = useState<Record<string, string>>({});
  const [credKid, setCredKid] = useState("");
  const [credHmac, setCredHmac] = useState("");
  const [credPassword, setCredPassword] = useState("");
  const [credError, setCredError] = useState<string | null>(null);
  const [credTesting, setCredTesting] = useState(false);

  // 删除凭证
  const [deleteCredId, setDeleteCredId] = useState<string | null>(null);
  const [deletePassword, setDeletePassword] = useState("");
  const [deleteError, setDeleteError] = useState<string | null>(null);

  const [domainFilter, setDomainFilter] = useState("");

  const load = async () => {
    setLoading(true);
    try {
      const [settings, list] = await Promise.all([api.getAcme(), api.getCertificates()]);
      setMeta(settings);
      setCerts(list);
      setSelectedId((current) => current && list.entries.some((item) => item.id === current)
        ? current
        : list.entries.find((item) => item.active)?.id ?? list.entries[0]?.id ?? null);
    } catch (e) {
      setError(isNotImplemented(e) ? "后端尚未支持证书管理" : errMsg(e));
    } finally {
      setLoading(false);
    }
  };

  useEffect(() => {
    void load();
  }, []);

  const anyIssuing = certs?.entries.some((entry) => entry.status?.state === "issuing") ?? false;
  useEffect(() => {
    if (!anyIssuing) return;
    const timer = window.setInterval(() => void load(), 3000);
    return () => window.clearInterval(timer);
  }, [anyIssuing]);

  const cas = meta?.cas ?? [];
  const allProviders = meta?.providers ?? [];
  const providers = allProviders.filter((item) => item.implemented);
  const providerGroups = [...new Set(providers.map((item) => item.group))];
  const credentials = meta?.credentials ?? [];
  const caInfo = cas.find((item) => item.id === ca);
  const providerInfo = allProviders.find((item) => item.id === provider);
  const credProviderInfo = allProviders.find((item) => item.id === credProvider);
  const selectedCredential = credentials.find((item) => item.id === credentialId) ?? null;
  const selectedEntry = certs?.entries.find((entry) => entry.id === openId) ?? null;
  const editingUpload = !creating && selectedEntry?.source === "upload";
  const draftDomains = domains.split(/[\s,]+/).map((s) => s.trim()).filter(Boolean);
  const activeEntries = certs?.entries.filter((entry) => entry.active) ?? [];
  const expiringSoon = (certs?.entries ?? []).filter((entry) => {
    const left = entry.notAfter ? Math.ceil((new Date(entry.notAfter).getTime() - Date.now()) / 86_400_000) : null;
    return left !== null && left <= 30;
  });
  const lastAttemptEntry = [...(certs?.entries ?? [])]
    .filter((entry) => entry.lastAttempt)
    .sort((a, b) => (b.lastAttempt ?? "").localeCompare(a.lastAttempt ?? ""))[0];
  const nextCheck = [...(certs?.entries ?? [])]
    .map((entry) => entry.status?.nextAttempt)
    .filter((value): value is string => !!value)
    .sort()[0];
  const issueEntry = certs?.entries.find((entry) => entry.id === issueId) ?? null;
  const selectedCert = certs?.entries.find((entry) => entry.id === selectedId) ?? null;
  const apexEntries = apexDialog
    ? (certs?.entries ?? []).filter((entry) => entry.apex === apexDialog)
    : [];

  const openEditor = (entry: CertificateEntry) => {
    setCreating(false);
    setOpenId(entry.id);
    setSelectedId(entry.id);
    setError(null);
    setApex(entry.apex);
    setDomains(entry.domains.join("\n"));
    setEmail(entry.email);
    setCa(entry.ca);
    setProvider(entry.provider);
    setCredentialId(entry.credentialId);
    setRenewBeforeDays(entry.renewBeforeDays);
    setStaging(entry.staging);
    setAcceptTerms(entry.acceptTerms);
    setEnabled(entry.enabled);
  };

  const openCreate = (apexTarget?: string) => {
    setCreating(true);
    setOpenId("__new__");
    setError(null);
    setApex(apexTarget ?? "");
    setApexLocked(!!apexTarget);
    setManualApex(!!apexTarget);
    setDomains("");
    setEmail(meta?.email ?? "");
    setCa(meta?.ca ?? "letsencrypt");
    setProvider(meta?.provider ?? providers[0]?.id ?? "cloudflare");
    setCredentialId(credentials[0]?.id ?? "");
    setRenewBeforeDays(meta?.renewBeforeDays ?? 30);
    setStaging(false);
    setAcceptTerms(false);
    setEnabled(true);
  };

  /// 与后端相同的归组规则：所有名字的最长公共后缀，至少两段。
  const deriveApex = (names: string[]): string | null => {
    const bases = names.map((name) => (name.startsWith("*.") ? name.slice(2) : name));
    if (!bases.length) return null;
    const first = bases[0].split(".");
    let shared = bases.length === 1 ? Math.min(first.length, 2) : first.length;
    for (const base of bases) {
      const parts = base.split(".");
      let count = 0;
      while (count < shared && count < parts.length
        && parts[parts.length - 1 - count] === first[first.length - 1 - count]) {
        count++;
      }
      shared = count;
    }
    if (shared < 2) return null;
    return first.slice(first.length - shared).join(".");
  };

  const draftDomainsPreview = deriveApex(draftDomains);

  const draftProblem = (): string | null => {
    if (!draftDomains.length) {
      return "至少填一个要签发的域名";
    }
    if (creating && !apexLocked && manualApex) {
      const target = apex.trim().toLowerCase();
      if (!target.includes(".")) {
        return "手动指定的主域名要像 example.com 这样，带上后缀";
      }
      const outside = draftDomains.some((domain) => {
        const base = domain.startsWith("*.") ? domain.slice(2) : domain;
        return base !== target && !base.endsWith("." + target);
      });
      if (outside) {
        return "这些域名不属于手动指定的主域名，请改主域名或分开申请";
      }
    }
    if (creating && !apexLocked && !manualApex && !draftDomainsPreview) {
      return "这些域名不属于同一个主域名，请分开申请";
    }
    if (!editingUpload && !email.includes("@")) {
      return "邮箱要能收信：CA 用它做到期通知";
    }
    if (!editingUpload && !selectedCredential) {
      return "先选一条 DNS 凭证（没有就点“管理 DNS 凭证”新建）";
    }
    return null;
  };

  const saveEntry = async (requestIssue: boolean) => {
    const problem = draftProblem();
    if (problem) {
      setError(problem);
      return;
    }
    setError(null);
    setBusy(true);
    try {
      const body: CertificateInput = {
        apex: manualApex || apexLocked ? apex.trim().toLowerCase() : "",
        domains: draftDomains,
        ca,
        email: email.trim(),
        provider,
        credentialId,
        renewBeforeDays,
        staging,
        acceptTerms,
        enabled,
      };
      const entry = creating
        ? await withElevation(() => api.createCertificate(body))
        : await withElevation(() => api.updateCertificate(openId ?? "", body));
      setCreating(false);
      setOpenId(entry.id);
      await load();
      toast("success", "证书配置已保存");
      if (requestIssue) {
        setIssueId(entry.id);
        setIssueStarted(false);
      }
    } catch (e) {
      setError(errMsg(e));
    } finally {
      setBusy(false);
    }
  };

  const startIssue = async (entryId: string) => {
    setIssueStarted(true);
    try {
      await withElevation(() => api.issueCertificate(entryId));
      toast("info", "已开始签发，阶段会自动刷新");
      await load();
    } catch (e) {
      setError(errMsg(e));
    }
  };

  const doActivate = async (entry: CertificateEntry) => {
    setBusy(true);
    setError(null);
    try {
      await withElevation(() => api.activateCertificate(entry.id));
      await load();
      toast("success", `已把 ${entry.apex} 的默认证书切换到这张`);
    } catch (e) {
      setError(errMsg(e));
    } finally {
      setBusy(false);
    }
  };

  /// staging 证书会让浏览器拦截面板，先走页面内确认框再切。
  const activateEntry = (entry: CertificateEntry) => {
    if (entry.staging) {
      setApexDialog(null);
      setConfirmActivate(entry);
      return;
    }
    void doActivate(entry);
  };

  const doDelete = async (entry: CertificateEntry) => {
    setBusy(true);
    setError(null);
    try {
      await withElevation(() => api.deleteCertificate(entry.id));
      if (openId === entry.id) {
        setOpenId(null);
      }
      if (selectedId === entry.id) {
        setSelectedId(null);
      }
      await load();
      toast("info", "证书已删除");
    } catch (e) {
      setError(errMsg(e));
    } finally {
      setBusy(false);
    }
  };

  const deleteEntry = (entry: CertificateEntry) => {
    setApexDialog(null);
    setConfirmDeleteCert(entry);
  };

  const openCredential = (mode: "new" | "edit", profile?: AcmeCredentialProfile) => {
    setCredError(null);
    setCredPassword("");
    if (mode === "edit" && profile) {
      setCredDialog({ mode, id: profile.id });
      setCredProvider(profile.provider);
      setCredName(profile.name);
    } else {
      setCredDialog({ mode });
      setCredProvider(provider || providers[0]?.id || "cloudflare");
      setCredName("");
    }
    setCredDns({});
    setCredKid("");
    setCredHmac("");
  };

  const saveCredential = async () => {
    if (!credPassword) {
      setCredError("保存凭证需要输入面板密码");
      return;
    }
    setCredError(null);
    setBusy(true);
    try {
      const saved = await withElevation(() => api.saveAcmeCredentials({
        id: credDialog?.mode === "edit" ? credDialog.id : undefined,
        name: credName.trim() || credProvider,
        provider: credProvider,
        dns: credDns,
        eab: credKid || credHmac ? { kid: credKid, hmacKey: credHmac } : undefined,
        panelPassword: credPassword,
      }));
      const next = await api.getAcme();
      setMeta(next);
      if (openId) {
        setCredentialId(saved.id);
        setProvider(saved.provider);
      }
      setCredDialog(null);
      toast("success", "DNS 凭证已保存");
    } catch (e) {
      setCredError(errMsg(e));
    } finally {
      setBusy(false);
    }
  };

  const testCredential = async () => {
    setCredError(null);
    setCredTesting(true);
    try {
      const result = await withElevation(() => api.testAcmeCredentials({
        id: credDialog?.mode === "edit" ? credDialog.id : undefined,
        provider: credProvider,
        dns: credDns,
      }));
      toast("success", result.message || "凭证可用");
    } catch (e) {
      setCredError(errMsg(e));
    } finally {
      setCredTesting(false);
    }
  };

  const deleteCredential = async () => {
    if (!deletePassword) {
      setDeleteError("需要面板密码");
      return;
    }
    setDeleteError(null);
    setBusy(true);
    try {
      await withElevation(() => api.clearAcmeCredentials(deletePassword, deleteCredId ?? undefined));
      const next = await api.getAcme();
      setMeta(next);
      if (!next.credentials.some((item) => item.id === credentialId)) {
        setCredentialId("");
      }
      setDeleteCredId(null);
      setDeletePassword("");
      toast("info", "凭证已删除");
    } catch (e) {
      setDeleteError(errMsg(e));
    } finally {
      setBusy(false);
    }
  };

  const daysLeft = (value: string | null): number | null => {
    if (!value) return null;
    const diff = new Date(value).getTime() - Date.now();
    return Math.ceil(diff / 86_400_000);
  };

  const stateTag = (entry: CertificateEntry) => {
    if (entry.status?.state === "issuing") return <span className="tag warn">签发中</span>;
    if (entry.active) {
      return (
        <>
          <span className="tag running">默认</span>
          {entry.staging && <span className="tag warn" style={{ marginLeft: 4 }}>staging</span>}
        </>
      );
    }
    if (entry.staging) return <span className="tag warn">staging</span>;
    if (entry.status?.state === "error") return <span className="tag warn">上次失败</span>;
    if (entry.pending) return <span className="tag plain">待重新签发</span>;
    if (entry.source === "upload") return <span className="tag plain">备用（上传）</span>;
    return <span className="tag plain">备用</span>;
  };

  /// 一张证书是否覆盖某个域名：精确匹配，或一级通配符。
  const coveredBy = (domain: string, entry: CertificateEntry): "exact" | "wildcard" | null => {
    const names = entry.issuedDomains.length ? entry.issuedDomains : entry.domains;
    if (names.includes(domain)) return "exact";
    const dot = domain.indexOf(".");
    if (dot > 0 && names.includes("*." + domain.slice(dot))) return "wildcard";
    return null;
  };

  const groups = new Map<string, CertificateEntry[]>();
  for (const entry of certs?.entries ?? []) {
    const list = groups.get(entry.apex) ?? [];
    list.push(entry);
    groups.set(entry.apex, list);
  }
  const sortedGroups = [...groups.entries()].sort((a, b) => a[0].localeCompare(b[0]));

  const allNames = [...new Set((certs?.entries ?? []).flatMap((entry) =>
    entry.issuedDomains.length ? entry.issuedDomains : entry.domains))].sort();
  const visibleNames = allNames.filter((name) => !domainFilter.trim()
    || name.toLowerCase().includes(domainFilter.trim().toLowerCase()));

  const sectionTitle = (index: number, title: string, hint: string) => (
    <div style={{ display: "flex", alignItems: "baseline", gap: 8, margin: "4px 0 2px" }}>
      <span
        style={{
          width: 20,
          height: 20,
          borderRadius: "50%",
          background: "var(--monet-primary-container)",
          color: "var(--monet-on-primary-container)",
          fontSize: 12,
          fontWeight: 600,
          display: "inline-flex",
          alignItems: "center",
          justifyContent: "center",
        }}
      >
        {index}
      </span>
      <span style={{ fontSize: 14, fontWeight: 600 }}>{title}</span>
      <span style={{ fontSize: 12, color: "var(--monet-on-surface-variant)" }}>{hint}</span>
    </div>
  );

  return (
    <div style={{ marginTop: 16 }}>
      <div className="section-caption">
        <KeepIcon size={16} />
        证书管理
      </div>
      <div className="card">
        {loading && !certs ? (
          <div style={{ display: "flex", alignItems: "center", gap: 10, padding: 12 }}>
            <span className="spinner" />
            <span>正在读取证书…</span>
          </div>
        ) : !certs ? (
          <div style={{ padding: 12, color: "var(--monet-error)" }}>{error ?? "证书服务不可用"}</div>
        ) : (
          <div style={{ display: "flex", flexDirection: "column", gap: 12 }}>
            {!certs.available && (
              <div style={{ padding: "8px 12px", border: "1px solid var(--monet-error)", borderRadius: 4, color: "var(--monet-error)", fontSize: 12 }}>
                证书服务未初始化：检查数据目录权限，或查看面板日志。
              </div>
            )}

            <div
              style={{
                border: "1px solid var(--monet-outline-variant)",
                borderRadius: 6,
                padding: "10px 12px",
                display: "flex",
                flexDirection: "column",
                gap: 8,
              }}
            >
              <div style={{ display: "flex", alignItems: "baseline", gap: 8 }}>
                <span style={{ fontSize: 14, fontWeight: 600 }}>总览</span>
                <span style={{ fontSize: 12, color: "var(--monet-on-surface-variant)" }}>面板现在的证书状态</span>
              </div>
              <div style={{ display: "flex", flexWrap: "wrap", gap: "6px 24px", fontSize: 13 }}>
                <span>主域名 <strong>{sortedGroups.length}</strong></span>
                <span>证书 <strong>{certs.entries.length}</strong></span>
                <span>覆盖域名 <strong>{allNames.length}</strong></span>
                <span style={{ color: expiringSoon.length ? "var(--monet-error)" : undefined }}>
                  30 天内到期 <strong>{expiringSoon.length}</strong>
                </span>
              </div>
              <div style={{ fontSize: 13, lineHeight: 1.9 }}>
                {activeEntries.length ? (
                  activeEntries.map((entry) => (
                    <div key={entry.id}>
                      当前默认 · <strong>{entry.apex}</strong>：
                      {entry.source === "acme" ? "ACME" : "上传"} ·{" "}
                      {entry.notAfter
                        ? `${formatDateTime(entry.notAfter)}（剩 ${daysLeft(entry.notAfter) ?? "?"} 天）`
                        : "尚未签发"}{" "}
                      {stateTag(entry)}
                    </div>
                  ))
                ) : (
                  <div style={{ color: "var(--monet-on-surface-variant)" }}>
                    当前没有受管证书，面板使用自签名证书。
                  </div>
                )}
              </div>
              <div style={{ fontSize: 12, color: "var(--monet-on-surface-variant)" }}>
                最近一次签发：
                {lastAttemptEntry?.lastAttempt
                  ? `${formatDateTime(lastAttemptEntry.lastAttempt)} ${lastAttemptEntry.lastError ? "失败" : "成功"}（${lastAttemptEntry.apex}）`
                  : "还没有记录"}
                {nextCheck && ` · 下次自动检查：${formatDateTime(nextCheck)}`}
              </div>
            </div>

            {sortedGroups.length === 0 ? (
              <div style={{ padding: "10px 12px", border: "1px dashed var(--monet-outline-variant)", borderRadius: 6, fontSize: 13 }}>
                还没有受管证书。先建一个主域名，填好域名与 DNS 凭证后再签发。
              </div>
            ) : (
              <div style={{ display: "flex", flexDirection: "column", gap: 10 }}>
                {sortedGroups.map(([groupApex, list]) => (
                  <div key={groupApex} style={{ border: "1px solid var(--monet-outline-variant)", borderRadius: 6, overflow: "hidden" }}>
                    <div style={{ display: "flex", alignItems: "center", gap: 12, padding: "8px 12px", background: "var(--monet-surface-container-low)", fontSize: 13, flexWrap: "wrap" }}>
                      <strong>{groupApex}</strong>
                      <span style={{ color: "var(--monet-on-surface-variant)" }}>{list.length} 张证书</span>
                      {(() => {
                        const preset = list.find((entry) => entry.active);
                        return preset ? (
                          <>
                            <span className="tag running">默认</span>
                            <span style={{ fontSize: 12, color: "var(--monet-on-surface-variant)" }}>
                              {preset.source === "acme" ? "ACME" : "上传"} · {preset.notAfter ? formatDateTime(preset.notAfter) : "尚未签发"}
                            </span>
                          </>
                        ) : (
                          <span className="tag plain">未设默认</span>
                        );
                      })()}
                      <span style={{ flex: 1 }} />
                      <button className="btn btn-text dim" disabled={busy} onClick={() => setApexDialog(groupApex)}>
                        管理
                      </button>
                    </div>
                    {list.map((entry) => {
                      const left = daysLeft(entry.notAfter);
                      return (
                        <div
                          key={entry.id}
                          onClick={() => setSelectedId(entry.id)}
                          style={{
                            display: "flex",
                            flexWrap: "wrap",
                            alignItems: "center",
                            gap: "6px 16px",
                            padding: "8px 12px 8px 26px",
                            borderTop: "1px solid var(--monet-outline-variant)",
                            fontSize: 13,
                            cursor: "pointer",
                            background: selectedId === entry.id ? "var(--monet-secondary-container)" : "transparent",
                          }}
                        >
                          <span style={{ minWidth: 54 }}>{entry.source === "acme" ? "ACME" : "上传"}</span>
                          <span style={{ minWidth: 130 }}>
                            {entry.notAfter ? formatDateTime(entry.notAfter) : "—"}
                            {left !== null && (
                              <span style={{ marginLeft: 6, fontSize: 11, color: left < 15 ? "var(--monet-error)" : "var(--monet-on-surface-variant)" }}>
                                剩 {left} 天
                              </span>
                            )}
                          </span>
                          <span>{stateTag(entry)}</span>
                          <span style={{ flex: 1, minWidth: 220, fontSize: 12, color: "var(--monet-on-surface-variant)", wordBreak: "break-all" }}>
                            覆盖：{entry.domains.join("、")}
                          </span>
                          <span style={{ display: "flex", gap: 4 }} onClick={(e) => e.stopPropagation()}>
                            <button className="btn btn-text dim" disabled={busy} onClick={() => openEditor(entry)}>管理</button>
                            {entry.source === "acme" && (
                              <button className="btn btn-text dim" disabled={busy} onClick={() => { setIssueId(entry.id); setIssueStarted(false); }}>签发</button>
                            )}
                            {!entry.active && entry.hasFiles && (
                              <button className="btn btn-text dim" disabled={busy} onClick={() => void activateEntry(entry)}>设为默认</button>
                            )}
                            {!entry.active && (
                              <button className="btn btn-text dim" disabled={busy} onClick={() => void deleteEntry(entry)}>删除</button>
                            )}
                          </span>
                        </div>
                      );
                    })}
                  </div>
                ))}
              </div>
            )}

            {selectedCert && (
              <div style={{ border: "1px solid var(--monet-outline-variant)", borderRadius: 6, padding: "10px 12px", fontSize: 12, lineHeight: 1.9 }}>
                <div style={{ display: "flex", flexWrap: "wrap", alignItems: "center", gap: 8 }}>
                  <span style={{ fontSize: 13, fontWeight: 600 }}>这张证书 · {selectedCert.apex}</span>
                  <span>{selectedCert.source === "acme" ? "ACME" : "上传"}</span>
                  <span>{stateTag(selectedCert)}</span>
                  <span style={{ flex: 1 }} />
                  <button className="btn btn-text dim" disabled={busy} onClick={() => openEditor(selectedCert)}>管理</button>
                  {selectedCert.source === "acme" && (
                    <button className="btn btn-text dim" disabled={busy} onClick={() => { setIssueId(selectedCert.id); setIssueStarted(false); }}>签发</button>
                  )}
                  {!selectedCert.active && selectedCert.hasFiles && (
                    <button className="btn btn-text dim" disabled={busy} onClick={() => void activateEntry(selectedCert)}>设为默认</button>
                  )}
                </div>
                {selectedCert.subject && <div>Subject：<code>{selectedCert.subject}</code></div>}
                {selectedCert.issuer && <div>Issuer：{selectedCert.issuer}</div>}
                {selectedCert.sans?.length ? <div>SAN：<code>{selectedCert.sans.join("、")}</code></div> : null}
                {selectedCert.notAfter && <div>过期时间：{formatDateTime(selectedCert.notAfter)}</div>}
                {selectedCert.fingerprintSha256 && (
                  <div style={{ wordBreak: "break-all" }}>SHA-256：<code>{selectedCert.fingerprintSha256}</code></div>
                )}
                {!selectedCert.subject && (
                  <div style={{ color: "var(--monet-on-surface-variant)" }}>这张证书还没有文件（未签发或未上传）。</div>
                )}
              </div>
            )}

            <div style={{ display: "flex", gap: 8 }}>
              <button className="btn btn-raised ripple-host" disabled={busy} onClick={() => openCreate()}>
                {sortedGroups.length === 0 ? "添加主域名" : "申请证书"}
              </button>
            </div>

            {allNames.length > 0 && (
              <div style={{ borderTop: "1px solid var(--monet-outline-variant)", paddingTop: 10 }}>
                <div style={{ display: "flex", alignItems: "center", gap: 10, marginBottom: 6 }}>
                  <span style={{ fontSize: 14, fontWeight: 600 }}>域名覆盖查询</span>
                  <input
                    className="input"
                    style={{ maxWidth: 240 }}
                    value={domainFilter}
                    onChange={(e) => setDomainFilter(e.target.value)}
                    placeholder="输入域名过滤，如 www.example.com"
                  />
                  <span style={{ fontSize: 12, color: "var(--monet-on-surface-variant)" }}>
                    看某个域名由哪张证书覆盖、是否靠通配符
                  </span>
                </div>
                <table style={{ width: "100%", borderCollapse: "collapse", fontSize: 13 }}>
                  <thead>
                    <tr style={{ color: "var(--monet-on-surface-variant)", textAlign: "left" }}>
                      <th style={{ padding: "4px 8px", fontWeight: 500 }}>域名</th>
                      <th style={{ padding: "4px 8px", fontWeight: 500 }}>由哪张证书覆盖</th>
                      <th style={{ padding: "4px 8px", fontWeight: 500 }}>方式</th>
                      <th style={{ padding: "4px 8px", fontWeight: 500 }}>状态</th>
                    </tr>
                  </thead>
                  <tbody>
                    {visibleNames.map((name) => {
                      const covers = (certs.entries ?? [])
                        .map((entry) => ({ entry, how: coveredBy(name, entry) }))
                        .filter((item) => item.how !== null);
                      return (
                        <tr key={name} style={{ borderTop: "1px solid var(--monet-outline-variant)" }}>
                          <td style={{ padding: "6px 8px" }}><code>{name}</code></td>
                          <td style={{ padding: "6px 8px" }}>
                            {covers.length === 0
                              ? "（没有）"
                              : covers.map(({ entry }) => `${entry.apex}（${entry.source === "acme" ? "ACME" : "上传"}${entry.active ? "，当前使用" : ""}）`).join("、")}
                          </td>
                          <td style={{ padding: "6px 8px" }}>
                            {covers.length === 0
                              ? "—"
                              : covers.map(({ how }) => how === "wildcard" ? "通配符" : "精确").join("、")}
                          </td>
                          <td style={{ padding: "6px 8px" }}>
                            {covers.some(({ entry }) => entry.active) ? "生效中" : covers.length ? "仅在备用证书里" : "无证书覆盖"}
                          </td>
                        </tr>
                      );
                    })}
                  </tbody>
                </table>
              </div>
            )}

            {openId && (creating || selectedEntry) && (
              <div style={{ borderTop: "1px solid var(--monet-outline-variant)", paddingTop: 12, display: "flex", flexDirection: "column", gap: 10 }}>
                {sectionTitle(1, "证书需求", creating ? "主域名自动分析，只填完整域名" : `${selectedEntry!.apex} · 主域名由域名自动归组`)}
                {creating ? (
                  apexLocked ? (
                    <div className="form-hint">
                      归入主域名：<code>{apex}</code>（从主域名管理进入；同一主域名下的证书共用一个 DNS zone）
                    </div>
                  ) : (
                    <>
                      <label className="input-check">
                        <input
                          type="checkbox"
                          checked={manualApex}
                          onChange={(e) => {
                            setManualApex(e.target.checked);
                            if (!e.target.checked) {
                              setApex("");
                            }
                          }}
                          disabled={busy}
                        />
                        <span>手动指定主域名（导入外部已签发的证书时用）</span>
                      </label>
                      {manualApex ? (
                        <div className="form-row" style={{ marginBottom: 0 }}>
                          <span className="form-label">主域名</span>
                          <input
                            className="input"
                            value={apex}
                            onChange={(e) => setApex(e.target.value)}
                            placeholder="example.com"
                            disabled={busy}
                          />
                          <span className="form-hint">
                            证书会归到这个主域名下；域名成员必须都属于它。填已有主域名就并入，填新的就单独成组。
                          </span>
                        </div>
                      ) : (
                        <div className="form-hint">
                          主域名不用手填：按下面填写的完整域名自动分析归组，例如 <code>www.example.com</code> 归到
                          <code>example.com</code>；不属于同一主域名的证书请分开申请。
                        </div>
                      )}
                    </>
                  )
                ) : (
                  <div className="form-hint">主域名：<code>{selectedEntry!.apex}</code>（同一主域名下可以有多张证书）</div>
                )}

                <div className="form-row" style={{ marginBottom: 0 }}>
                  <span className="form-label">需要证书的完整域名 {editingUpload ? "（上传证书不可编辑）" : "*"}</span>
                  {editingUpload ? (
                    <div className="form-hint">{selectedEntry!.domains.join("、")}</div>
                  ) : (
                    <>
                      <textarea
                        className="input"
                        rows={3}
                        value={domains}
                        onChange={(e) => setDomains(e.target.value)}
                        placeholder={"example.com\nwww.example.com\n*.example.com"}
                        disabled={busy}
                      />
                      <span className="form-hint">
                        每行一个，填要签发的完整域名。默认只签这里写下的名字：要 www 就写 www；
                        <code>*.example.com</code> 只覆盖一级子域，不含 example.com 本身。改完要重新签发才生效。
                      </span>
                      {creating && (
                        <span className="form-hint">
                          {apexLocked || manualApex
                            ? <>归入主域名：<code>{apex || "（未填）"}</code>{apexLocked ? "（自动管理）" : "（手动指定）"}</>
                            : draftDomainsPreview
                              ? <>将归入主域名：<code>{draftDomainsPreview}</code>（自动分析）</>
                              : draftDomains.length
                                ? "这些域名不属于同一个主域名，请分开申请。"
                                : "填写完整域名后会自动分析主域名。"}
                        </span>
                      )}
                    </>
                  )}
                </div>

                {!editingUpload && (
                  <>
                    <div style={{ display: "flex", gap: 10, flexWrap: "wrap" }}>
                      <div className="form-row" style={{ flex: 1, minWidth: 220, marginBottom: 0 }}>
                        <span className="form-label">联系邮箱 *</span>
                        <input className="input" value={email} onChange={(e) => setEmail(e.target.value)} placeholder="ops@example.com" disabled={busy} />
                        <span className="form-hint">CA 用它发送到期、吊销通知；不会写进证书。</span>
                      </div>
                      <div className="form-row" style={{ flex: 1, minWidth: 220, marginBottom: 0 }}>
                        <span className="form-label">到期前多少天续期</span>
                        <input className="input" type="number" min={7} max={60} value={renewBeforeDays} onChange={(e) => setRenewBeforeDays(Number(e.target.value) || 30)} disabled={busy} />
                        <span className="form-hint">剩余天数低于这个值就自动续期，7–60，建议 30。</span>
                      </div>
                    </div>

                    <div className="form-row" style={{ marginBottom: 0 }}>
                      <span className="form-label">证书颁发机构（CA）</span>
                      <select className="input" value={ca} onChange={(e) => setCa(e.target.value)} disabled={busy}>
                        {cas.map((item) => (
                          <option key={item.id} value={item.id}>{item.displayName}</option>
                        ))}
                      </select>
                      <span className="form-hint">
                        {caInfo?.rootHint ?? "默认 Let's Encrypt，免费且被主流浏览器信任。"}
                        {caInfo?.requiresEab && " 这个 CA 需要 EAB：在 DNS 凭证里填 Key ID 和 HMAC Key。"}
                      </span>
                    </div>

                    <div style={{ display: "flex", gap: 16, flexWrap: "wrap" }}>
                      <label className="input-check">
                        <input type="checkbox" checked={staging} onChange={(e) => setStaging(e.target.checked)} disabled={busy} />
                        <span>
                          先用 staging 试跑
                          <span style={{ display: "block", fontSize: 12, color: "var(--monet-on-surface-variant)" }}>
                            测试证书，浏览器不信任；流程与生产一致，不消耗正式额度。
                          </span>
                        </span>
                      </label>
                      <label className="input-check">
                        <input type="checkbox" checked={acceptTerms} onChange={(e) => setAcceptTerms(e.target.checked)} disabled={busy} />
                        <span>同意 CA 条款</span>
                      </label>
                    </div>

                    {sectionTitle(2, "DNS 凭证", "面板用它在 DNS 里写 _acme-challenge 记录")}
                    <div className="form-row" style={{ marginBottom: 0 }}>
                      <span className="form-label">DNS 厂商</span>
                      <select
                        className="input"
                        value={provider}
                        onChange={(e) => {
                          setProvider(e.target.value);
                          const fallback = credentials.find((item) => item.provider === e.target.value);
                          setCredentialId(fallback?.id ?? "");
                        }}
                        disabled={busy}
                      >
                        {providerGroups.map((group) => (
                          <optgroup key={group} label={group}>
                            {providers.filter((item) => item.group === group).map((item) => (
                              <option key={item.id} value={item.id}>{item.label}</option>
                            ))}
                          </optgroup>
                        ))}
                      </select>
                      <span className="form-hint">域名的 DNS 托管在哪家就选哪家。</span>
                    </div>

                    <div style={{ display: "flex", flexDirection: "column", gap: 6 }}>
                      <div style={{ display: "flex", alignItems: "center", gap: 10 }}>
                        <span className="form-label" style={{ margin: 0 }}>用哪条凭证</span>
                        <button className="btn btn-text dim" disabled={busy} onClick={() => openCredential("new")}>
                          新建凭证
                        </button>
                      </div>
                      {credentials.length === 0 && (
                        <div className="form-hint">还没有 DNS 凭证：点「新建凭证」，填厂商的 API Token / AccessKey。</div>
                      )}
                      {credentials.map((profile) => {
                        const active = credentialId === profile.id;
                        const zone = profile.maskedDns?.zone;
                        const mismatched = profile.provider !== provider;
                        return (
                          <label
                            key={profile.id}
                            style={{
                              display: "flex",
                              alignItems: "center",
                              gap: 10,
                              padding: "8px 10px",
                              borderRadius: 6,
                              cursor: busy ? "default" : "pointer",
                              border: `1px solid ${active ? "var(--monet-primary)" : "var(--monet-outline-variant)"}`,
                              background: active ? "var(--monet-secondary-container)" : "transparent",
                              opacity: mismatched ? 0.65 : 1,
                            }}
                          >
                            <input
                              type="radio"
                              name={`credential-${openId}`}
                              checked={active}
                              disabled={busy || mismatched}
                              onChange={() => {
                                setCredentialId(profile.id);
                                setProvider(profile.provider);
                              }}
                            />
                            <span style={{ flex: 1 }}>
                              <strong>{profile.name}</strong>
                              <span style={{ fontSize: 12, color: "var(--monet-on-surface-variant)" }}> · {profile.provider}</span>
                              {zone && (
                                <span style={{ fontSize: 12, color: "var(--monet-on-surface-variant)" }}>
                                  {" "}· zone <code>{zone}</code>
                                </span>
                              )}
                              {mismatched && <span style={{ fontSize: 11, color: "var(--monet-error)" }}> · 与当前厂商不一致</span>}
                            </span>
                            {active && <span className="tag running">使用中</span>}
                          </label>
                        );
                      })}
                    </div>

                    {selectedCredential && (
                      <div className="form-hint" style={{ lineHeight: 1.9 }}>
                        已保存的值（只读）：
                        {Object.entries(selectedCredential.maskedDns ?? {}).filter(([key]) => key !== "zone").map(([key, value]) => (
                          <span key={key} style={{ marginRight: 12 }}>
                            {allProviders.find((item) => item.id === selectedCredential.provider)?.fields.find((f) => f.key === key)?.label ?? key}：<code>{value}</code>
                          </span>
                        ))}
                        {selectedCredential.eabConfigured && <span>EAB：已配置</span>}
                      </div>
                    )}

                    {sectionTitle(3, "签发", "核对后保存并签发；改域名要重新签发")}
                    <div style={{ border: "1px solid var(--monet-outline-variant)", borderRadius: 6, padding: "10px 12px", fontSize: 13, lineHeight: 1.9 }}>
                      <div>域名：<code>{draftDomains.join("、") || "（未填）"}</code></div>
                      <div>CA：{caInfo?.displayName ?? ca}{staging ? "（staging 测试证书）" : "（生产证书）"}</div>
                      <div>DNS 厂商：{providerInfo?.label ?? provider}</div>
                      <div>DNS 凭证：{selectedCredential ? selectedCredential.name : "未选择"}</div>
                      <div>续期：到期前 {renewBeforeDays} 天{enabled ? "" : " · 自动续期已停用"}</div>
                    </div>
                    <label className="input-check">
                      <input type="checkbox" checked={enabled} onChange={(e) => setEnabled(e.target.checked)} disabled={busy} />
                      <span>启用自动续期（关掉只保存配置，不再自动签）</span>
                    </label>
                    <div className="form-hint">
                      签发会在 DNS 里临时写 <code>_acme-challenge</code> TXT 记录，验证后自动删除；失败会保留当前证书。
                    </div>

                    {selectedEntry?.status?.state === "error" && selectedEntry.lastError && (
                      <div className="form-error" style={{ display: "block", lineHeight: 1.6 }}>
                        {selectedEntry.lastError}
                        {acmeErrorHint(selectedEntry.lastError) && (
                          <div style={{ marginTop: 4 }}>{acmeErrorHint(selectedEntry.lastError)}</div>
                        )}
                      </div>
                    )}
                    {(selectedEntry?.status?.state === "issuing" || selectedEntry?.status?.state === "error") && (
                      <AcmeStageList status={selectedEntry?.status} issuing={selectedEntry?.status?.state === "issuing"} />
                    )}
                  </>
                )}

                {editingUpload && (
                  <div className="form-hint">
                    上传的证书不会自动续期。想让它接管，需要另建一张 ACME 证书（同一主域名下允许并存）。
                  </div>
                )}

                {error && <div className="form-error">{error}</div>}

                <div style={{ display: "flex", gap: 8, flexWrap: "wrap" }}>
                  {!editingUpload && (
                    <>
                      <button className="btn btn-outline ripple-host" disabled={busy} onClick={() => void saveEntry(false)}>
                        保存配置
                      </button>
                      <button className="btn btn-raised ripple-host" disabled={busy} onClick={() => void saveEntry(true)}>
                        保存并签发
                      </button>
                    </>
                  )}
                  {selectedEntry && !selectedEntry.active && selectedEntry.hasFiles && (
                    <button className="btn btn-outline ripple-host" disabled={busy} onClick={() => void activateEntry(selectedEntry)}>
                      设为该主域名默认
                    </button>
                  )}
                  <button className="btn btn-text dim" disabled={busy} onClick={() => setOpenId(null)}>
                    收起
                  </button>
                </div>
              </div>
            )}

            {error && !openId && <div className="form-error">{error}</div>}
          </div>
        )}
      </div>

      <div className="section-caption" style={{ marginTop: 16 }}>
        <KeepIcon size={16} />
        DNS 凭证
      </div>
      <div className="card">
        {credentials.length === 0 ? (
          <div style={{ display: "flex", alignItems: "center", gap: 12, padding: 12, fontSize: 13 }}>
            <span style={{ color: "var(--monet-on-surface-variant)" }}>还没有 DNS 凭证。</span>
            <button className="btn btn-raised ripple-host" disabled={busy} onClick={() => openCredential("new")}>
              新建凭证
            </button>
          </div>
        ) : (
          <div style={{ display: "flex", flexDirection: "column", gap: 10 }}>
            <table style={{ width: "100%", borderCollapse: "collapse", fontSize: 13 }}>
              <thead>
                <tr style={{ color: "var(--monet-on-surface-variant)", textAlign: "left" }}>
                  <th style={{ padding: "6px 8px", fontWeight: 500 }}>名称</th>
                  <th style={{ padding: "6px 8px", fontWeight: 500 }}>厂商</th>
                  <th style={{ padding: "6px 8px", fontWeight: 500 }}>字段（脱敏）</th>
                  <th style={{ padding: "6px 8px", fontWeight: 500 }}>EAB</th>
                  <th style={{ padding: "6px 8px", fontWeight: 500 }}>被哪些证书使用</th>
                  <th style={{ padding: "6px 8px", fontWeight: 500 }}>操作</th>
                </tr>
              </thead>
              <tbody>
                {credentials.map((profile) => {
                  const usedBy = (certs?.entries ?? []).filter((entry) => entry.credentialId === profile.id);
                  const fields = allProviders.find((item) => item.id === profile.provider)?.fields ?? [];
                  return (
                    <tr key={profile.id} style={{ borderTop: "1px solid var(--monet-outline-variant)" }}>
                      <td style={{ padding: "8px" }}><strong>{profile.name}</strong></td>
                      <td style={{ padding: "8px" }}>{allProviders.find((item) => item.id === profile.provider)?.label ?? profile.provider}</td>
                      <td style={{ padding: "8px", fontSize: 12 }}>
                        {Object.entries(profile.maskedDns ?? {}).filter(([key]) => key !== "zone").map(([key, value]) => (
                          <div key={key}>
                            {fields.find((f) => f.key === key)?.label ?? key}：<code>{value}</code>
                          </div>
                        ))}
                      </td>
                      <td style={{ padding: "8px" }}>{profile.eabConfigured ? "已配置" : "—"}</td>
                      <td style={{ padding: "8px", fontSize: 12 }}>
                        {usedBy.length ? usedBy.map((entry) => entry.apex).join("、") : "未被使用"}
                      </td>
                      <td style={{ padding: "8px" }}>
                        <div style={{ display: "flex", gap: 4 }}>
                          <button className="btn btn-text dim" disabled={busy} onClick={() => openCredential("edit", profile)}>编辑</button>
                          <button className="btn btn-text dim" disabled={busy} onClick={() => { setDeleteCredId(profile.id); setDeletePassword(""); setDeleteError(null); }}>删除</button>
                        </div>
                      </td>
                    </tr>
                  );
                })}
              </tbody>
            </table>
            <div style={{ display: "flex", gap: 8 }}>
              <button className="btn btn-raised ripple-host" disabled={busy} onClick={() => openCredential("new")}>
                新建凭证
              </button>
            </div>
            <div style={{ fontSize: 12, color: "var(--monet-on-surface-variant)" }}>
              凭证只写不读：密钥只显示末四位，留空的字段在保存时保留原值；它等于域名解析的写权限，建议用只允许改 DNS 记录的子账号。
            </div>
          </div>
        )}
      </div>

      <Dialog
        open={!!apexDialog}
        title={apexDialog ? `${apexDialog} · 主域名管理` : "主域名管理"}
        onClose={() => { if (!busy) setApexDialog(null); }}
      >
        <div style={{ maxWidth: 620, display: "flex", flexDirection: "column", gap: 10 }}>
          <div style={{ fontSize: 13, color: "var(--monet-on-surface-variant)" }}>
            同一个主域名下的证书共用这个 DNS zone（{apexDialog}）。申请新证书时填写需要覆盖的完整域名即可，
            不需要重复填 zone。
          </div>
          {apexEntries.length === 0 ? (
            <div className="form-hint">这个主域名下还没有证书。</div>
          ) : (
            apexEntries.map((entry) => (
              <div key={entry.id} style={{ border: "1px solid var(--monet-outline-variant)", borderRadius: 6, padding: "8px 10px", fontSize: 13 }}>
                <div style={{ display: "flex", flexWrap: "wrap", gap: "4px 14px", alignItems: "center" }}>
                  <span>{entry.source === "acme" ? "ACME" : "上传"}</span>
                  <span>{entry.notAfter ? formatDateTime(entry.notAfter) : "尚未签发"}</span>
                  <span>{stateTag(entry)}</span>
                  <span style={{ flex: 1 }} />
                  {!entry.active && entry.hasFiles && (
                    <button className="btn btn-text dim" disabled={busy} onClick={() => void activateEntry(entry)}>
                      设为默认
                    </button>
                  )}
                  {!entry.active && (
                    <button className="btn btn-text dim" disabled={busy} onClick={() => void deleteEntry(entry)}>
                      删除
                    </button>
                  )}
                </div>
                <div style={{ marginTop: 4, fontSize: 12, color: "var(--monet-on-surface-variant)", wordBreak: "break-all" }}>
                  覆盖：{entry.domains.join("、")}
                </div>
              </div>
            ))
          )}
          <div className="dialog-actions">
            <button
              className="btn btn-raised"
              disabled={busy}
              onClick={() => {
                const target = apexDialog;
                setApexDialog(null);
                if (target) {
                  openCreate(target);
                }
              }}
            >
              为该主域名申请证书
            </button>
            <button className="btn btn-text dim" disabled={busy} onClick={() => setApexDialog(null)}>关闭</button>
          </div>
        </div>
      </Dialog>

      <Dialog
        open={!!credDialog}
        title={credDialog?.mode === "edit" ? "编辑 DNS 凭证" : "新建 DNS 凭证"}
        onClose={() => { if (!busy) setCredDialog(null); }}
      >
        <div style={{ maxWidth: 620, display: "flex", flexDirection: "column", gap: 10 }}>
          <div className="form-row" style={{ marginBottom: 0 }}>
            <span className="form-label">DNS 厂商</span>
            <select
              className="input"
              value={credProvider}
              onChange={(e) => { setCredProvider(e.target.value); setCredDns({}); }}
              disabled={busy || credDialog?.mode === "edit"}
            >
              {providerGroups.map((group) => (
                <optgroup key={group} label={group}>
                  {providers.filter((item) => item.group === group).map((item) => (
                    <option key={item.id} value={item.id}>{item.label}</option>
                  ))}
                </optgroup>
              ))}
            </select>
            <span className="form-hint">域名的 DNS 托管在哪家就选哪家；编辑时不能换厂商，换厂商请新建一条。</span>
            {credProviderInfo?.credentialHint && (
              <span className="form-hint" style={{ lineHeight: 1.7 }}>
                {credProviderInfo.credentialHint}
              </span>
            )}
            <span className="form-hint">
              Zone（主域名）不在这里填：申请证书时会自动使用证书的主域名，同一个凭证可以给多个主域名用。
            </span>
          </div>
          <div className="form-row" style={{ marginBottom: 0 }}>
            <span className="form-label">凭证名称</span>
            <input className="input" value={credName} onChange={(e) => setCredName(e.target.value)} placeholder="如：阿里云 生产 / Cloudflare 备用" disabled={busy} />
            <span className="form-hint">只用于面板里区分多条凭证。</span>
          </div>
          <div style={{ display: "flex", gap: 10, flexWrap: "wrap" }}>
            {(credProviderInfo?.fields ?? []).filter((field) => field.key !== "zone").map((field) => (
              <div className="form-row" key={field.key} style={{ flex: 1, minWidth: 220, marginBottom: 0 }}>
                <span className="form-label">{field.label}{field.required ? " *" : ""}</span>
                <input
                  className="input"
                  type={field.secret ? "password" : "text"}
                  value={credDns[field.key] ?? ""}
                  onChange={(e) => setCredDns((prev) => ({ ...prev, [field.key]: e.target.value }))}
                  placeholder={
                    credDialog?.mode === "edit"
                      ? `已保存 ${credentials.find((item) => item.id === credDialog.id)?.maskedDns?.[field.key] ?? "••••"}（留空保留）`
                      : DNS_FIELD_EXAMPLE[field.key] ?? "填写"
                  }
                  autoComplete="off"
                  disabled={busy}
                />
                {field.hint && <span className="form-hint">{field.hint}</span>}
              </div>
            ))}
          </div>
          <div style={{ display: "flex", gap: 10, flexWrap: "wrap" }}>
            <div className="form-row" style={{ flex: 1, minWidth: 220, marginBottom: 0 }}>
              <span className="form-label">EAB Key ID（可选）</span>
              <input className="input" value={credKid} onChange={(e) => setCredKid(e.target.value)} placeholder="CA 控制台生成的 Key ID" autoComplete="off" disabled={busy} />
            </div>
            <div className="form-row" style={{ flex: 1, minWidth: 220, marginBottom: 0 }}>
              <span className="form-label">EAB HMAC Key（可选）</span>
              <input className="input" type="password" value={credHmac} onChange={(e) => setCredHmac(e.target.value)} placeholder="CA 控制台生成的 HMAC Key" autoComplete="new-password" data-1p-ignore="true" data-lpignore="true" disabled={busy} />
            </div>
          </div>
          <div className="form-hint">
            EAB（External Account Binding，外部账户绑定）是 ZeroSSL、Google Trust Services 等 CA
            要求的一对凭据：先在 CA 控制台生成，再填到这里，Key ID 是标识、HMAC Key 是密钥。
            Let's Encrypt 不需要，留空即可。
          </div>
          <div className="form-row" style={{ marginBottom: 0 }}>
            <span className="form-label">面板密码（保存凭证时确认）</span>
            <input className="input" type="password" value={credPassword} onChange={(e) => setCredPassword(e.target.value)} autoComplete="new-password" data-1p-ignore="true" data-lpignore="true" disabled={busy} />
          </div>
          {credError && <div className="form-error">{credError}</div>}
          <div className="dialog-actions">
            <button className="btn btn-text dim" disabled={busy || credTesting} onClick={() => setCredDialog(null)}>取消</button>
            <button className="btn btn-outline" disabled={busy || credTesting} onClick={() => void testCredential()}>
              {credTesting ? "测试中…" : "测试凭证"}
            </button>
            <button className="btn btn-raised" disabled={busy || credTesting} onClick={() => void saveCredential()}>
              {busy ? "保存中…" : "保存凭证"}
            </button>
          </div>
        </div>
      </Dialog>

      <Dialog open={!!deleteCredId} title="删除 DNS 凭证" onClose={() => { if (!busy) setDeleteCredId(null); }}>
        <div style={{ maxWidth: 420, display: "flex", flexDirection: "column", gap: 10 }}>
          <div style={{ fontSize: 13 }}>
            删除后，使用它的证书在下一次签发时会失败；当前已生效的证书不受影响。
          </div>
          <div className="form-row" style={{ marginBottom: 0 }}>
            <span className="form-label">面板密码（确认删除）</span>
            <input className="input" type="password" value={deletePassword} onChange={(e) => setDeletePassword(e.target.value)} autoComplete="new-password" data-1p-ignore="true" data-lpignore="true" disabled={busy} />
          </div>
          {deleteError && <div className="form-error">{deleteError}</div>}
          <div className="dialog-actions">
            <button className="btn btn-text dim" disabled={busy} onClick={() => setDeleteCredId(null)}>取消</button>
            <button className="btn btn-raised" disabled={busy} onClick={() => void deleteCredential()}>
              {busy ? "删除中…" : "确认删除"}
            </button>
          </div>
        </div>
      </Dialog>

      <Dialog
        open={!!issueId}
        title={issueEntry?.status?.state === "error" ? "签发失败" : issueStarted ? "正在签发证书" : "签发证书"}
        onClose={() => { if (!(issueEntry?.status?.state === "issuing")) setIssueId(null); }}
      >
        <div style={{ maxWidth: 560 }}>
          {issueEntry && (
            <>
              <div style={{ padding: "8px 12px", background: "var(--monet-surface-variant)", borderRadius: 4, fontSize: 13, lineHeight: 1.8, marginBottom: 10 }}>
                <div>主域名：<strong>{issueEntry.apex}</strong></div>
                <div>域名：<code>{issueEntry.domains.join("、")}</code></div>
                <div>CA：{allProviders.length ? (cas.find((item) => item.id === issueEntry.ca)?.displayName ?? issueEntry.ca) : issueEntry.ca}{issueEntry.staging ? "（staging）" : ""}</div>
                <div>DNS 凭证：{credentials.find((item) => item.id === issueEntry.credentialId)?.name ?? "未选择"}</div>
              </div>
              {issueStarted || issueEntry.status?.state === "issuing" || issueEntry.status?.state === "error" || issueEntry.status?.state === "active" ? (
                <>
                  <AcmeStageList status={issueEntry.status} issuing={issueEntry.status?.state === "issuing"} />
                  {issueEntry.status?.state === "issuing" && (
                    <div style={{ display: "flex", alignItems: "center", gap: 10, marginTop: 8, fontSize: 13 }}>
                      <span className="spinner small" />
                      <span>正在等待 CA / DNS，页面会自动刷新（通常几十秒到几分钟）。</span>
                    </div>
                  )}
                  {issueEntry.status?.state === "active" && (
                    <div style={{ marginTop: 8, fontSize: 13, color: "var(--monet-primary)" }}>
                      证书已签发并安装{issueEntry.active ? "，已作为该主域名的默认证书" : "（可在列表里设为默认）"}。
                      {issueEntry.notAfter && ` 到期：${formatDateTime(issueEntry.notAfter)}。`}
                    </div>
                  )}
                  {issueEntry.status?.state === "error" && (
                    <div style={{ marginTop: 8, padding: "10px 12px", border: "1px solid var(--monet-error)", borderRadius: 6, fontSize: 13, color: "var(--monet-error)", whiteSpace: "pre-wrap", wordBreak: "break-word" }}>
                      {issueEntry.lastError ?? "签发失败，服务端没有给出原因。"}
                      {acmeErrorHint(issueEntry.lastError ?? "") && (
                        <div style={{ marginTop: 6, color: "var(--monet-on-surface)" }}>{acmeErrorHint(issueEntry.lastError ?? "")}</div>
                      )}
                    </div>
                  )}
                </>
              ) : (
                <div style={{ fontSize: 13, color: "var(--monet-on-surface-variant)" }}>
                  确认后会创建 ACME 订单并在 DNS 写入 <code>_acme-challenge</code> TXT 记录，验证完成后自动删除；失败会保留当前证书。
                </div>
              )}
              {issueStarted && error && !issueEntry.lastError && (
                <div className="form-error" style={{ marginTop: 8 }}>{error}</div>
              )}
              <div className="dialog-actions">
                {!issueStarted && issueEntry.status?.state !== "issuing" && (
                  <button className="btn btn-raised" disabled={busy} onClick={() => void startIssue(issueEntry.id)}>
                    确认并开始签发
                  </button>
                )}
                {issueEntry.status?.state === "error" && (
                  <button
                    className="btn btn-raised"
                    disabled={busy}
                    onClick={() => { setIssueStarted(false); void startIssue(issueEntry.id); }}
                  >
                    重试签发
                  </button>
                )}
                <button
                  className="btn btn-outline"
                  disabled={issueEntry.status?.state === "issuing"}
                  onClick={() => setIssueId(null)}
                >
                  {issueEntry.status?.state === "issuing" ? "签发中…" : "关闭"}
                </button>
              </div>
            </>
          )}
        </div>
      </Dialog>

      <ConfirmDialog
        open={!!confirmActivate}
        title="切换到 staging 测试证书？"
        danger
        busy={busy}
        confirmLabel="仍然切换"
        cancelLabel="取消"
        onCancel={() => setConfirmActivate(null)}
        onConfirm={() => {
          const target = confirmActivate;
          setConfirmActivate(null);
          if (target) {
            void doActivate(target);
          }
        }}
        message={
          <div style={{ lineHeight: 1.7 }}>
            <p>这是 staging 测试证书，浏览器不信任。设为默认后，浏览器会拦截面板，只能改用局域网地址或 SSH 隧道进来再切回去。</p>
            <p>当前已生效的证书不受影响，但切换后这个主域名会改用测试证书。</p>
          </div>
        }
      />

      <ConfirmDialog
        open={!!confirmDeleteCert}
        title="删除这张证书？"
        danger
        busy={busy}
        confirmLabel="删除"
        cancelLabel="取消"
        onCancel={() => setConfirmDeleteCert(null)}
        onConfirm={() => {
          const target = confirmDeleteCert;
          setConfirmDeleteCert(null);
          if (target) {
            void doDelete(target);
          }
        }}
        message={
          <div style={{ lineHeight: 1.7 }}>
            <p>{confirmDeleteCert ? `将删除主域名 ${confirmDeleteCert.apex} 下的这张证书，磁盘文件一起删除。` : ""}</p>
            <p>当前已生效的证书不受影响；如果它是该主域名的默认证书，需要先切换到别的证书才能删除。</p>
          </div>
        }
      />
    </div>
  );
}

/* ---------------- 开发者模式 ---------------- */

/// 后端错误文案 → 面板上的中文；认不出来就原样显示。
function developerError(e: unknown): string {
  if (e instanceof ApiError && e.status === 429) return "尝试次数过多，请稍后再试";
  const raw = errMsg(e);
  if (raw.includes("developer_password_not_set")) return "还没有设置开发者密码";
  if (raw.includes("invalid developer password")) return "开发者密码不正确";
  if (raw.includes("the current developer password does not match")) return "当前开发者密码不正确";
  if (raw.includes("the panel password does not match")) return "面板密码不正确";
  if (raw.includes("must be at least")) return "开发者密码至少 8 位";
  if (raw.includes("must differ from the panel password")) return "开发者密码不能与面板密码相同";
  if (raw.includes("tls_required")) return "需要先启用 HTTPS";
  if (raw.includes("certificate_already_configured")) {
    return "已经配置了真实证书，不能再切回自签名；请先清空 server.yaml 里的证书项";
  }
  if (raw.includes("developer_elevation_required")) return "需要先输入开发者密码";
  return raw;
}

/* ---------------- agent 访问 ---------------- */

/// agent 密码与开发者密码是**两把不同的钥匙**：这一串可以在不给开发者密码的情况下交给
/// 一个 agent，它换到的票只能带动下面勾选的那几类范围，而且必须有人正在提权时才换得到。
const AGENT_SCOPE_LABEL: Record<string, string> = {
  read: "读取面板",
  mc: "Minecraft 服务器",
  "mc-console": "MC 控制台",
  system: "系统性能",
  instances: "创建/删除实例",
  config: "面板配置",
  plugins: "安装插件",
  transcode: "转码队列",
  "transcode-raw": "转码原始文件",
  "chat-read": "读取聊天",
  "chat-write": "发送聊天",
  "chat-search": "执行搜索",
  "chat-probe": "探测模型档位",
};

const AGENT_SCOPE_HINT: Record<string, string> = {
  read: "查看面板实例、任务与设置类页面（MC 服务器详情归「Minecraft 服务器」类）",
  mc: "MC 服务器的读与写：启停、控制台命令、实例/玩家/日志",
  "mc-console": "附着服务器 PTY 控制台，实时读写",
  system: "CPU、内存、磁盘、网络读数",
  instances: "创建、删除、启停其它实例",
  config: "账号、模型、TLS、网络",
  plugins: "装/卸插件与整合包",
  transcode: "队列、预设、启停与日志；不能启用/关闭功能",
  "transcode-raw": "浏览媒体根、原始参数与破坏性文件操作",
  "chat-read": "助手、会话、消息与来源；不含设置和账户",
  "chat-write": "建会话、发消息、编辑/重生成、取消与附件；受输入上限",
  "chat-search": "触发搜索测试/检索；消耗搜索额度",
  "chat-probe": "测试模型思考档位（reasoning-test），可能消耗少量额度；不返回密钥",
};

/// 距离某个 ISO 时间还有多少秒。
function secondsUntil(iso: string): number {
  const at = Date.parse(iso);
  return Number.isFinite(at) ? Math.max(0, Math.floor((at - Date.now()) / 1000)) : 0;
}

/// 「agent 访问」：一把较小的钥匙，加上它发出去的票。
const RescueExternalPanelLazy = lazy(() =>
  import("../rescue/RescueExternalPanel").then((m) => ({ default: m.RescueExternalPanel })),
);

function AgentAccessCard() {
  const [status, setStatus] = useState<AgentPasswordStatus | null>(null);
  const [grants, setGrants] = useState<AgentGrantRow[]>([]);
  const [error, setError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const [password, setPassword] = useState("");
  const [scopes, setScopes] = useState<string[]>(["read"]);
  /// 服务端当前的那一份，用来判断勾选是否还没保存
  const [savedScopes, setSavedScopes] = useState<string[]>([]);
  /// 手上这张一次性票：生成后只显示这一次，刷新即丢
  const [minted, setMinted] = useState<{ text: string; expiresAt: string } | null>(null);
  const [minting, setMinting] = useState(false);
  /// 可选的实例绑定：Linux 上可留空（面板会在每次请求时识别调用者），其它平台建议填
  const [bindTo, setBindTo] = useState("");
  /// 来源开关单独保存：它不属于密码，也不随「保存范围」一起提交
  const [sourceBusy, setSourceBusy] = useState(false);

  const refresh = async () => {
    try {
      const [nextStatus, nextGrants] = await Promise.all([api.agentPassword(), api.agentGrants()]);
      setStatus(nextStatus);
      setGrants(nextGrants.grants);
      // 勾选框要反映**已经存下来的上限**，而不是页面初始的那个 ["read"]：
      // 否则进来看到的是"只勾了读取"，与保存时那次选择不符，改密码时还容易
      // 顺手把上限缩掉。
      setScopes(nextStatus.scopes.length > 0 ? nextStatus.scopes : ["read"]);
      setSavedScopes(nextStatus.scopes);
      setError(null);
    } catch (e) {
      setError(developerError(e));
    }
  };

  useEffect(() => {
    void refresh();
  }, []);

  const toggle = (scope: string) => {
    setScopes((previous) =>
      previous.includes(scope) ? previous.filter((item) => item !== scope) : [...previous, scope],
    );
  };

  const save = async () => {
    if (!password) return setError("请输入 agent 密码");
    if (scopes.length === 0) return setError("至少要勾选一类范围");
    setBusy(true);
    setError(null);
    try {
      setStatus(await api.setAgentPassword(password, scopes));
      setPassword("");
      toast("success", "agent 密码已设置，旧密码发出的票已全部失效");
      await refresh();
    } catch (e) {
      setError(developerError(e));
    } finally {
      setBusy(false);
    }
  };

  /// 只保存范围：不需要重新输入密码。
  const saveScopes = async () => {
    if (scopes.length === 0) return setError("至少要勾选一类范围");
    setBusy(true);
    setError(null);
    try {
      const next = await api.setAgentScopes(scopes);
      setStatus(next);
      toast("success", "范围已保存，旧范围发出的票已作废");
      await refresh();
    } catch (e) {
      setError(developerError(e));
    } finally {
      setBusy(false);
    }
  };

  const clear = async () => {
    setBusy(true);
    setError(null);
    try {
      setStatus(await api.clearAgentPassword());
      toast("success", "agent 密码已清除，它发出的票已全部失效");
      await refresh();
    } catch (e) {
      setError(developerError(e));
    } finally {
      setBusy(false);
    }
  };

  const revoke = async (id: string) => {
    setError(null);
    try {
      await api.revokeAgentGrant(id);
      toast("success", "已掐掉这张票");
      await refresh();
    } catch (e) {
      setError(developerError(e));
    }
  };

  /// 来源开关：默认只认本机。关掉之前前端已经写明后果，点一下直接落盘。
  const toggleLoopback = async (next: boolean) => {
    setSourceBusy(true);
    setError(null);
    try {
      setStatus(await api.setAgentLoopback(next));
      toast("success", next ? "已限制为只允许本机使用票" : "已允许非回环地址使用票");
    } catch (e) {
      setError(developerError(e));
    } finally {
      setSourceBusy(false);
    }
  };

  /// 给 agent 的一段话：地址、用法、范围、期限，和一条它该知道的拒绝规则。
  ///
  /// 地址优先用服务端报的那个（连接器真实端口 + 协议 + 挂载前缀）——操作员
  /// 可能经反代或域名浏览，`location.port` 在 443 下是空的，瞎猜默认端口会把
  /// agent 指到错的门上。服务端没给时才退回浏览器自己的信息。
  const buildPrompt = (token: string, expiresAt: string, granted: string[], instanceId?: string, panel?: string) => {
    const fallback = `${window.location.protocol}//127.0.0.1:${window.location.port || "3080"}`;
    const base = panel ?? fallback;
    const scopeText = granted.map((scope) => AGENT_SCOPE_LABEL[scope] ?? scope).join("、");
    return [
      "你现在获得了一张 HDSL-web 面板的授权票。",
      "",
      `面板：${base}`,
      `用法：${base}/api 请求带上 Authorization: Bearer ${token}`,
      `范围：${scopeText}`,
      ...(instanceId ? [`绑定实例：${instanceId}`] : []),
      `有效期：与开发者提权同生命周期，最晚到 ${new Date(expiresAt).toLocaleString()}`,
      "面板会拒绝停掉/删掉/接管你所在实例的操作（409 self_operation_refused）——那会杀死发请求的进程；",
      "需要动它时让操作员在面板上做，其余按范围正常调用即可。",
    ].join("\n");
  };

  const copyText = async (text: string) => {
    try {
      await navigator.clipboard.writeText(text);
      return true;
    } catch {
      return false;
    }
  };

  /// 签一张票，同时把「给 agent 的那段话」复制到剪贴板。这张票不经过 agent
  /// 密码：操作员自己的提权就是授权。自杀闸按调用者身份收口，未绑定的票
  /// 也停不掉 agent 自己住的实例。
  const mintForAgent = async () => {
    if (scopes.length === 0) return setError("至少要勾选一类范围");
    setMinting(true);
    setError(null);
    try {
      const answer = await api.mintAgentToken({
        label: "手动复制",
        scopes,
        instanceId: bindTo.trim() || undefined,
      });
      const text = buildPrompt(answer.token, answer.expiresAt, answer.scopes, answer.instanceId, answer.panel);
      const copied = await copyText(text);
      setMinted({ text, expiresAt: answer.expiresAt });
      toast(copied ? "success" : "info",
        copied ? "提示词已复制，粘进 agent 的输入框即可" : "已生成，请手动复制下面的文字");
      // 只刷新票列表与状态：不要把刚勾选的范围重置回 agent 密码的上限，
      // 否则操作员想按不同范围再签一张时要重新勾一遍。
      const [nextStatus, nextGrants] = await Promise.all([api.agentPassword(), api.agentGrants()]);
      setStatus(nextStatus);
      setGrants(nextGrants.grants);
      setSavedScopes(nextStatus.scopes);
    } catch (e) {
      setError(developerError(e));
    } finally {
      setMinting(false);
    }
  };

  const copyMinted = async () => {
    if (!minted) return;
    const copied = await copyText(minted.text);
    toast(copied ? "success" : "error", copied ? "已再次复制" : "复制失败：浏览器拒绝了剪贴板访问");
  };

  const rangeChanged =
    scopes.length !== savedScopes.length || scopes.some((scope) => !savedScopes.includes(scope));

  const scopeRow = (scope: string) => (
    <label
      key={scope}
      style={{ display: "grid", gridTemplateColumns: "16px 92px 1fr", alignItems: "center", gap: 8, fontSize: 13 }}
    >
      <input type="checkbox" checked={scopes.includes(scope)} disabled={busy} onChange={() => toggle(scope)} />
      <span>{AGENT_SCOPE_LABEL[scope]}</span>
      <span style={{ fontSize: 12, color: "var(--monet-on-surface-variant)" }}>{AGENT_SCOPE_HINT[scope]}</span>
    </label>
  );

  return (
    <div className="card">
      <div className="comp-row">
        <span className="comp-label">agent 访问</span>
        <span className="comp-value">
          <span className={`tag ${status?.set ? "running" : "plain"}`}>{status?.set ? "已设置" : "未设置"}</span>
          <span style={{ fontSize: 12, color: "var(--monet-on-surface-variant)" }}>
            当前授权 {grants.length} 张
          </span>
        </span>
      </div>
      <p style={{ fontSize: 12, color: "var(--monet-on-surface-variant)", padding: "4px 8px 0", lineHeight: 1.6 }}>
        给 agent 用的<b>较小的那把钥匙</b>：把它交给一个 agent，不必交出开发者密码。它换到的票只能带动下面
        勾选的范围，<b>而且必须有人正在提权</b>——没人提权时它什么都打不开，票也不会活得比这次提权更久。
        把这串密码输进上面的提权框只会得到「密码不正确」。
      </p>

      {status && !status.applicable && (
        <div className="form-error" style={{ margin: "4px 8px 0" }}>
          当前开发者守卫是「只反代」或「关闭」，会话本身就能访问这些接口，agent 密码不会带来任何新能力，
          因此后端会直接拒绝它。需要先把守卫调到「反代 + 实例操作」或「全部 API」。
        </div>
      )}

      <div className="comp-row">
        <span className="comp-label">{status?.set ? "更换 agent 密码" : "agent 密码"}</span>
        <span className="comp-value">
          <input
            className="input"
            style={{ maxWidth: 320 }}
            type="password"
            autoComplete="new-password"
            placeholder="至少 8 位"
            value={password}
            disabled={busy}
            onChange={(e) => setPassword(e.target.value)}
          />
          {status?.set && !password && (
            <span style={{ fontSize: 12, color: "var(--monet-on-surface-variant)" }}>
              更换这串密码会作废它发出的全部票；只想改范围，用下面的「保存范围」
            </span>
          )}
        </span>
      </div>

      <div className="comp-row" style={{ alignItems: "flex-start" }}>
        <span className="comp-label" style={{ paddingTop: 2 }}>它最多能做什么</span>
        <span className="comp-value" style={{ display: "grid", gap: 6, maxWidth: 640 }}>
          {Object.keys(AGENT_SCOPE_LABEL).map(scopeRow)}
          <span style={{ fontSize: 12, color: "var(--monet-on-surface-variant)", lineHeight: 1.6, marginTop: 2 }}>
            这里勾的是<b>上限</b>：调用方可以要得更少，但要不了更多。全部勾上等于把面板交给它——那是你的选择，
            不是默认值。
          </span>
          <div style={{ display: "flex", alignItems: "center", gap: 10, marginTop: 2 }}>
            <button
              className="btn btn-outline ripple-host"
              disabled={busy || !status?.set || scopes.length === 0 || !rangeChanged}
              onClick={() => void saveScopes()}
            >
              {!status?.set ? "先设置密码" : rangeChanged ? "保存范围" : "范围未改动"}
            </button>
            {status?.set && rangeChanged && (
              <span style={{ fontSize: 12, color: "var(--monet-on-surface-variant)" }}>
                勾选改了还没保存——保存后会作废旧范围发出的票
              </span>
            )}
          </div>
        </span>
      </div>

      <div className="comp-row" style={{ alignItems: "flex-start" }}>
        <span className="comp-label" style={{ paddingTop: 2 }}>票的来源</span>
        <span className="comp-value" style={{ display: "grid", gap: 6, maxWidth: 640 }}>
          <label style={{ display: "flex", alignItems: "center", gap: 8, fontSize: 13 }}>
            <input
              type="checkbox"
              checked={status?.loopbackOnly ?? true}
              disabled={!status || sourceBusy}
              onChange={(e) => void toggleLoopback(e.target.checked)}
            />
            <span>只允许本机（回环）使用票</span>
          </label>
          <span style={{ fontSize: 12, color: "var(--monet-on-surface-variant)", lineHeight: 1.6 }}>
            默认打开：agent 和面板在同一台机器上，票从局域网或公网地址进来一律拒绝（403{" "}
            <span className="mono">agent_loopback_only</span>）。关掉之后非回环也能用票；如果配置里同时打开了{" "}
            <span className="mono">agent.remote_needs_session</span>，agent 密码换来的票仍需要一个登录会话。
            反代部署时面板看到的来源恒为 127.0.0.1，这条限制等于不生效——那种部署要在反代上限制来源。
          </span>
        </span>
      </div>

      {error && <div className="form-error" style={{ margin: "0 8px" }}>{error}</div>}

      <div style={{ display: "flex", justifyContent: "flex-end", gap: 8, padding: "10px 8px 6px" }}>
        <button className="btn btn-outline ripple-host" disabled={busy || !status?.set} onClick={() => void clear()}>
          清除 agent 密码
        </button>
        <button
          className="btn btn-raised ripple-host"
          disabled={busy || !password || scopes.length === 0}
          onClick={() => void save()}
        >
          {busy ? "处理中…" : status?.set ? "更换并作废旧票" : "设置 agent 密码"}
        </button>
      </div>

      {/* 把票交给 agent：签一张、复制一段话。不经过 agent 密码，操作员自己的提权就是授权。 */}
      <div className="comp-row" style={{ borderTop: "1px solid var(--monet-outline-variant)", borderBottom: "none", alignItems: "flex-start" }}>
        <span className="comp-label" style={{ paddingTop: 2 }}>把票交给 agent</span>
        <span className="comp-value" style={{ display: "grid", gap: 6, maxWidth: 720 }}>
          <span style={{ fontSize: 12, color: "var(--monet-on-surface-variant)", lineHeight: 1.6 }}>
            按上面勾选的范围签一张票，同时生成一段可直接粘进 agent 输入框的话（面板地址、token、范围、有效期）。
            token 只显示这一次，刷新页面就没了；票与开发者提权同生命周期，也可以提前掐掉。
            自杀闸按调用者身份收口：agent 停不掉自己住的实例，未绑定也可以。
          </span>
          <div style={{ display: "flex", alignItems: "center", gap: 8, flexWrap: "wrap" }}>
            <input
              className="input"
              style={{ maxWidth: 220 }}
              placeholder="绑定实例 id（可选）"
              value={bindTo}
              onChange={(e) => setBindTo(e.target.value)}
            />
            <button
              className="btn btn-raised ripple-host"
              disabled={minting || scopes.length === 0}
              onClick={() => void mintForAgent()}
            >
              {minting ? "生成中…" : "生成票并复制给 agent"}
            </button>
            {minted && (
              <button className="btn btn-outline ripple-host" onClick={() => void copyMinted()}>
                再次复制
              </button>
            )}
            {scopes.length === 0 && (
              <span style={{ fontSize: 12, color: "var(--monet-on-surface-variant)" }}>先勾选至少一类范围</span>
            )}
          </div>
          {minted && (
            <>
              <textarea
                readOnly
                value={minted.text}
                rows={12}
                onFocus={(e) => e.currentTarget.select()}
                style={{
                  width: "100%",
                  fontSize: 12,
                  lineHeight: 1.55,
                  fontFamily: "ui-monospace, SFMono-Regular, Menlo, monospace",
                  resize: "vertical",
                }}
              />
              <span style={{ fontSize: 12, color: "var(--monet-on-surface-variant)" }}>
                这张票到 {new Date(minted.expiresAt).toLocaleString()} 失效。复制失败的话，点一下上面的框全选再复制。
              </span>
            </>
          )}
        </span>
      </div>

      <div className="comp-row" style={{ borderTop: "1px solid var(--monet-outline-variant)", borderBottom: "none" }}>
        <span className="comp-label">当前授权</span>
        <span className="comp-value" style={{ fontSize: 12, color: "var(--monet-on-surface-variant)" }}>
          {grants.length === 0
            ? "还没有 agent 拿着票。票是借出去的权力，随提权一起消失。"
            : `${grants.length} 张票正在使用`}
        </span>
      </div>
      {grants.length > 0 && (
        <div style={{ display: "grid", gap: 4, padding: "0 8px 8px" }}>
          {grants.map((grant) => (
            <div
              key={grant.id}
              style={{ display: "grid", gridTemplateColumns: "160px 1fr auto auto", alignItems: "center", gap: 10, fontSize: 13 }}
            >
              <span style={{ overflow: "hidden", textOverflow: "ellipsis", whiteSpace: "nowrap" }}>{grant.label}</span>
              <span style={{ fontSize: 12, color: "var(--monet-on-surface-variant)" }}>
                {grant.scopes.map((scope) => AGENT_SCOPE_LABEL[scope] ?? scope).join(" · ")}
                {grant.instanceId ? ` · ${grant.instanceId}` : ""}
              </span>
              <span style={{ fontSize: 12, color: "var(--monet-on-surface-variant)", fontVariantNumeric: "tabular-nums" }}>
                剩 {formatRemaining(secondsUntil(grant.expiresAt))}
              </span>
              <button className="btn btn-text danger ripple-host" onClick={() => void revoke(grant.id)}>
                掐掉
              </button>
            </div>
          ))}
        </div>
      )}
    </div>
  );
}

/// 设置页的「开发者模式」：进入需要开发者密码，进去后可以开关 Web Shell、
/// 修改开发者密码、给 agent 发一张有限权力的票。实例终端打开前的二次确认用的是同一个密码。
function DeveloperTab() {
  const [, setSearchParams] = useSearchParams();
  const [status, setStatus] = useState<DeveloperStatus | null>(null);
  const [loadError, setLoadError] = useState<string | null>(null);
  const [formError, setFormError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  /// 开发者守卫的保存中标志：四档按钮共用，避免连点写出两次配置。
  const [guardSaving, setGuardSaving] = useState(false);
  /// 紧急停机的三次确认：1 清单 → 2 短语 → 3 不可逆声明。
  const [estopOpen, setEstopOpen] = useState(false);
  const [estopStage, setEstopStage] = useState<1 | 2 | 3>(1);
  const [estopPreview, setEstopPreview] = useState<EmergencyStopPreview | null>(null);
  const [estopPhrase, setEstopPhrase] = useState("");
  const [estopBusy, setEstopBusy] = useState(false);
  const [estopError, setEstopError] = useState<string | null>(null);

  /// 「强制停止实例创建」：列表 → 风险弹窗 → 重输密码。杀不掉的进程会连 pid 和进程名一起
  /// 回来，操作员可以自己去结束它。
  const [installs, setInstalls] = useState<DeveloperInstall[] | null>(null);
  const [installsBusy, setInstallsBusy] = useState(false);
  const [forceOpen, setForceOpen] = useState(false);
  const [forcePassword, setForcePassword] = useState("");
  const [forceCleanup, setForceCleanup] = useState(true);
  const [forceBusy, setForceBusy] = useState(false);
  const [forceError, setForceError] = useState<string | null>(null);
  const [forceResult, setForceResult] = useState<ForceStopResult | null>(null);

  const loadInstalls = async () => {
    setInstallsBusy(true);
    try {
      setInstalls((await api.developerInstalls()).installs);
    } catch {
      setInstalls([]);
    } finally {
      setInstallsBusy(false);
    }
  };

  const openForceStop = () => {
    setForceResult(null);
    setForceError(null);
    setForcePassword("");
    setForceOpen(true);
    void loadInstalls();
  };

  const runForceStop = async () => {
    if (!forcePassword) return;
    setForceBusy(true);
    setForceError(null);
    try {
      const result = await api.forceStopInstalls(forcePassword, forceCleanup);
      setForceResult(result);
      setForcePassword("");
      setForceCleanup(true);
      void loadInstalls();
      toast("success", `已取消 ${result.cancelled.length} 个任务，杀掉 ${result.killed.length} 个进程`);
    } catch (e) {
      setForceError(developerError(e));
    } finally {
      setForceBusy(false);
    }
  };

  const [unlockPassword, setUnlockPassword] = useState("");
  const [setupAdmin, setSetupAdmin] = useState("");
  const [setupPassword, setSetupPassword] = useState("");
  const [setupConfirm, setSetupConfirm] = useState("");
  const [changeCurrent, setChangeCurrent] = useState("");
  const [changeAdmin, setChangeAdmin] = useState("");
  const [changePassword, setChangePassword] = useState("");
  const [changeConfirm, setChangeConfirm] = useState("");

  const load = async () => {
    setLoadError(null);
    try {
      setStatus(await api.developerStatus());
    } catch (e) {
      setLoadError(isNotImplemented(e) ? "后端尚未支持开发者模式" : developerError(e));
    }
  };

  useEffect(() => {
    void load();
    void loadInstalls();
  }, []);

  const unlock = async () => {
    if (!unlockPassword) return;
    setBusy(true);
    setFormError(null);
    try {
      await api.elevateDeveloper(unlockPassword);
      setUnlockPassword("");
      await load();
    } catch (e) {
      setFormError(developerError(e));
    } finally {
      setBusy(false);
    }
  };

  const setup = async () => {
    setFormError(null);
    if (!setupAdmin) return setFormError("请输入面板密码");
    if (setupPassword.length < 8) return setFormError("开发者密码至少 8 位");
    if (setupPassword !== setupConfirm) return setFormError("两次输入的开发者密码不一致");
    setBusy(true);
    try {
      await api.setDeveloperPassword(setupAdmin, setupPassword, setupConfirm);
      setSetupAdmin("");
      setSetupPassword("");
      setSetupConfirm("");
      toast("success", "开发者密码已设置，请用它进入开发者模式");
      await load();
    } catch (e) {
      setFormError(developerError(e));
    } finally {
      setBusy(false);
    }
  };

  const change = async () => {
    setFormError(null);
    if (!changeCurrent) return setFormError("请输入当前开发者密码");
    if (!changeAdmin) return setFormError("请输入面板密码");
    if (changePassword.length < 8) return setFormError("新开发者密码至少 8 位");
    if (changePassword !== changeConfirm) return setFormError("两次输入的新开发者密码不一致");
    setBusy(true);
    try {
      await api.setDeveloperPassword(changeAdmin, changePassword, changeConfirm, changeCurrent);
      setChangeCurrent("");
      setChangeAdmin("");
      setChangePassword("");
      setChangeConfirm("");
      toast("success", "开发者密码已更新，请用新密码重新进入");
      await load();
    } catch (e) {
      setFormError(developerError(e));
    } finally {
      setBusy(false);
    }
  };

  const toggleWebShell = async () => {
    if (!status) return;
    setBusy(true);
    setFormError(null);
    try {
      const result = await api.setWebShell({ enabled: !status.webShellEnabled });
      toast("success", result.enabled ? "Web Shell 已启用" : "Web Shell 已关闭");
      await load();
    } catch (e) {
      setFormError(developerError(e));
    } finally {
      setBusy(false);
    }
  };

  // 应急 Agent：开发者模式下的最后手段开关，持久化在 <data>/rescue/policy.json。
  const [rescueStatus, setRescueStatus] = useState<RescueStatus | null>(null);
  const [rescueBusy, setRescueBusy] = useState(false);
  useEffect(() => {
    let alive = true;
    rescueApi
      .status()
      .then((s) => {
        if (alive) setRescueStatus(s);
      })
      .catch(() => {});
    return () => {
      alive = false;
    };
  }, []);

  const toggleRescuePolicy = async () => {
    if (!rescueStatus || rescueBusy) return;
    setRescueBusy(true);
    setFormError(null);
    try {
      const next = await rescueApi.setPolicy(!rescueStatus.enabled);
      setRescueStatus(next);
      toast("success", next.enabled ? "应急 Agent 已启用（请到实例列表启动）" : "应急 Agent 已关闭并停止");
    } catch (e) {
      setFormError(developerError(e));
    } finally {
      setRescueBusy(false);
    }
  };

  /// 终端鼠标模式：auto = 交给程序（TUI 的点击/滚动可用），keyboard = 纯键盘，
  /// 鼠标只用于本地框选，程序永远收不到鼠标事件。
  const setMouseMode = async (mode: TerminalMouseMode) => {
    if (!status) return;
    setBusy(true);
    setFormError(null);
    try {
      await api.setWebShell({ mouse_mode: mode });
      toast("success", mode === "keyboard" ? "终端已切到纯键盘模式" : "终端鼠标已交回程序");
      await load();
    } catch (e) {
      setFormError(developerError(e));
    } finally {
      setBusy(false);
    }
  };

  /// 已提权的前提下把这次提权延长到 3 小时后（后端要求当前已提权）。
  const extendElevation = async () => {
    setBusy(true);
    setFormError(null);
    try {
      await api.extendDeveloper();
      toast("success", "提权已延长到 3 小时后");
      await load();
    } catch (e) {
      setFormError(developerError(e));
    } finally {
      setBusy(false);
    }
  };

  /// 主动停止提权：立即失效，不等到期。后端对未提权的会话也幂等放行，
  /// 成功后 status.elevated 翻回 false，本页自动回到输密码的界面。
  const stopElevation = async () => {
    setBusy(true);
    setFormError(null);
    try {
      await api.revokeDeveloper();
      toast("success", "提权已停止");
      await load();
    } catch (e) {
      setFormError(developerError(e));
    } finally {
      setBusy(false);
    }
  };

  const caption = (
    <>
      <div className="section-caption">
        <DeployedCodeIcon size={16} />
        开发者模式
      </div>
      {status?.https === false && (
        <div className="card" style={{ borderColor: "var(--monet-error)" }}>
          <div style={{ display: "flex", alignItems: "center", gap: 8, padding: "10px 12px 0", fontSize: 13 }}>
            <WarningIcon size={16} />
            当前连接是 HTTP 明文
          </div>
          <p style={{ fontSize: 12, color: "var(--monet-on-surface-variant)", padding: "8px 8px 0", lineHeight: 1.6 }}>
            开发者密码和提权仍然可以设置、使用（密码字段由页面加密后再发送），但实例终端（Web Shell）
            和守卫作用域的修改要等 HTTPS 生效。证书管理不再需要开发者密码：先在这里或「证书管理」里
            生成自签 / 上传证书，切到 HTTPS 后其余功能就都齐了。
          </p>
          <div style={{ display: "flex", flexWrap: "wrap", gap: 8, padding: "8px 8px 0" }}>
            <button
              className="btn btn-outline ripple-host"
              onClick={() => setSearchParams({ tab: "tls" }, { replace: true })}
            >
              去 HTTPS 设置
            </button>
          </div>
        </div>
      )}
    </>
  );

  /// 切换开发者守卫的作用域。后端要求已提权，过期时按普通错误提示（页面会
  /// 回到输密码的界面），不做静默重试。
  const saveGuard = async (scope: DeveloperGuardScope) => {
    if (guardSaving || (status?.guardScope ?? "off") === scope) return;
    setGuardSaving(true);
    setFormError(null);
    try {
      await api.setDeveloperGuard(scope);
      toast("success", `开发者守卫：${GUARD_SCOPE_LABEL[scope]}`);
      await load();
    } catch (e) {
      setFormError(developerError(e));
    } finally {
      setGuardSaving(false);
    }
  };

  /// 打开 E-Stop 的三次确认，并先把"会杀掉什么"读回来列清楚。
  const openEstop = async () => {
    setEstopOpen(true);
    setEstopStage(1);
    setEstopPhrase("");
    setEstopError(null);
    setEstopPreview(null);
    try {
      setEstopPreview(await api.estopPreview());
    } catch (e) {
      setEstopError(developerError(e));
    }
  };

  const closeEstop = () => {
    setEstopOpen(false);
    setEstopStage(1);
    setEstopPhrase("");
    setEstopPreview(null);
    setEstopError(null);
  };

  const engageEstop = async () => {
    if (estopBusy) return;
    setEstopBusy(true);
    setEstopError(null);
    try {
      // glm-5.2: 传描述性 reason，否则审计日志里 E-Stop 原因永远为空字符串。
      const result = await api.estopEngage("emergency stop engaged from panel");
      // glm-5.2: 后端可能返回 engaged=false（未真正停机），这时不能当成功，留在对话框里报错。
      if (!result.engaged) {
        setEstopError("服务器未确认停机生效（engaged=false），请重试或联系管理员。");
        return;
      }
      closeEstop();
      if (result.alreadyEngaged) {
        // 已经停机：后端没再杀一遍，也没有 terminals/processes；冷却不会重算。
        toast("info", "已处于紧急停机状态，冷却时间不变");
      } else {
        toast("success", `已停机：关闭终端 ${result.terminals ?? 0} 个、杀掉进程 ${result.processes ?? 0} 个`);
      }
      await load();
    } catch (e) {
      setEstopError(developerError(e));
    } finally {
      setEstopBusy(false);
    }
  };

  const releaseEstop = async () => {
    setEstopBusy(true);
    setEstopError(null);
    try {
      await api.estopRelease();
      toast("success", "紧急停机已解除");
      await load();
    } catch (e) {
      setEstopError(developerError(e));
    } finally {
      setEstopBusy(false);
    }
  };

  if (loadError) {
    return (
      <>
        {caption}
        <div className="card">
          <div style={{ display: "flex", alignItems: "center", gap: 8, padding: 12 }}>
            <ErrorIcon size={16} style={{ color: "var(--monet-error)" }} />
            <span>{loadError}</span>
            <button className="btn btn-outline ripple-host" style={{ marginLeft: "auto" }} onClick={() => void load()}>
              重试
            </button>
          </div>
        </div>
      </>
    );
  }

  if (!status) {
    return (
      <>
        {caption}
        <div className="card">
          <div style={{ display: "flex", alignItems: "center", gap: 10, padding: 12 }}>
            <span className="spinner" />
            <span>正在读取开发者模式状态…</span>
          </div>
        </div>
      </>
    );
  }

  if (!status.devPasswordSet) {
    return (
      <>
        {caption}
        <div className="card">
          <div className="comp-row">
            <span className="comp-label">开发者密码</span>
            <span className="comp-value">尚未设置</span>
          </div>
          <p style={{ fontSize: 12, color: "var(--monet-on-surface-variant)", padding: "4px 8px 0", lineHeight: 1.6 }}>
            开发者密码是打开实例终端（Web Shell）之前的第二道门，和面板密码分开保存。设置时需要面板密码确认；
            之后进入这个页面、打开终端、开关 Web Shell，都要用它验证。
          </p>
          <div className="comp-row">
            <span className="comp-label">面板密码</span>
            <span className="comp-value">
              <input
                className="input"
                type="password"
                autoComplete="current-password"
                value={setupAdmin}
                disabled={busy}
                onChange={(e) => setSetupAdmin(e.target.value)}
              />
            </span>
          </div>
          <div className="comp-row">
            <span className="comp-label">新开发者密码</span>
            <span className="comp-value">
              <input
                className="input"
                type="password"
                autoComplete="new-password"
                placeholder="至少 8 位"
                value={setupPassword}
                disabled={busy}
                onChange={(e) => setSetupPassword(e.target.value)}
              />
            </span>
          </div>
          <div className="comp-row">
            <span className="comp-label">确认开发者密码</span>
            <span className="comp-value">
              <input
                className="input"
                type="password"
                autoComplete="new-password"
                value={setupConfirm}
                disabled={busy}
                onChange={(e) => setSetupConfirm(e.target.value)}
              />
            </span>
          </div>
          {formError && <div className="form-error">{formError}</div>}
          <div style={{ display: "flex", paddingTop: 6 }}>
            <button className="btn btn-raised ripple-host" style={{ marginLeft: "auto" }} disabled={busy} onClick={() => void setup()}>
              {busy ? "保存中…" : "设置开发者密码"}
            </button>
          </div>
        </div>
      </>
    );
  }

  if (!status.elevated) {
    return (
      <>
        {caption}
        <div className="card">
          <p style={{ fontSize: 12, color: "var(--monet-on-surface-variant)", padding: "4px 8px 0", lineHeight: 1.6 }}>
            这个页面需要一个开发者密码才能进入——它和打开实例终端时用的是同一个密码。验证后 30 分钟内有效，
            期间不需要重复输入。
          </p>
          <div className="comp-row">
            <span className="comp-label">开发者密码</span>
            <span className="comp-value">
              <input
                className="input"
                type="password"
                autoComplete="off"
                autoFocus
                value={unlockPassword}
                disabled={busy}
                onChange={(e) => setUnlockPassword(e.target.value)}
                onKeyDown={(e) => {
                  if (e.key === "Enter") void unlock();
                }}
              />
            </span>
          </div>
          {formError && <div className="form-error">{formError}</div>}
          <div style={{ display: "flex", paddingTop: 6 }}>
            <button className="btn btn-raised ripple-host" style={{ marginLeft: "auto" }} disabled={busy || !unlockPassword} onClick={() => void unlock()}>
              {busy ? "验证中…" : "进入开发者模式"}
            </button>
          </div>
        </div>
      </>
    );
  }

  return (
    <>
      {caption}
      <div className="card">
        <div className="comp-row">
          <span className="comp-label">提权状态</span>
          <span className="comp-value" style={{ fontSize: 12, color: "var(--monet-on-surface-variant)" }}>
            {status.expiresAt ? expiryText(status.expiresAt) : "已提权（有效期未知）"}
          </span>
        </div>
        <p style={{ fontSize: 12, color: "var(--monet-on-surface-variant)", padding: "4px 8px 0", lineHeight: 1.6 }}>
          提权默认 30 分钟滑动续期（每次使用自动顺延）。需要长时间操作时可以延长到 3 小时后
          （每张票限延长一次，重新验证密码可再来），用完建议立即停止——停止后再开终端、
          改这里任何设置都会重新要求开发者密码。
        </p>
        {formError && <div className="form-error">{formError}</div>}
        <div style={{ display: "flex", gap: 8, paddingTop: 8, flexWrap: "wrap" }}>
          <button className="btn btn-outline ripple-host" disabled={busy} onClick={() => void extendElevation()}>
            延长到 3 小时
          </button>
          <button className="btn btn-text danger ripple-host" disabled={busy} onClick={() => void stopElevation()}>
            停止提权
          </button>
        </div>
      </div>

      <div className="card">
        <div className="comp-row">
          <span className="comp-label">实例终端（Web Shell）</span>
          <span className="comp-value">
            <span className={`tag ${status.webShellEnabled ? "running" : "plain"}`}>
              {status.webShellEnabled ? "已启用" : "已关闭"}
            </span>
            <button
              className={`switch ${status.webShellEnabled ? "on" : ""}`}
              role="switch"
              aria-checked={status.webShellEnabled}
              aria-label="启用 Web Shell"
              title={status.https ? undefined : "Web Shell 只在 HTTPS 下可用"}
              style={{ border: 0, padding: 0, marginLeft: "auto" }}
              disabled={busy || !status.https}
              onClick={() => void toggleWebShell()}
            />
          </span>
        </div>
        <p style={{ fontSize: 12, color: "var(--monet-on-surface-variant)", padding: "4px 8px 0", lineHeight: 1.6 }}>
          关闭后，实例列表上的终端按钮会隐藏，直接调用终端接口也会被拒绝；已经在运行的终端不受影响，
          可以从它自己的窗口里停止。这个开关保存进 <span className="mono">server.yaml</span> 的
          <span className="mono"> web_shell.enabled</span>，重启后仍然有效。
        </p>
        <div className="comp-row">
          <span className="comp-label">终端鼠标</span>
          <span className="comp-value">
            <select
              className="input"
              value={status.webShellMouseMode ?? "auto"}
              disabled={busy}
              onChange={(e) => void setMouseMode(e.target.value as TerminalMouseMode)}
            >
              <option value="auto">自动（交给程序）</option>
              <option value="keyboard">纯键盘（不发给程序）</option>
            </select>
          </span>
        </div>
        <p style={{ fontSize: 12, color: "var(--monet-on-surface-variant)", padding: "4px 8px 0", lineHeight: 1.6 }}>
          「自动」下程序一开鼠标上报（TUI 的点击/滚动）就接管鼠标，要框选复制得先在终端窗口上切「选择」。
          「纯键盘」是兜底：鼠标事件一律不发给程序，拖动永远用于本地框选，终端窗口上的模式按钮会锁住。
          代价是程序自己的鼠标功能（菜单点选、滚轮翻页）失效。保存进
          <span className="mono"> server.yaml</span> 的
          <span className="mono"> web_shell.mouse_mode</span>。
        </p>
      </div>

      <div className="card" style={{ borderColor: "rgba(217, 119, 6, 0.5)" }}>
        <div className="comp-row">
          <span className="comp-label">应急 Agent</span>
          <span className="comp-value">
            <span className={`tag ${rescueStatus?.running ? "running" : "plain"}`}>
              {rescueStatus?.enabled ? (rescueStatus.running ? "运行中" : "已启用 · 未启动") : "已关闭"}
            </span>
            <button
              className={`switch ${rescueStatus?.enabled ? "on" : ""}`}
              role="switch"
              aria-checked={rescueStatus?.enabled ?? false}
              aria-label="启用应急 Agent"
              style={{ border: 0, padding: 0, marginLeft: "auto" }}
              disabled={rescueBusy || !rescueStatus}
              onClick={() => void toggleRescuePolicy()}
            />
          </span>
        </div>
        <p style={{ fontSize: 12, color: "#b45309", padding: "4px 8px 0", lineHeight: 1.6, fontWeight: 500 }}>
          面板最后手段，不可以经常日常使用。权限过大，请确认你明白自己在做什么。
        </p>
        <p style={{ fontSize: 12, color: "var(--monet-on-surface-variant)", padding: "4px 8px 0", lineHeight: 1.6 }}>
          打开后，「实例 → 品牌实例」页签行会出现一个「应急 Agent」（面板原生，半独立，全局只有一个实例，
          入口只在品牌实例页，不占主导航），需要手动启动才能使用。
          它能查面板日志、读写工作区、执行命令、修复实例与目录属主；面板进程与运行中的 jar 受硬保护不可杀，
          但你仍需对每一次批准负责。关闭开关会立即停止它。保存进
          <span className="mono"> &lt;data&gt;/rescue/policy.json</span>。
        </p>
      </div>

      {/* Rescue 外部回环调用通道管理：直接放在开发者模式的应急 Agent 卡下方，不用去 Rescue 设置里找 */}
      <div className="card">
        <div className="comp-row">
          <span className="comp-label">Rescue 外部调用通道（无头 / 外部 Agent）</span>
          <span className="comp-value">
            <span className="tag plain">仅回环 127.0.0.1</span>
          </span>
        </div>
        <p style={{ fontSize: 12, color: "var(--monet-on-surface-variant)", padding: "4px 8px 8px", lineHeight: 1.6 }}>
          供本机品牌 Agent、子代理通过 <span className="mono">/api/rescue-ext/*</span> 以独立 token 调用应急 Agent（默认推荐 <b>diagnose 环境检查档</b>，仅开放只读诊断工具；也可提交 <b>propose 提案</b>走下方人工审批）。与人类会话 Cookie、面板其它 scope 票据完全隔离，可用红色按钮一键吊销全部外部 token 并终止任务。
        </p>
        <div style={{ padding: "0 4px 8px" }} className="rw-root">
          <Suspense fallback={<div style={{ padding: 8, fontSize: 12 }}>正在加载外部接入管理…</div>}>
            <RescueExternalPanelLazy />
          </Suspense>
        </div>
      </div>

      <div className="card">
        <div className="comp-row">
          <span className="comp-label">开发者守卫</span>
          <span className="comp-value">
            <span className={`tag ${(status.guardScope ?? "off") === "off" ? "plain" : "running"}`}>
              {GUARD_SCOPE_LABEL[status.guardScope ?? "off"]}
            </span>
          </span>
        </div>
        <p style={{ fontSize: 12, color: "var(--monet-on-surface-variant)", padding: "4px 8px 0", lineHeight: 1.6 }}>
          守卫决定"开发者密码还管到哪"：终端本来要，守卫再往后扩。<b>它只挡新进门</b>——已经开着的实例网页、
          正在跑的 agent 都不受影响，重新进入才要密码。要立刻掐断一切，用下面的紧急停机。
        </p>
        <div style={{ display: "flex", flexWrap: "wrap", gap: 8, paddingTop: 8 }}>
          {(["off", "proxy", "instance", "all"] as DeveloperGuardScope[]).map((scope) => (
            <button
              key={scope}
              className={`btn ${status.guardScope === scope ? "btn-raised" : "btn-outline"} ripple-host`}
              title={status.https ? undefined : "守卫作用域只能在 HTTPS 下修改"}
              disabled={busy || guardSaving || !status.https}
              onClick={() => void saveGuard(scope)}
            >
              {GUARD_SCOPE_LABEL[scope]}
            </button>
          ))}
        </div>
        <p style={{ fontSize: 12, color: "var(--monet-on-surface-variant)", padding: "6px 8px 0", lineHeight: 1.6 }}>
          <span className="mono">只反代</span>：实例网页（/i/&lt;id&gt;/ 与它的 WebSocket）要密码；{" "}
          <span className="mono">反代 + 实例操作</span>：再加启动/停止/删除/装包/改设置（读还开放）；{" "}
          <span className="mono">全部 API</span>：除登录、健康检查与开发者页外都要密码。
          脚本或巡检 agent 可以先 <span className="mono">POST /api/developer/elevate</span> 拿到 token，再用{" "}
          <span className="mono">Authorization: Bearer &lt;token&gt;</span> 调接口——token 与浏览器提权同寿命，
          改密码或注销即失效，别写进脚本文件。
        </p>
      </div>

      <AgentAccessCard />

      <div className="card" style={{ borderColor: "var(--monet-error)" }}>
        <div className="comp-row">
          <span className="comp-label">紧急停机（E-Stop）</span>
          <span className="comp-value">
            <span className={`tag ${status.estop?.engaged ? "failed" : "plain"}`}>
              {status.estop?.engaged ? "已停机" : "正常"}
            </span>
          </span>
        </div>
        {status.estop?.engaged ? (
          <p style={{ fontSize: 12, color: "var(--monet-on-surface-variant)", padding: "4px 8px 0", lineHeight: 1.6 }}>
            停机中：实例网页、终端与实例启动全部冻结。冷却剩余{" "}
            <b>{formatRemaining(status.estop.remainingSeconds)}</b>，
            到点后才能解除；重启面板进程或容器也会清空（这是唯一的物理恢复方式）。
            被杀掉的实例不会自动重启。
          </p>
        ) : (
          <p style={{ fontSize: 12, color: "var(--monet-on-surface-variant)", padding: "4px 8px 0", lineHeight: 1.6 }}>
            一键冻结：立刻断开所有终端、强杀所有实例的整棵进程树、实例网页断流，之后 1 小时内谁都解除不了。
            面板里正在跑的巡检/修复 agent 也会被一起杀掉——按下之前会列出清单。
          </p>
        )}
        <div style={{ display: "flex", flexWrap: "wrap", gap: 8, paddingTop: 8 }}>
          <button
            className="btn btn-text danger ripple-host"
            disabled={busy || status.estop?.engaged}
            onClick={() => void openEstop()}
          >
            紧急停机
          </button>
          <button
            className="btn btn-outline ripple-host"
            disabled={busy || !status.estop?.engaged || (status.estop.remainingSeconds ?? 0) > 0}
            title={
              status.estop?.engaged && (status.estop.remainingSeconds ?? 0) > 0
                ? `冷却中，还剩 ${formatRemaining(status.estop.remainingSeconds)}`
                : undefined
            }
            onClick={() => void releaseEstop()}
          >
            {status.estop?.engaged && (status.estop.remainingSeconds ?? 0) > 0
              ? `冷却中 ${formatRemaining(status.estop.remainingSeconds)}`
              : "解除停机"}
          </button>
        </div>
        {estopError && <div className="form-error">{estopError}</div>}
      </div>

      <div className="card">
        <div className="comp-row">
          <span className="comp-label">强制停止实例创建</span>
          <span className="comp-value" style={{ display: "flex", gap: 8, alignItems: "center" }}>
            <button className="btn btn-text dim" disabled={installsBusy} onClick={() => void loadInstalls()}>
              刷新
            </button>
            <button className="btn btn-text danger" onClick={openForceStop}>
              强制停止…
            </button>
          </span>
        </div>
        {installs === null ? (
          <div className="comp-row">
            <span className="comp-value">
              <span className="spinner" /> 正在读取…
            </span>
          </div>
        ) : installs.length === 0 ? (
          <div className="comp-row">
            <span
              className="comp-value"
              style={{ fontSize: 12, color: "var(--monet-on-surface-variant)" }}
            >
              此刻没有正在创建的实例。
            </span>
          </div>
        ) : (
          installs.map((row) => (
            <div className="comp-row" key={row.id}>
              <span className="comp-value mono" style={{ fontSize: 12, wordBreak: "break-all" }}>
                {row.instanceId ?? "（全局）"} · {row.state}
                {row.message ? ` · ${row.message}` : ""}
              </span>
            </div>
          ))
        )}
        <div className="comp-row" style={{ borderBottom: "none" }}>
          <span
            className="comp-value"
            style={{ fontSize: 12, color: "var(--monet-on-surface-variant)" }}
          >
            用在「取消无效、面板看起来卡住了」的时候：它会杀掉安装进程（uv / pip / npm）。
            杀不掉的不假装成功 —— 会列出 pid 和进程名，由你手动结束。
          </span>
        </div>
      </div>

      <Dialog
        open={forceOpen}
        title="强制停止实例创建"
        onClose={() => {
          if (!forceBusy) {
            setForceOpen(false);
            setForceResult(null);
          }
        }}
      >
        <div style={{ maxWidth: 560, lineHeight: 1.7 }}>
          {forceResult ? (
            <>
              <p>已经做了这些：</p>
              <ul style={{ paddingLeft: 18, margin: "6px 0" }}>
                <li>取消任务 {forceResult.cancelled.length} 个；</li>
                <li>
                  杀掉进程 {forceResult.killed.length} 个
                  {forceResult.killed.length > 0 ? `（${forceResult.killed.join("、")}）` : ""}；
                </li>
                <li>清理半成品目录 {forceResult.cleaned.length} 个。</li>
              </ul>
              {forceResult.survivors.length > 0 && (
                <>
                  <p style={{ fontWeight: 600, color: "var(--monet-error)" }}>
                    还有 {forceResult.survivors.length} 个进程杀不掉，请手动结束：
                  </p>
                  {forceResult.survivors.map((row) => (
                    <div
                      key={row.pid}
                      className="mono"
                      style={{ fontSize: 12, wordBreak: "break-all" }}
                    >
                      · pid {row.pid}（{row.name}）{row.command ? ` ${row.command}` : ""}
                    </div>
                  ))}
                  <p style={{ fontSize: 12, color: "var(--monet-on-surface-variant)" }}>
                    Windows：任务管理器 → 详细信息 → 找到这个 pid → 结束任务。 Linux：
                    <span className="mono">kill -9 {forceResult.survivors[0].pid}</span>
                  </p>
                </>
              )}
            </>
          ) : (
            <>
              <p>按下之后立刻发生：</p>
              <ul style={{ paddingLeft: 18, margin: "6px 0" }}>
                <li>正在进行的安装任务被取消，安装进程被强制杀死，不等优雅退出；</li>
                <li>该实例的 release 目录可能不完整，需要重新安装；</li>
                <li>共享的 <span className="mono">cache/uv</span> 不动，重装能省掉大部分下载。</li>
              </ul>
              <p style={{ fontSize: 12, color: "var(--monet-on-surface-variant)" }}>
                需要重新输入开发者密码：提权是 30 分钟的滑动窗口，而这件动作不可逆。
              </p>
              <label className="field">
                <span>开发者密码</span>
                <input
                  type="password"
                  value={forcePassword}
                  autoComplete="current-password"
                  onChange={(e) => setForcePassword(e.target.value)}
                />
              </label>
              <label style={{ display: "flex", gap: 8, alignItems: "center", margin: "8px 0" }}>
                <input
                  type="checkbox"
                  checked={forceCleanup}
                  onChange={(e) => setForceCleanup(e.target.checked)}
                />
                <span style={{ fontSize: 13 }}>顺便清理没有装完的 release 目录</span>
              </label>
            </>
          )}
          {forceError && <div className="form-error">{forceError}</div>}
          <div className="dialog-actions">
            {forceResult ? (
              <button
                className="btn btn-text"
                onClick={() => {
                  setForceOpen(false);
                  setForceResult(null);
                }}
              >
                关闭
              </button>
            ) : (
              <>
                <button
                  className="btn btn-text dim"
                  disabled={forceBusy}
                  onClick={() => setForceOpen(false)}
                >
                  取消
                </button>
                <button
                  className="btn btn-text danger"
                  disabled={forceBusy || !forcePassword}
                  onClick={() => void runForceStop()}
                >
                  {forceBusy ? "正在停止…" : "确认强制停止"}
                </button>
              </>
            )}
          </div>
        </div>
      </Dialog>

      <Dialog
        open={estopOpen}
        title={
          estopStage === 1 ? "紧急停机：这次会杀掉这些" : estopStage === 2 ? "确认短语" : "最后一步：这件事不可逆"
        }
        onClose={() => {
          if (!estopBusy) closeEstop();
        }}
      >
        {estopStage === 1 && (
          <div style={{ maxWidth: 520, lineHeight: 1.7 }}>
            <p>按下之后立刻发生：</p>
            <ul style={{ paddingLeft: 18, margin: "6px 0" }}>
              <li>所有终端断开（Windows 的桌面终端窗口除外，需要人工关闭）；</li>
              <li>所有实例的进程树被强制杀死，不等待优雅退出，会话尾部可能丢几行；</li>
              <li>实例网页与实例启动冻结 1 小时，冷却期内没人能解除。</li>
            </ul>
            <p style={{ fontWeight: 600 }}>
              面板里正在跑的巡检/修复 agent（包括正在改面板自己那个）也会被杀掉。
            </p>
            {estopPreview ? (
              <div style={{ fontSize: 12, color: "var(--monet-on-surface-variant)" }}>
                <div style={{ paddingTop: 4 }}>
                  实例 {estopPreview.instances.length} 个 / 进程 {estopPreview.processCount} 个：
                </div>
                {estopPreview.instances.map((row) => (
                  <div key={`${row.brand}:${row.id}`} className="mono">
                    · {row.id}（{row.state}，{row.pids} 个进程）
                  </div>
                ))}
                <div style={{ paddingTop: 4 }}>
                  终端 {estopPreview.terminalCount} 个：
                </div>
                {estopPreview.terminals.map((row) => (
                  <div key={`${row.brand}:${row.instance}`} className="mono">
                    · {row.brand} / {row.instance}
                    {row.running ? "" : "（已结束）"}
                  </div>
                ))}
                {estopPreview.instances.length === 0 && estopPreview.terminalCount === 0 && (
                  <div>此刻没有正在运行的实例或终端。</div>
                )}
              </div>
            ) : (
              <div style={{ fontSize: 12 }}>
                <span className="spinner" /> 正在读取清单…
              </div>
            )}
            <div className="dialog-actions">
              <button className="btn btn-text dim" disabled={estopBusy} onClick={() => closeEstop()}>
                取消
              </button>
              <button className="btn btn-text danger" disabled={!estopPreview} onClick={() => setEstopStage(2)}>
                继续
              </button>
            </div>
          </div>
        )}
        {estopStage === 2 && (
          <div style={{ maxWidth: 440, lineHeight: 1.7 }}>
            <p>
              请输入 <span className="mono">紧急停机</span> 四个字继续：
            </p>
            <input
              className="input"
              value={estopPhrase}
              disabled={estopBusy}
              onChange={(e) => setEstopPhrase(e.target.value)}
              placeholder="紧急停机"
            />
            <div className="dialog-actions">
              <button className="btn btn-text dim" disabled={estopBusy} onClick={() => setEstopStage(1)}>
                返回
              </button>
              <button
                className="btn btn-text danger"
                disabled={estopPhrase.trim() !== "紧急停机"}
                onClick={() => setEstopStage(3)}
              >
                继续
              </button>
            </div>
          </div>
        )}
        {estopStage === 3 && (
          <div style={{ maxWidth: 480, lineHeight: 1.7 }}>
            <p>
              <b>1 小时内不能解除</b>，开发者密码也不行。想立刻恢复只能重启面板进程或容器——那会清空停机状态，
              也会打断里面所有会话。
            </p>
            <p>被杀掉的实例不会自动重启；解除后需要你自己重新启动它们。</p>
            {estopError && <div className="form-error">{estopError}</div>}
            <div className="dialog-actions">
              <button className="btn btn-text dim" disabled={estopBusy} onClick={() => setEstopStage(2)}>
                返回
              </button>
              <button className="btn btn-text danger" disabled={estopBusy} onClick={() => void engageEstop()}>
                {estopBusy ? "停机中…" : "我明白，停机"}
              </button>
            </div>
          </div>
        )}
      </Dialog>

      <div className="card">
        <div className="comp-row">
          <span className="comp-label">修改开发者密码</span>
          <span className="comp-value" style={{ fontSize: 12, color: "var(--monet-on-surface-variant)" }}>
            需要当前开发者密码 + 面板密码
          </span>
        </div>
        <div className="comp-row">
          <span className="comp-label">当前开发者密码</span>
          <span className="comp-value">
            <input
              className="input"
              type="password"
              autoComplete="off"
              value={changeCurrent}
              disabled={busy}
              onChange={(e) => setChangeCurrent(e.target.value)}
            />
          </span>
        </div>
        <div className="comp-row">
          <span className="comp-label">面板密码</span>
          <span className="comp-value">
            <input
              className="input"
              type="password"
              autoComplete="current-password"
              value={changeAdmin}
              disabled={busy}
              onChange={(e) => setChangeAdmin(e.target.value)}
            />
          </span>
        </div>
        <div className="comp-row">
          <span className="comp-label">新开发者密码</span>
          <span className="comp-value">
            <input
              className="input"
              type="password"
              autoComplete="new-password"
              placeholder="至少 8 位"
              value={changePassword}
              disabled={busy}
              onChange={(e) => setChangePassword(e.target.value)}
            />
          </span>
        </div>
        <div className="comp-row">
          <span className="comp-label">确认新密码</span>
          <span className="comp-value">
            <input
              className="input"
              type="password"
              autoComplete="new-password"
              value={changeConfirm}
              disabled={busy}
              onChange={(e) => setChangeConfirm(e.target.value)}
            />
          </span>
        </div>
        {formError && <div className="form-error">{formError}</div>}
        <p style={{ fontSize: 12, color: "var(--monet-on-surface-variant)", padding: "4px 8px 0", lineHeight: 1.6 }}>
          改完会立即吊销所有已提权的会话（包括当前这个），需要重新验证一次。
        </p>
        <div style={{ display: "flex", paddingTop: 6 }}>
          <button className="btn btn-raised ripple-host" style={{ marginLeft: "auto" }} disabled={busy} onClick={() => void change()}>
            {busy ? "保存中…" : "更新开发者密码"}
          </button>
        </div>
      </div>
    </>
  );
}

/* ---------------- 环境体检 ---------------- */

/// 把提权到期时间格式化成一行可读的话（渲染时刻的近似，不做实时倒计时）。
function expiryText(iso: string): string {
  const expiry = new Date(iso);
  if (Number.isNaN(expiry.getTime())) {
    return iso;
  }
  const minutes = Math.max(0, Math.round((expiry.getTime() - Date.now()) / 60000));
  const hh = expiry.getHours().toString().padStart(2, "0");
  const mm = expiry.getMinutes().toString().padStart(2, "0");
  return `有效期至 ${hh}:${mm}（约 ${minutes} 分钟后到期）`;
}

function statusOf(status: string): "ok" | "warn" | "fail" | "other" {
  const s = (status ?? "").toLowerCase();
  if (s === "ok") return "ok";
  if (s === "fail") return "fail";
  if (s === "warn") return "warn";
  return "other";
}

function DoctorRow({ check }: { check: DoctorCheck }) {
  const st = statusOf(check.status);
  return (
    <div className="tlli" style={{ cursor: "default", padding: "8px 12px" }}>
      <span className="tlli-graphic" style={{ width: 24 }}>
        {st === "ok" ? (
          <CheckIcon size={18} style={{ color: "var(--fixed-channel-release)" }} />
        ) : st === "fail" ? (
          <ErrorIcon size={18} style={{ color: "var(--monet-error)" }} />
        ) : (
          <WarningIcon size={18} style={{ color: "var(--monet-tertiary)" }} />
        )}
      </span>
      <span className="tlli-text">
        <span className="tlli-title">
          {check.name}
          <span className={`tag ${st === "ok" ? "running" : st === "fail" ? "failed" : "warn"}`}>
            {st === "ok" ? "正常" : st === "fail" ? "失败" : st === "warn" ? "警告" : check.status}
          </span>
        </span>
        {check.detail && <span className="tlli-subtitle">{check.detail}</span>}
      </span>
    </div>
  );
}

/** 自举：面板能自己补的组件，缺什么、从哪来、放哪儿。
 *
 * 平常是一行；一个可用组件都没有时默认展开——那种机器上用户不看见就走不下去。
 * 安装永远是显式点击，进页面只读不写。 */
function BootstrapCard() {
  const [data, setData] = useState<BootstrapReport | null>(null);
  const [expanded, setExpanded] = useState(false);
  const [autoExpanded, setAutoExpanded] = useState(false);
  const [busy, setBusy] = useState<string | null>(null);
  const [taskMsg, setTaskMsg] = useState("");
  const [taskFraction, setTaskFraction] = useState<number | null>(null);
  const [error, setError] = useState<string | null>(null);

  const load = async () => {
    try {
      setData(await api.bootstrap());
      setError(null);
    } catch (e) {
      setError(isNotImplemented(e) ? "后端尚未支持自举接口" : errMsg(e));
    }
  };

  /// A bootstrap task can outlive this card (tab switch, page reload). Reattach
/// to the running one instead of showing "nothing is installing" and letting a
/// second click start another download.
  const resumeRunning = async () => {
    try {
      const list = await api.tasks();
      const running = list.find((t) => t.kind.startsWith("bootstrap-")
        && (t.state === "running" || t.state === "waiting_approval"));
      if (running) {
        setBusy(running.id);
        setTaskMsg(running.message ?? "");
        setTaskFraction(typeof running.fraction === "number" && running.fraction >= 0
          ? running.fraction : null);
      }
    } catch {
      // The report still renders; a later mount can try again.
    }
  };

  useEffect(() => {
    void load();
    void resumeRunning();
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);

  useEffect(() => {
    if (!data || autoExpanded) return;
    const usable = data.bundles.filter((b) => b.state !== "missing").length;
    if (usable === 0) {
      setExpanded(true);
      setAutoExpanded(true);
    }
  }, [data, autoExpanded]);

  useEffect(() => {
    if (!busy) return;
    const timer = setInterval(async () => {
      try {
        const list = await api.tasks();
        const t = list.find((x) => x.id === busy);
        if (!t) return;
        setTaskMsg(t.message ?? "");
        setTaskFraction(typeof t.fraction === "number" && t.fraction >= 0 ? t.fraction : null);
        if (t.state === "done" || t.state === "failed") {
          setBusy(null);
          setTaskMsg("");
          setTaskFraction(null);
          toast(t.state === "done" ? "success" : "error",
            t.message === "cancelled" ? "已取消" : (t.message ?? t.state));
          void load();
        }
      } catch {
        // 任务列表拉不到就下一轮再试，不打断安装。
      }
    }, 1000);
    return () => clearInterval(timer);
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [busy]);

  const install = async (bundle: string) => {
    setBusy(bundle);
    setTaskMsg("正在提交…");
    setTaskFraction(null);
    try {
      const r = await withElevation(() => api.bootstrapInstall(bundle));
      setBusy(r.taskId);
    } catch (e) {
      setBusy(null);
      setTaskFraction(null);
      toast("error", `启动安装失败：${errMsg(e)}`);
    }
  };

  const switchPortable = async (portable: "zig" | "gcc") => {
    setBusy("preference");
    try {
      const next = await withElevation(() => api.bootstrapPreference(portable));
      setData(next);
      toast("success", portable === "gcc" ? "默认便携工具链已切换为完整 GCC" : "默认便携工具链已切换为 Zig");
    } catch (e) {
      toast("error", `切换失败：${errMsg(e)}`);
    } finally {
      setBusy(null);
    }
  };

  const bundles = data?.bundles ?? [];
  const missing = bundles.filter((b) => b.state === "missing"
      && b.id !== "toolchain-portable" && b.id !== "toolchain-gcc");
  const summary = data == null
    ? "读取中…"
    : missing.length === 0
      ? "无需干预 · 宿主已提供所需组件，未下载任何文件"
      : `缺 ${missing.length} 项：${missing.map((b) => b.label).join("、")}`;
  const dotColor = (state: string) =>
    state === "ready"
      ? "#2e7d32"
      : state === "missing"
        ? "#ed6c02"
        : "var(--monet-on-surface-variant)";
  const stateLabel = (state: string) =>
    state === "ready" ? "就绪" : state === "missing" ? "缺失" : "不适用";

  return (
    <>
      <div className="section-caption">
        <DownloadIcon size={16} />
        自举
        <span style={{ marginLeft: "auto", display: "flex", alignItems: "center", gap: 8 }}>
          {data && (
            <span style={{ fontSize: 12, color: "var(--monet-on-surface-variant)" }}>
              目录：{data.catalog} · Python 策略：{data.pythonPolicy}
            </span>
          )}
          <button className="btn btn-outline ripple-host" onClick={() => void load()}>
            <RefreshIcon size={15} />
            刷新
          </button>
        </span>
      </div>
      <div className="card" style={{ padding: 0 }}>
        {error && !data ? (
          <div className="empty-state">
            <span style={{ fontSize: 20 }}>无法读取自举状态</span>
            <span className="empty-sub">{error}</span>
          </div>
        ) : (
          <>
            <div
              onClick={() => setExpanded((v) => !v)}
              style={{
                display: "flex",
                alignItems: "center",
                gap: 10,
                padding: "12px 16px",
                cursor: "pointer",
              }}
            >
              <span style={{ width: 8, height: 8, borderRadius: 4, background: dotColor(missing.length ? "missing" : "ready") }} />
              <b>{summary}</b>
              <span style={{ marginLeft: "auto", fontSize: 12, color: "var(--monet-on-surface-variant)" }}>
                {expanded ? "收起 ▾" : "展开 ▸"}
              </span>
            </div>
            {expanded &&
              bundles.map((b) => (
                <div
                  key={b.id}
                  style={{
                    display: "flex",
                    gap: 12,
                    padding: "12px 16px",
                    alignItems: "flex-start",
                    borderTop: "1px solid var(--monet-outline-variant)",
                  }}
                >
                  <span style={{ width: 8, height: 8, borderRadius: 4, marginTop: 7, background: dotColor(b.state) }} />
                  <span style={{ flex: 1, minWidth: 0, display: "flex", flexDirection: "column", gap: 3 }}>
                    <span style={{ display: "flex", alignItems: "center", gap: 8 }}>
                      <b>{b.label}</b>
                      <span className="tlli-subtitle">
                        {(b.id === "toolchain-portable" || b.id === "toolchain-gcc") && b.state === "missing"
                          ? "可选" : stateLabel(b.state)}
                      </span>
                      {b.id === "toolchain-gcc" && b.state === "ready" && (
                        <button
                          className="btn btn-outline ripple-host"
                          style={{ marginLeft: "auto" }}
                          disabled={busy != null}
                          onClick={() => void switchPortable(data?.portablePreference === "gcc" ? "zig" : "gcc")}
                        >
                          默认便携：{data?.portablePreference === "gcc" ? "GCC（切回 Zig）" : "Zig（切换为 GCC）"}
                        </button>
                      )}
                      {b.canInstall && (
                        <button
                          className="btn btn-outline ripple-host"
                          style={{ marginLeft: "auto" }}
                          disabled={busy != null}
                          onClick={() => void install(b.id)}
                        >
                          <DownloadIcon size={14} />
                          安装
                        </button>
                      )}
                    </span>
                    <span className="tlli-subtitle">{b.detail}</span>
                    <span className="tlli-subtitle">为什么：{b.why}</span>
                    {b.source && <span className="tlli-subtitle">来源：{b.source}</span>}
                    {b.sha256 && <span className="tlli-subtitle">SHA-256：{b.sha256}</span>}
                    {b.destination && <span className="tlli-subtitle">位置：{b.destination}</span>}
                  </span>
                </div>
              ))}
            {busy && (
              <div style={{ display: "flex", flexDirection: "column", gap: 6,
                            padding: "10px 16px", borderTop: "1px solid var(--monet-outline-variant)" }}>
                <div style={{ display: "flex", alignItems: "center", gap: 8 }}>
                  <span className="spinner" />
                  <span className="tlli-subtitle">{taskMsg || "正在安装…"}</span>
                  <button className="btn btn-text danger" style={{ marginLeft: "auto" }}
                          onClick={() => void api.cancelTask(busy)
                            .then(() => toast("info", "已请求取消，正在停止下载…"))
                            .catch((e) => toast("error", errMsg(e)))}>
                    取消
                  </button>
                </div>
                <ProgressBar fraction={taskFraction} />
              </div>
            )}
          </>
        )}
      </div>
      <div style={{ height: 16 }} />
    </>
  );
}

function RuntimeTab() {
  const [report, setReport] = useState<DoctorReport | null>(null);
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState<string | null>(null);

  const load = async () => {
    setLoading(true);
    setError(null);
    try {
      const r = await api.doctor();
      setReport(r);
    } catch (e) {
      setError(isNotImplemented(e) ? "后端尚未支持体检" : errMsg(e));
    } finally {
      setLoading(false);
    }
  };

  useEffect(() => {
    void load();
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);

  const checks = report?.checks ?? [];
  const failCount = checks.filter((c) => statusOf(c.status) === "fail").length;
  const warnCount = checks.filter((c) => statusOf(c.status) === "warn").length;

  return (
    <>
      <BootstrapCard />
      <div className="section-caption">
        <CheckCircleIcon size={16} />
        环境检查
        <span style={{ marginLeft: "auto", display: "flex", alignItems: "center", gap: 8 }}>
          {report && (
            <span style={{ fontSize: 12, color: "var(--monet-on-surface-variant)" }}>
              检查于 {formatDateTime(report.generatedAt)} ·{" "}
              {failCount > 0 ? `${failCount} 项失败` : warnCount > 0 ? `${warnCount} 项警告` : "全部正常"}
            </span>
          )}
          <button className="btn btn-raised ripple-host" disabled={loading} onClick={() => void load()}>
            <RefreshIcon size={15} />
            {loading ? "检查中…" : "重新检查"}
          </button>
        </span>
      </div>
      <div className="card" style={{ padding: 0 }}>
        {loading && !report ? (
          <div style={{ display: "flex", alignItems: "center", justifyContent: "center", gap: 10, padding: 32 }}>
            <span className="spinner" />
            <span>正在运行体检…</span>
          </div>
        ) : error && !report ? (
          <div className="empty-state">
            <span style={{ fontSize: 20 }}>无法运行体检</span>
            <span className="empty-sub">{error}</span>
            <button className="btn btn-outline ripple-host" onClick={() => void load()}>
              重试
            </button>
          </div>
        ) : (
          <div className="list-body scroll-hover">
            {checks.map((c) => (
              <DoctorRow key={c.id} check={c} />
            ))}
            {checks.length === 0 && <div style={{ padding: 16, textAlign: "center" }}>没有检查项</div>}
          </div>
        )}
      </div>
    </>
  );
}

/* ---------------- 关于 ---------------- */

/** 本项目的仓库与上游（关于页里给的是可点的链接）。 */
const REPO_URL = "https://github.com/nas200-timmy/HDSL-WEB";
const REPO_SLUG = "nas200-timmy/HDSL-WEB";
const UPSTREAM_URL = "https://github.com/MCXCC303/HDSL";
const UPSTREAM_NAME = "HDSL（Hello DeepSeek! Launcher）";

/** 关于：讲清楚「这个项目是什么」——面板自己、仓库、许可证、上游与它实际用的技术栈。
 *  桌面版那份关于页讲的是 HMCL 与 HDSL 桌面版（版权、作者、HMCL 的 GPL 链接），
 *  照搬过来等于把别的项目的数据当自己的，所以这里不沿用旧文案。 */
function AboutTab() {
  const [health, setHealth] = useState<Health | null>(null);

  useEffect(() => {
    api
      .health()
      .then(setHealth)
      .catch(() => undefined);
  }, []);

  const link = (href: string, text: string) => (
    <a href={href} target="_blank" rel="noreferrer">
      {text}
    </a>
  );

  // 正式版版本串是 `x.y.z`；非 tag 构建会带 `+g<sha>`，拆出来单独显示，
  // 免得用户拿一个带提交号的串去对比发布 tag。
  const commit = health?.version.match(/\+g([0-9a-f]{7,40})/)?.[1];

  return (
    <>
      <div className="section-caption">
        <InfoIcon size={16} />
        {I18N["about"]}
      </div>
      <div className="card">
        <div className="comp-row">
          <span className="comp-label">{I18N["about.project"]}</span>
          <span className="comp-value">HDSL-web</span>
        </div>
        <div className="comp-row">
          <span className="comp-label">{I18N["about.version"]}</span>
          <span className="comp-value mono">
            {health ? `v${health.version}` : "—"}
            {commit && (
              <span style={{ color: "var(--monet-on-surface-variant)" }}>
                {" · "}
                构建 {commit}
              </span>
            )}
          </span>
        </div>
        <div className="comp-row">
          <span className="comp-label">{I18N["about.java"]}</span>
          <span className="comp-value">{health?.java ? `Java ${health.java}` : "—"}</span>
        </div>
        <div className="comp-row">
          <span className="comp-label">面板实例</span>
          <span className="comp-value mono" style={{ fontSize: 12 }}>
            {health?.instance || "—"}
            <span style={{ color: "var(--monet-on-surface-variant)", marginLeft: 8, fontSize: 11 }}>
              同机多面板时用它区分会话
            </span>
          </span>
        </div>
        <div className="comp-row">
          <span className="comp-label">说明</span>
          <span className="comp-value" style={{ fontSize: 12, color: "var(--monet-on-surface-variant)" }}>
            {I18N["about.project.description"]}
          </span>
        </div>
        <div className="comp-row">
          <span className="comp-label">{I18N["about.repo"]}</span>
          <span className="comp-value mono" style={{ fontSize: 12 }}>
            {link(REPO_URL, REPO_SLUG)}
          </span>
        </div>
        <div className="comp-row">
          <span className="comp-label">{I18N["about.license"]}</span>
          <span className="comp-value" style={{ fontSize: 12 }}>
            {I18N["about.license.statement"]}
          </span>
        </div>
        <div className="comp-row">
          <span className="comp-label">{I18N["about.copyright"]}</span>
          <span className="comp-value" style={{ fontSize: 12 }}>
            {I18N["about.copyright.web.statement"]}
          </span>
        </div>
        <div className="comp-row">
          <span className="comp-label">{I18N["about.upstream"]}</span>
          <span className="comp-value" style={{ fontSize: 12 }}>
            {link(UPSTREAM_URL, UPSTREAM_NAME)}
            <span style={{ color: "var(--monet-on-surface-variant)" }}>
              {" · "}
              {I18N["about.upstream.statement"]}
            </span>
          </span>
        </div>
        <div className="comp-row">
          <span className="comp-label">{I18N["about.thirdparty"]}</span>
          <span className="comp-value" style={{ fontSize: 12, color: "var(--monet-on-surface-variant)" }}>
            {I18N["about.thirdparty.statement"]}
          </span>
        </div>
        <div className="comp-row">
          <span className="comp-label">{I18N["about.stack"]}</span>
          <span className="comp-value" style={{ fontSize: 12, color: "var(--monet-on-surface-variant)" }}>
            {I18N["about.stack.statement"]}
          </span>
        </div>
        <div className="comp-row">
          <span className="comp-label">{I18N["about.privacy"]}</span>
          <span className="comp-value" style={{ fontSize: 12, color: "var(--monet-on-surface-variant)" }}>
            {I18N["about.privacy.statement"]}
          </span>
        </div>
        <div className="comp-row">
          <span className="comp-label">{I18N["about.feedback"]}</span>
          <span className="comp-value mono" style={{ fontSize: 12 }}>
            {link(`${REPO_URL}/issues`, `${REPO_SLUG}/issues`)}
          </span>
        </div>
      </div>
      <LegalCard />
      <McAboutCard />
    </>
  );
}
