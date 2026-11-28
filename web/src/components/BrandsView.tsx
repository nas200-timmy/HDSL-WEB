// ---------------------------------------------------------------------------
// Brand layer inside the instances page (docs/brands.md §实例模型): tab row,
// versions card (brand-shared builds), and the instances card with the create
// row. ZCode swaps the versions card for the release build panel.
// ---------------------------------------------------------------------------

import { useCallback, useEffect, useMemo, useState } from "react";
import { api } from "../api";
import { Icon } from "../icons";
import { brandToRef, running, useStore } from "../store";
import type {
  BrandCapability,
  BrandInstallStatus,
  BrandInstance,
  BrandVersions,
  BrandVersionEntry,
} from "../types";
import { ConfirmDialog, Dialog, Hint, MoreButton, ProgressBar, Spinner, Tag, useToast } from "../ui";
import { StateBadge, RenameDialog, BRAND_TITLES } from "../pages/InstancesPage";
import { TerminalButton } from "./TerminalOverlay";

export default function BrandsView({
  brands,
  active,
  capabilities,
  tui,
  onTab,
}: {
  brands: string[];
  active: string;
  capabilities: BrandCapability[];
  tui: boolean;
  onTab: (brand: string) => void;
}) {
  const store = useStore();
  const brand = active || brands[0] || "";
  const instances = store.externalInstances.filter((instance) => instance.brand === brand);
  const counts = useMemo(() => {
    const map = new Map<string, number>();
    for (const instance of store.externalInstances) {
      map.set(instance.brand, (map.get(instance.brand) ?? 0) + 1);
    }
    return map;
  }, [store.externalInstances]);
  const capability = capabilities.find((cap) => cap.id === brand);

  return (
    <div>
      <div className="card" style={{ display: "flex", gap: 4, overflowX: "auto" }}>
        {brands.map((id) => {
          const cap = capabilities.find((entry) => entry.id === id);
          return (
            <button
              key={id}
              className={`btn-tool${id === brand ? " primary" : ""}`}
              style={id === brand ? { color: "var(--monet-primary)", fontWeight: 600 } : undefined}
              onClick={() => onTab(id)}
              title={cap && !cap.installable ? cap.reason : undefined}
            >
              {BRAND_TITLES[id] ?? id}
              {counts.get(id) ? <Tag>{counts.get(id)}</Tag> : null}
              {cap && !cap.installable && <Icon name="WARNING" size={16} />}
            </button>
          );
        })}
      </div>
      {!tui && <Hint kind="warning">第三方工具为实验性接入：面板负责安装、启动与反代，其功能与安全归各自官方/社区。</Hint>}
      {capability && !capability.installable && <Hint kind="error">{capability.reason}</Hint>}
      {brand === "zcode" ? (
        <ZcodeBuildCard />
      ) : (
        <VersionsCard brand={brand} installable={capability?.installable !== false} />
      )}
      <InstancesCard brand={brand} tui={tui} instances={instances} />
    </div>
  );
}

// ---------------------------------------------------------------- versions --

function VersionsCard({ brand, installable }: { brand: string; installable: boolean }) {
  const toast = useToast();
  const [data, setData] = useState<BrandVersions | null>(null);
  const [expanded, setExpanded] = useState(false);
  const [install, setInstall] = useState<BrandInstallStatus | null>(null);
  const [refreshing, setRefreshing] = useState(false);

  const load = useCallback(
    (refresh = false) => {
      api<BrandVersions>(`/api/brands/${brand}/versions${refresh ? "?refresh=1" : ""}`)
        .then(setData)
        .catch((error) => toast(error instanceof Error ? error.message : String(error), true));
      api<BrandInstallStatus>(`/api/brands/${brand}/install`)
        .then(setInstall)
        .catch(() => {});
    },
    [brand, toast],
  );

  useEffect(() => {
    setData(null);
    load();
    const timer = setInterval(() => {
      api<BrandInstallStatus>(`/api/brands/${brand}/install`).then((status) => {
        setInstall(status);
        if (!status.running && install?.running) load();
      }).catch(() => {});
    }, 2000);
    return () => clearInterval(timer);
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [brand, load]);

  const versions = data?.versions ?? [];
  const installed = useMemo(() => {
    if (data?.installed) return new Set(data.installed);
    return new Set(versions.filter((entry) => entry.installed).map((entry) => entry.version));
  }, [data, versions]);
  const installedList = versions.filter((entry) => installed.has(entry.version));

  return (
    <div className="card">
      <div className="comp-row">
        <div className="comp-text">
          <div className="comp-label">版本</div>
          <div className="comp-sub">
            {installedList.length > 0
              ? installedList.map((entry) => entry.version).join("、")
              : "尚未安装版本构建"}{" "}
            · 版本构建按品牌共享
          </div>
        </div>
        <button className="icon-btn" onClick={() => setExpanded((open) => !open)}>
          <Icon name={expanded ? "KEYBOARD_ARROW_UP" : "KEYBOARD_ARROW_DOWN"} size={20} />
        </button>
      </div>
      {expanded && (
        <>
          {data && data.supported === false && <Hint kind="error">{data.reason ?? "此平台不支持该品牌"}</Hint>}
          <div className="list-body" style={{ maxHeight: 220 }}>
            {data == null && <div style={{ padding: 12 }}><Spinner /></div>}
            {versions.map((entry) => (
              <VersionRow
                key={entry.version}
                entry={entry}
                installed={installed.has(entry.version)}
                disabled={!installable || Boolean(install?.running)}
                onInstall={(v) => installVersion(brand, v, load, toast)}
              />
            ))}
            {data != null && versions.length === 0 && <div className="empty-state">没有可用版本</div>}
          </div>
          <div className="toolbar">
            <button
              className="btn-tool"
              disabled={refreshing}
              onClick={() => {
                setRefreshing(true);
                load(true);
                setTimeout(() => setRefreshing(false), 1000);
              }}
            >
              <Icon name="REFRESH" size={18} /> {refreshing ? "刷新中…" : "刷新"}
            </button>
            {catalogNote(data) && <span className="comp-sub">{catalogNote(data)}</span>}
          </div>
          {install?.running && (
            <div style={{ padding: "4px 8px" }}>
              <div className="comp-sub">{install.message ?? "安装中…"} {install.stage && `· ${install.stage}`}</div>
              <ProgressBar fraction={install.fraction} />
            </div>
          )}
          {install?.error && <div className="form-error">{install.error}</div>}
        </>
      )}
    </div>
  );
}

function catalogNote(data: BrandVersions | null): string | null {
  const catalog = data?.catalog;
  if (!catalog) return null;
  const source = typeof catalog.source === "string" ? catalog.source : "";
  if (source === "cache") return "磁盘缓存";
  if (source === "remote") return "远端目录";
  return null;
}

function VersionRow({
  entry,
  installed,
  disabled,
  onInstall,
}: {
  entry: BrandVersionEntry;
  installed: boolean;
  disabled: boolean;
  onInstall: (version: string) => void;
}) {
  return (
    <div className="list-row">
      <div className="row-text">
        <div className="row-title">{entry.version}</div>
        {entry.label && <div className="row-sub">{entry.label}</div>}
      </div>
      {entry.recommended && <Tag>推荐</Tag>}
      {installed ? <Tag>已装</Tag> : <Tag warn>未装</Tag>}
      {!installed && (
        <button className="btn-border" disabled={disabled} onClick={() => onInstall(entry.version)}>
          安装
        </button>
      )}
    </div>
  );
}

async function installVersion(
  brand: string,
  version: string,
  reload: () => void,
  toast: (text: string, error?: boolean) => void,
) {
  try {
    await api(`/api/brands/${brand}/install`, { body: { version } });
    toast("安装已开始");
    setTimeout(reload, 500);
  } catch (error) {
    toast(error instanceof Error ? error.message : String(error), true);
  }
}

// ---------------------------------------------------------------- instances --

function InstancesCard({ brand, tui, instances }: { brand: string; tui: boolean; instances: BrandInstance[] }) {
  const store = useStore();
  const toast = useToast();
  const [name, setName] = useState("");
  const [version, setVersion] = useState("");
  const [versions, setVersions] = useState<BrandVersionEntry[]>([]);
  const [installedSet, setInstalledSet] = useState<Set<string>>(new Set());
  const [busy, setBusy] = useState(false);
  const [deleting, setDeleting] = useState<BrandInstance | null>(null);
  const [renaming, setRenaming] = useState<BrandInstance | null>(null);
  const [logs, setLogs] = useState<{ title: string; text: string } | null>(null);
  const [plugins, setPlugins] = useState<BrandInstance | null>(null);
  const [info, setInfo] = useState<BrandInstance | null>(null);

  const base = brand === "zcode" ? "/api/zcode" : `/api/brands/${brand}`;

  const loadVersions = useCallback(() => {
    if (brand === "zcode") {
      api<{ releases: { version: string; current?: boolean }[] }>("/api/zcode/releases")
        .then((body) => {
          const list = (body.releases ?? []).map((release) => ({ version: release.version, installed: true }));
          setVersions(list);
          setInstalledSet(new Set(list.map((entry) => entry.version)));
          if (!version && list.length > 0) setVersion(list[0].version);
        })
        .catch(() => {});
    } else {
      api<BrandVersions>(`/api/brands/${brand}/versions`)
        .then((body) => {
          const list = body.versions ?? [];
          setVersions(list);
          const installed = new Set(
            body.installed ?? list.filter((entry) => entry.installed).map((entry) => entry.version),
          );
          setInstalledSet(installed);
          const firstInstalled = list.find((entry) => installed.has(entry.version));
          if (!version) setVersion(firstInstalled?.version ?? list[0]?.version ?? "");
        })
        .catch(() => {});
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [brand]);

  useEffect(loadVersions, [loadVersions]);

  useEffect(() => {
    if (instances.length === 0 && !name) setName(BRAND_TITLES[brand] ?? brand);
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [brand, instances.length]);

  const create = async () => {
    if (!name.trim() || !version) return;
    setBusy(true);
    try {
      await api(base + "/instances", { body: { name: name.trim(), version } });
      toast("实例已创建");
      setName("");
      void store.refreshExternal();
    } catch (error) {
      toast(error instanceof Error ? error.message : String(error), true);
    } finally {
      setBusy(false);
    }
  };

  const act = async (instance: BrandInstance, action: "launch" | "stop") => {
    const ref = brandToRef(instance);
    const error = action === "launch" ? await store.launch(ref) : await store.stop(ref);
    if (error) toast(error, true);
    setTimeout(() => void store.refreshExternal(), 300);
  };

  const patch = async (instance: BrandInstance, body: Record<string, unknown>) => {
    try {
      await api(`${base}/instances/${encodeURIComponent(instance.id)}`, { method: "PATCH", body });
      void store.refreshExternal();
    } catch (error) {
      toast(error instanceof Error ? error.message : String(error), true);
    }
  };

  const openLogs = async (instance: BrandInstance) => {
    try {
      const body = await api<{ lines: string[] }>(
        `${base}/instances/${encodeURIComponent(instance.id)}/logs`,
      );
      setLogs({ title: `${instance.name} 日志`, text: (body.lines ?? []).join("\n") });
    } catch (error) {
      toast(error instanceof Error ? error.message : String(error), true);
    }
  };

  return (
    <div className="card" style={{ flex: 1, minHeight: 0 }}>
      <div className="comp-row" style={{ borderBottom: "1px solid var(--monet-surface-variant)" }}>
        <input className="input" placeholder="实例名称" value={name} onChange={(e) => setName(e.target.value)} style={{ maxWidth: 220 }} />
        <select className="input" value={version} onChange={(e) => setVersion(e.target.value)} style={{ maxWidth: 200 }}>
          {versions.map((entry) => (
            <option key={entry.version} value={entry.version}>
              {entry.version}{installedSet.has(entry.version) ? "（已装）" : "（未装）"}
            </option>
          ))}
          {versions.length === 0 && <option value="">无可用版本</option>}
        </select>
        <button className="btn-raised" disabled={busy || !name.trim() || !version} onClick={() => void create()}>
          创建
        </button>
      </div>
      <div className="list-body">
        {instances.length === 0 && <div className="empty-state">该品牌还没有实例</div>}
        {instances.map((instance) => {
          const ref = brandToRef(instance);
          const selected =
            store.current?.family === ref.family && store.current.id === instance.id &&
            (ref.family === "zcode" || store.current.brand === instance.brand);
          const isRunning = running(instance.state);
          return (
            <div className="list-row" key={instance.id}>
              <button className={`radio${selected ? " checked" : ""}`} title="设为当前实例" onClick={() => store.selectCurrent(ref)} />
              <div className="row-text">
                <div className="row-title">
                  {instance.name} {instance.terminalOpen ? <Tag>终端中</Tag> : null}
                </div>
                <div className="row-sub">
                  {instance.id} · {instance.version}
                  {instance.lastPort ? ` · 端口 ${instance.lastPort}` : ""}
                </div>
                {instance.error && <div className="form-error">{instance.error}</div>}
              </div>
              <StateBadge state={instance.state} error={instance.error} />
              {!tui && instance.url && (
                <button className="icon-btn primary" title="打开网页" onClick={() => window.open(instance.url, "_blank")}>
                  <Icon name="OPEN_IN_NEW" size={20} />
                </button>
              )}
              {(tui || instance.webEnabled !== false) && <TerminalButton ref_={ref} compact />}
              {!tui && (
                <button className="icon-btn primary" title={isRunning ? "停止" : "启动"} onClick={() => void act(instance, isRunning ? "stop" : "launch")}>
                  <Icon name={isRunning ? "CANCEL" : "ROCKET_LAUNCH"} size={20} />
                </button>
              )}
              <MoreButton
                items={[
                  { label: "信息", icon: "INFO", onClick: () => setInfo(instance) },
                  { label: "重命名", icon: "EDIT", onClick: () => setRenaming(instance) },
                  { label: "插件", icon: "EXTENSION", onClick: () => setPlugins(instance) },
                  { label: "日志", icon: "SCRIPT", onClick: () => void openLogs(instance) },
                  {
                    label: "删除", icon: "DELETE_FOREVER", danger: true,
                    onClick: () => setDeleting(instance),
                  },
                ]}
              />
            </div>
          );
        })}
      </div>
      {deleting && (
        <ConfirmDialog
          title="删除实例"
          message={`删除实例「${deleting.name}」（${deleting.id}）？`}
          confirmLabel="删除"
          danger
          onClose={() => setDeleting(null)}
          onConfirm={async () => {
            await api(`${base}/instances/${encodeURIComponent(deleting.id)}`, { method: "DELETE" });
            toast("已删除");
            void store.refreshExternal();
          }}
        />
      )}
      {renaming && (
        <RenameDialog
          current={renaming.name}
          onClose={() => setRenaming(null)}
          onRename={async (name) => {
            await patch(renaming, { name });
            toast("已重命名");
            setRenaming(null);
          }}
        />
      )}
      {plugins && <PluginsDialog instance={plugins} base={base} onClose={() => setPlugins(null)} />}
      {info && (
        <Dialog title={`${info.name} · 信息`} onClose={() => setInfo(null)} actions={[{ label: "关闭", onClick: () => setInfo(null) }]}>
          <InfoRow label="ID" value={info.id} />
          <InfoRow label="品牌" value={BRAND_TITLES[info.brand] ?? info.brand} />
          <InfoRow label="版本" value={info.version} />
          {info.lastPort != null && <InfoRow label="端口" value={String(info.lastPort)} />}
          {info.createdAt && <InfoRow label="创建时间" value={new Date(info.createdAt).toLocaleString()} />}
          {info.baseUrl && <InfoRow label="端点" value={info.baseUrl} />}
          {info.nodeRuntime && <InfoRow label="Node" value={info.nodeRuntime} />}
        </Dialog>
      )}
      {logs && (
        <Dialog title={logs.title} onClose={() => setLogs(null)} actions={[{ label: "关闭", onClick: () => setLogs(null) }]} width={720}>
          <pre className="mono" style={{ whiteSpace: "pre-wrap", maxHeight: 400, overflowY: "auto" }}>
            {logs.text || "（空）"}
          </pre>
        </Dialog>
      )}
    </div>
  );
}

function InfoRow({ label, value }: { label: string; value: string }) {
  return (
    <div className="comp-row">
      <div className="comp-sub" style={{ width: 80, flex: "none" }}>{label}</div>
      <div className="comp-value mono">{value}</div>
    </div>
  );
}

function PluginsDialog({ instance, base, onClose }: { instance: BrandInstance; base: string; onClose: () => void }) {
  const [supported, setSupported] = useState<boolean | null>(null);
  useEffect(() => {
    api<{ supported: boolean; plugins: unknown[] }>(
      `${base}/instances/${encodeURIComponent(instance.id)}/plugins`,
    )
      .then((body) => setSupported(body.supported))
      .catch(() => setSupported(false));
  }, [base, instance.id]);
  return (
    <Dialog title="插件" onClose={onClose} actions={[{ label: "关闭", onClick: onClose }]}>
      {supported == null ? (
        <Spinner />
      ) : (
        <div className="hint info">
          该品牌暂不支持插件；每实例的插件通道已在界面与后端预留。
        </div>
      )}
    </Dialog>
  );
}

// ------------------------------------------------------------------- zcode --

function ZcodeBuildCard() {
  const toast = useToast();
  const [dist, setDist] = useState<{ present: boolean; version: string | null; path?: string } | null>(null);
  const [releases, setReleases] = useState<{ version: string; builtAt?: string; current?: boolean }[]>([]);
  const [build, setBuild] = useState<BrandInstallStatus | null>(null);
  const [expanded, setExpanded] = useState(false);

  const load = useCallback(() => {
    api<{ present: boolean; version: string | null; path?: string }>("/api/zcode/dist")
      .then(setDist)
      .catch((error) => toast(error instanceof Error ? error.message : String(error), true));
    api<{ releases: { version: string; builtAt?: string; current?: boolean }[] }>("/api/zcode/releases")
      .then((body) => setReleases(body.releases ?? []))
      .catch(() => {});
    api<BrandInstallStatus>("/api/zcode/build").then(setBuild).catch(() => {});
  }, [toast]);

  useEffect(() => {
    load();
    const timer = setInterval(load, 3000);
    return () => clearInterval(timer);
  }, [load]);

  return (
    <div className="card">
      <div className="comp-row">
        <div className="comp-text">
          <div className="comp-label">发行包</div>
          <div className="comp-sub">
            {dist?.present ? `当前：${dist.version ?? "未知版本"}` : "尚未构建发行包"}
          </div>
        </div>
        <button
          className="btn-border"
          disabled={Boolean(build?.running)}
          onClick={() => {
            api("/api/zcode/build", { body: {} })
              .then(() => toast("构建已开始"))
              .catch((error) => toast(error instanceof Error ? error.message : String(error), true));
            setTimeout(load, 500);
          }}
        >
          构建发行包
        </button>
        <button className="icon-btn" onClick={() => setExpanded((open) => !open)}>
          <Icon name={expanded ? "KEYBOARD_ARROW_UP" : "KEYBOARD_ARROW_DOWN"} size={20} />
        </button>
      </div>
      {build?.running && (
        <div style={{ padding: "4px 8px" }}>
          <div className="comp-sub">{build.message ?? "构建中…"}</div>
          <ProgressBar fraction={build.fraction} />
        </div>
      )}
      {build?.error && <div className="form-error">{build.error}</div>}
      {expanded && (
        <div className="list-body" style={{ maxHeight: 200 }}>
          {releases.map((release) => (
            <div className="list-row" key={release.version}>
              <div className="row-text">
                <div className="row-title">{release.version}</div>
                {release.builtAt && <div className="row-sub">{new Date(release.builtAt).toLocaleString()}</div>}
              </div>
              {release.current && <Tag>当前</Tag>}
            </div>
          ))}
          {releases.length === 0 && <div className="empty-state">没有发行构建</div>}
        </div>
      )}
    </div>
  );
}
