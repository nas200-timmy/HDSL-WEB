import { useEffect, useMemo, useState } from "react";
import { Link, useNavigate, useParams } from "react-router-dom";
import { brandsApi } from "../api";
import type { BrandCapability, BrandInstance, TerminalOpenResult } from "../api/types";
import type { BrandInstallStatus, BrandVersions } from "../api/brands";
import { useAsync, useInterval } from "../lib/hooks";
import { useEvents } from "../state/events";
import { useToast } from "../state/toast";
import { errorMessage } from "../lib/http";
import { formatDateTime, timeAgo } from "../lib/format";
import {
  Badge, Button, Card, EmptyState, Field, IconButton, Modal, PageHeader, Progress, Spinner, StateBadge, Tabs,
} from "../components/ui";
import { Icon } from "../components/Icon";
import { TerminalDialog } from "../components/TerminalDialog";

export function BrandsPage() {
  const { brand: routeBrand } = useParams();
  const navigate = useNavigate();
  const toast = useToast();
  const { on } = useEvents();
  const [terminalTarget, setTerminalTarget] = useState<{ instance: BrandInstance; brand: string; mode?: string } | null>(null);
  const [logsTarget, setLogsTarget] = useState<{ brand: string; instance: BrandInstance } | null>(null);
  const [kernels, setKernels] = useState<{ brand: string; instance: BrandInstance; list: { id: string; label: string; available: boolean; detail?: string }[] } | null>(null);
  const [installVersion, setInstallVersion] = useState("");
  const [newName, setNewName] = useState("");
  const [newVersion, setNewVersion] = useState("");
  const [busy, setBusy] = useState<string | null>(null);
  const [showInstallLog, setShowInstallLog] = useState(false);

  const capabilities = useAsync(() => brandsApi.capabilities(), []);
  const brands = capabilities.data?.brands ?? [];
  const selected = useMemo(() => {
    if (routeBrand && brands.some((item) => item.id === routeBrand)) return routeBrand;
    return brands.find((item) => item.installable)?.id ?? brands[0]?.id ?? "";
  }, [routeBrand, brands]);
  const capability = brands.find((item) => item.id === selected);

  useEffect(() => {
    if (selected && routeBrand !== selected) navigate(`/brands/${encodeURIComponent(selected)}`, { replace: true });
  }, [selected, routeBrand, navigate]);

  const versions = useAsync<BrandVersions>(
    () => (selected ? brandsApi.versions(selected) : Promise.resolve({})),
    [selected],
  );
  const installed = useAsync(
    () => (selected ? brandsApi.listInstances(selected).then((r) => r.instances) : Promise.resolve([])),
    [selected],
  );
  const installStatus = useAsync<BrandInstallStatus>(
    () => (selected ? brandsApi.installStatus(selected) : Promise.resolve({ state: "none" })),
    [selected],
  );

  useInterval(() => {
    if (!selected) return;
    void installStatus.refresh();
    if (installStatus.data?.state && !["none", "succeeded", "failed", "cancelled"].includes(installStatus.data.state)) {
      void installed.refresh();
    }
  }, 3000);

  useEffect(
    () =>
      on((event) => {
        if (!selected) return;
        const type = String(event.type ?? "");
        if (type === "task" || type.startsWith("instance-")) {
          void installed.refresh();
        }
      }),
    [on, selected, installed.refresh],
  );

  useEffect(() => {
    if (!selected) return;
    setInstallVersion("");
    setNewName(selected);
    setNewVersion("");
  }, [selected]);

  const versionList = versions.data?.versions ?? [];
  const releases = versions.data?.releases ?? [];
  const installedVersions = new Set(releases.map((item) => item.version));
  const defaultVersion = versions.data?.default ?? versions.data?.latest ?? versionList[0] ?? "";

  const startInstall = async (version?: string) => {
    if (!selected) return;
    const target = version || installVersion || defaultVersion;
    if (!target) {
      toast.push("请选择要安装的版本", "warning");
      return;
    }
    setBusy(`install:${target}`);
    try {
      await brandsApi.install(selected, target);
      toast.push(`已开始安装 ${target}`, "success");
      await installStatus.refresh();
    } catch (error) {
      toast.push(errorMessage(error), "error");
    } finally {
      setBusy(null);
    }
  };

  const createInstance = async () => {
    if (!selected) return;
    if (!newName.trim()) {
      toast.push("请填写实例名称", "warning");
      return;
    }
    setBusy("create");
    try {
      await brandsApi.createInstance(selected, newName.trim(), newVersion || releases.find((r) => r.current)?.version || defaultVersion);
      toast.push("品牌实例已创建", "success");
      setNewName(selected);
      await installed.refresh();
    } catch (error) {
      toast.push(errorMessage(error), "error");
    } finally {
      setBusy(null);
    }
  };

  const act = async (instance: BrandInstance, action: "launch" | "stop" | "open") => {
    if (!selected) return;
    setBusy(`${instance.id}:${action}`);
    try {
      if (action === "launch") await brandsApi.launch(selected, instance.id);
      if (action === "stop") await brandsApi.stop(selected, instance.id);
      if (action === "open") {
        const answer = await brandsApi.open(selected, instance.id);
        window.open(answer.url, "_blank", "noopener");
        return;
      }
      await installed.refresh();
      toast.push(action === "launch" ? "启动指令已发出" : "停止指令已发出", "success");
    } catch (error) {
      toast.push(errorMessage(error), "error");
    } finally {
      setBusy(null);
    }
  };

  const openTerminal = async (instance: BrandInstance) => {
    if (!selected) return;
    if (selected === "claude-web") {
      try {
        const answer = await brandsApi.terminals(selected, instance.id);
        const available = answer.kernels.filter((kernel) => kernel.available);
        if (available.length > 1) {
          setKernels({ brand: selected, instance, list: available });
          return;
        }
      } catch {
        /* fall through to the plain terminal call; the server explains refusals */
      }
    }
    setTerminalTarget({ instance, brand: selected });
  };

  const switchVersion = async (instance: BrandInstance, version: string) => {
    if (!selected || version === instance.version) return;
    setBusy(`${instance.id}:version`);
    try {
      if (!installedVersions.has(version)) {
        await brandsApi.install(selected, version);
        await installStatus.refresh();
        toast.push(`正在安装 ${version}；安装完成后请再次选择该版本完成切换`, "info");
        return;
      }
      if (instance.state === "running" || instance.state === "starting") {
        await brandsApi.stop(selected, instance.id);
        for (let attempt = 0; attempt < 20; attempt++) {
          await new Promise((resolve) => window.setTimeout(resolve, 500));
          const current = await brandsApi.getInstance(selected, instance.id);
          if (current.state !== "running" && current.state !== "stopping" && current.state !== "starting") break;
        }
      }
      await brandsApi.updateInstance(selected, instance.id, { version });
      await installed.refresh();
      toast.push("版本已切换", "success");
    } catch (error) {
      toast.push(errorMessage(error), "error");
    } finally {
      setBusy(null);
    }
  };

  const removeInstance = async (instance: BrandInstance) => {
    if (!selected) return;
    if (!window.confirm(`删除品牌实例 ${instance.name || instance.id}？其 home 与工作区会一起删除。`)) return;
    setBusy(`${instance.id}:delete`);
    try {
      await brandsApi.deleteInstance(selected, instance.id);
      await installed.refresh();
      toast.push("实例已删除", "success");
    } catch (error) {
      toast.push(errorMessage(error), "error");
    } finally {
      setBusy(null);
    }
  };

  if (capabilities.loading && !capabilities.data) return <Spinner label="读取品牌能力…" />;
  if (capabilities.error) {
    return <EmptyState icon="error" title="品牌能力读取失败" description={capabilities.error} action={<Button onClick={() => void capabilities.refresh()}>重试</Button>} />;
  }

  return (
    <>
      <PageHeader
        title="品牌实例"
        description="版本按品牌共享：装一次，所有实例共用。实例有自己的 home 与工作区。"
        actions={<Button variant="ghost" icon="refresh" onClick={() => { void capabilities.refresh(); void versions.refresh(); void installed.refresh(); }}>刷新</Button>}
      />

      <Tabs
        value={selected}
        onChange={(id) => navigate(`/brands/${encodeURIComponent(id)}`)}
        items={brands.map((capability: BrandCapability) => ({
          id: capability.id,
          label: capability.id,
          badge: capability.installable ? undefined : "不可用",
        }))}
      />

      {!capability ? (
        <EmptyState icon="hexagon" title="没有可显示的品牌" description="后端没有报告任何品牌能力。" />
      ) : !capability.installable ? (
        <div className="note note-warning">
          <Icon name="warning" size={16} />
          <span>{capability.reason ?? "当前平台不支持这个品牌。"}</span>
        </div>
      ) : (
        <>
          <div className="brand-summary">
            <div className="brand-summary-main">
              <span className="brand-logo">{selected.slice(0, 1).toUpperCase()}</span>
              <div>
                <h2>{selected}</h2>
                <p>
                  {capability.web ? "网页模式" : "纯终端"}
                  {capability.terminal ? " · 支持原地终端" : ""}
                  {" · "}{releases.length} 个已安装版本 · {installed.data?.length ?? 0} 个实例
                </p>
              </div>
            </div>
            <div className="brand-summary-meta">
              {versions.data?.node && (
                <Badge tone={versions.data.latestNodeCompatible === false ? "warning" : "muted"}>
                  Node {versions.data.node.version ?? "未托管"}
                </Badge>
              )}
              {versions.data?.latest && <Badge tone="accent">最新 {versions.data.latest}</Badge>}
            </div>
          </div>

          <div className="grid-2 brand-grid">
            <Card
              title="版本"
              subtitle="构建按品牌共享，切换版本不需要重装实例"
              actions={<IconButton icon="refresh" label="刷新目录" onClick={() => void versions.refresh()} />}
            >
              {versions.loading && !versions.data ? (
                <Spinner label="读取版本目录…" />
              ) : versions.error ? (
                <EmptyState icon="error" title="版本目录读取失败" description={versions.error} action={<Button onClick={() => void versions.refresh()}>重试</Button>} />
              ) : versions.data?.supported === false ? (
                <EmptyState icon="warning" title="当前平台不受支持" description={versions.data.reason} />
              ) : (
                <>
                  <div className="inline-form">
                    <select className="input" value={installVersion || defaultVersion} onChange={(event) => setInstallVersion(event.target.value)}>
                      {versionList.length === 0 && <option value="">（目录为空，可手填）</option>}
                      {versionList.map((version) => (
                        <option key={version} value={version}>
                          {version}{installedVersions.has(version) ? " · 已安装" : ""}{version === versions.data?.latest ? " · latest" : ""}
                        </option>
                      ))}
                    </select>
                    <Button variant="primary" icon="download" loading={busy?.startsWith("install:")} onClick={() => void startInstall()}>
                      安装版本
                    </Button>
                  </div>

                  <div className="install-state">
                    <div className="install-state-head">
                      <span>安装状态</span>
                      <Badge tone={installStatus.data?.state === "failed" ? "danger" : installStatus.data?.state === "none" ? "muted" : "accent"}>
                        {installStatus.data?.state ?? "none"}
                      </Badge>
                    </div>
                    {installStatus.data?.message && <div className="install-message">{installStatus.data.message}</div>}
                    {installStatus.data && installStatus.data.state !== "none" && (
                      <Progress value={installStatus.data.fraction ?? -1} indeterminate={(installStatus.data.fraction ?? -1) < 0} />
                    )}
                    {installStatus.data?.error && <div className="field-error">{installStatus.data.error}</div>}
                    <Button variant="ghost" size="sm" icon="activity" onClick={() => setShowInstallLog(true)}>查看安装日志</Button>
                  </div>

                  <div className="subsection-title">已安装版本</div>
                  {releases.length === 0 ? (
                    <p className="muted">还没有安装任何版本。先装一个版本，再创建实例。</p>
                  ) : (
                    <ul className="simple-list compact">
                      {releases.map((release) => (
                        <li key={release.version}>
                          <div className={`list-icon ${release.current ? "ok" : ""}`}><Icon name="package" size={16} /></div>
                          <div className="list-main">
                            <div className="list-title mono">{release.version}{release.current && <Badge tone="success">当前</Badge>}</div>
                            <div className="list-sub">
                              {release.nodeRequirement && <span>需要 Node {release.nodeRequirement}</span>}
                              {release.path && <span className="mono truncate">{release.path}</span>}
                            </div>
                          </div>
                        </li>
                      ))}
                    </ul>
                  )}
                </>
              )}
            </Card>

            <Card title="实例" subtitle="启动、停止与版本切换" bodyClassName="flush">
              <div className="create-row">
                <input
                  className="input"
                  placeholder="实例名称"
                  value={newName}
                  onChange={(event) => setNewName(event.target.value)}
                />
                <select className="input" value={newVersion} onChange={(event) => setNewVersion(event.target.value)}>
                  <option value="">默认版本</option>
                  {releases.map((release) => (
                    <option key={release.version} value={release.version}>{release.version}</option>
                  ))}
                </select>
                <Button variant="tonal" icon="plus" loading={busy === "create"} onClick={() => void createInstance()}>创建</Button>
              </div>

              {installed.loading && !installed.data ? (
                <Spinner label="读取实例…" />
              ) : installed.error ? (
                <EmptyState icon="error" title="实例读取失败" description={installed.error} action={<Button onClick={() => void installed.refresh()}>重试</Button>} />
              ) : (installed.data ?? []).length === 0 ? (
                <EmptyState icon="hexagon" title="还没有品牌实例" description={`创建一个 ${selected} 实例，使用已安装的版本。`} />
              ) : (
                <ul className="instance-list">
                  {(installed.data ?? []).map((instance) => (
                    <li key={instance.id} className="instance-row brand-instance-row">
                      <div className={`instance-icon state-${instance.state}`}>
                        <Icon name="hexagon" size={17} />
                      </div>
                      <div className="instance-main">
                        <div className="instance-name">
                          <span>{instance.name || instance.id}</span>
                          <StateBadge state={instance.state} />
                          {instance.disabled && <Badge tone="warning">策略禁用</Badge>}
                          {instance.terminalOpen && <Badge tone="accent">终端开着</Badge>}
                        </div>
                        <div className="instance-meta">
                          <span className="mono">{instance.id}</span>
                          <span>v{instance.version}</span>
                          <span>{instance.lastPort ? `:${instance.lastPort}` : "端口待分配"}</span>
                          {instance.error && <span className="error-text truncate" title={instance.error}>{instance.error}</span>}
                        </div>
                      </div>
                      <div className="instance-actions">
                        <select
                          className="input input-sm"
                          value={instance.version}
                          disabled={busy === `${instance.id}:version`}
                          onChange={(event) => void switchVersion(instance, event.target.value)}
                          title="切换版本"
                        >
                          {[...new Set([instance.version, ...versionList])].map((version) => (
                            <option key={version} value={version}>
                              {version}{installedVersions.has(version) ? "" : " · 未安装"}
                            </option>
                          ))}
                        </select>
                        {instance.state === "running" ? (
                          <>
                            {instance.webEnabled && <Button variant="primary" size="sm" icon="external" onClick={() => void act(instance, "open")}>打开</Button>}
                            <Button variant="ghost" size="sm" icon="stop" loading={busy === `${instance.id}:stop`} onClick={() => void act(instance, "stop")}>停止</Button>
                          </>
                        ) : (
                          <Button variant="tonal" size="sm" icon="play" loading={busy === `${instance.id}:launch`} onClick={() => void act(instance, "launch")}>启动</Button>
                        )}
                        {capability.terminal && (
                          <IconButton icon="terminal" label="终端" onClick={() => void openTerminal(instance)} />
                        )}
                        <IconButton icon="activity" label="日志" onClick={() => setLogsTarget({ brand: selected, instance })} />
                        <IconButton icon="trash" label="删除" onClick={() => void removeInstance(instance)} />
                      </div>
                    </li>
                  ))}
                </ul>
              )}
            </Card>
          </div>

          <div className="note note-info">
            <Icon name="info" size={16} />
            <span>品牌实例的网页挂在 <span className="mono">/i/&lt;id&gt;/</span> 下；终端与网页共用同一份 home。Claude Web 进入终端前可以选择内核。</span>
          </div>
        </>
      )}

      <TerminalDialog
        open={terminalTarget != null}
        title={terminalTarget ? `${terminalTarget.instance.name || terminalTarget.instance.id} · 终端` : "终端"}
        subtitle={terminalTarget ? `${terminalTarget.brand} · ${terminalTarget.instance.version}` : undefined}
        onClose={() => setTerminalTarget(null)}
        openTerminal={async (): Promise<TerminalOpenResult> =>
          brandsApi.terminal(terminalTarget!.brand, terminalTarget!.instance.id, terminalTarget!.mode)
        }
      />

      <Modal
        open={kernels != null}
        title="选择 Claude Web 内核"
        subtitle="两个内核都可用时由你决定；只有一个可用时自动进入。"
        onClose={() => setKernels(null)}
      >
        <div className="kernel-list">
          {(kernels?.list ?? []).map((kernel) => (
            <button
              key={kernel.id}
              type="button"
              className="kernel-card"
              onClick={() => {
                const target = kernels;
                setKernels(null);
                setTerminalTarget({ instance: target!.instance, brand: target!.brand, mode: kernel.id });
              }}
            >
              <Icon name="terminal" size={18} />
              <div>
                <strong>{kernel.label}</strong>
                {kernel.detail && <span>{kernel.detail}</span>}
              </div>
              <Icon name="chevronRight" size={16} />
            </button>
          ))}
        </div>
      </Modal>

      <BrandLogsModal
        target={logsTarget}
        onClose={() => setLogsTarget(null)}
      />
      <InstallLogModal
        open={showInstallLog}
        brand={selected}
        onClose={() => setShowInstallLog(false)}
      />
    </>
  );
}

function BrandLogsModal({
  target,
  onClose,
}: {
  target: { brand: string; instance: BrandInstance } | null;
  onClose: () => void;
}) {
  const [lines, setLines] = useState<string[]>([]);
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState<string | null>(null);

  useEffect(() => {
    if (!target) return;
    let cancelled = false;
    setLoading(true);
    setError(null);
    brandsApi
      .logs(target.brand, target.instance.id, 500)
      .then((answer) => {
        if (cancelled) return;
        const value = Array.isArray(answer.lines) ? answer.lines : typeof answer.log === "string" ? answer.log.split("\n") : [];
        setLines(value);
      })
      .catch((e) => !cancelled && setError(errorMessage(e)))
      .finally(() => !cancelled && setLoading(false));
    return () => { cancelled = true; };
  }, [target]);

  return (
    <Modal open={target != null} title={target ? `${target.instance.name || target.instance.id} · 日志` : "日志"} subtitle={target?.brand} onClose={onClose} wide>
      {loading ? <Spinner /> : error ? <EmptyState icon="error" title="读取失败" description={error} /> : <pre className="log-view tall">{lines.join("\n") || "暂无日志"}</pre>}
    </Modal>
  );
}

function InstallLogModal({ open, brand, onClose }: { open: boolean; brand: string; onClose: () => void }) {
  const [lines, setLines] = useState<string[]>([]);
  const [loading, setLoading] = useState(false);

  useEffect(() => {
    if (!open) return;
    setLoading(true);
    brandsApi
      .installLog(brand, 300)
      .then((answer) => {
        const value = Array.isArray(answer.lines) ? answer.lines : typeof answer.log === "string" ? answer.log.split("\n") : [];
        setLines(value);
      })
      .catch((e) => setLines([errorMessage(e)]))
      .finally(() => setLoading(false));
  }, [open, brand]);

  return (
    <Modal open={open} title={`${brand} · 安装日志`} onClose={onClose} wide>
      {loading ? <Spinner /> : <pre className="log-view tall">{lines.join("\n") || "暂无日志"}</pre>}
    </Modal>
  );
}
