import { useEffect, useMemo, useState } from "react";
import { useSearchParams } from "react-router-dom";
import { Link } from "react-router-dom";
import { instancesApi, versionsApi, accountsApi } from "../api";
import type { Account, DshInstance } from "../api/types";
import type { VersionEntry } from "../api/instances";
import { useAsync, useDebounced } from "../lib/hooks";
import { useEvents } from "../state/events";
import { useToast } from "../state/toast";
import { errorMessage } from "../lib/http";
import { httpUrl } from "../lib/base";
import { formatUptime, timeAgo } from "../lib/format";
import {
  Badge, Button, Card, EmptyState, Field, IconButton, Modal, PageHeader, Progress, Spinner, StateBadge, Toggle,
} from "../components/ui";
import { Icon } from "../components/Icon";
import { TerminalDialog } from "../components/TerminalDialog";

export function InstancesPage() {
  const toast = useToast();
  const { on, tasks } = useEvents();
  const [query, setQuery] = useState("");
  const debouncedQuery = useDebounced(query);
  const [searchParams, setSearchParams] = useSearchParams();
  const [createOpen, setCreateOpen] = useState(searchParams.get("create") === "1");
  const initialVersion = searchParams.get("version") ?? "";

  useEffect(() => {
    if (searchParams.get("create") === "1") setCreateOpen(true);
  }, [searchParams]);
  const [logsFor, setLogsFor] = useState<DshInstance | null>(null);
  const [terminalFor, setTerminalFor] = useState<DshInstance | null>(null);
  const [deleteFor, setDeleteFor] = useState<DshInstance | null>(null);
  const [busy, setBusy] = useState<string | null>(null);

  const instances = useAsync(() => instancesApi.list().then((r) => r.instances), []);
  const versions = useAsync(() => versionsApi.list().then((r) => r.versions), []);
  const accounts = useAsync(() => accountsApi.list().then((r) => r.accounts), []);

  useEffect(
    () =>
      on((event) => {
        const type = String(event.type ?? "");
        if (type === "instance-state" || type.startsWith("instance-")) void instances.refresh();
      }),
    [on, instances.refresh],
  );

  const filtered = useMemo(() => {
    const list = instances.data ?? [];
    const needle = debouncedQuery.trim().toLowerCase();
    if (!needle) return list;
    return list.filter(
      (item) =>
        item.name.toLowerCase().includes(needle) ||
        item.id.toLowerCase().includes(needle) ||
        item.version.toLowerCase().includes(needle),
    );
  }, [instances.data, debouncedQuery]);

  const act = async (instance: DshInstance, action: "launch" | "stop" | "open") => {
    setBusy(`${instance.id}:${action}`);
    try {
      if (action === "launch") await instancesApi.launch(instance.id);
      if (action === "stop") await instancesApi.stop(instance.id);
      if (action === "open") {
        window.open(instance.url ?? httpUrl(`i/${encodeURIComponent(instance.id)}/`), "_blank", "noopener");
        return;
      }
      await instances.refresh();
      toast.push(action === "launch" ? "启动指令已发出" : "停止指令已发出", "success");
    } catch (error) {
      toast.push(errorMessage(error), "error");
    } finally {
      setBusy(null);
    }
  };

  const remove = async () => {
    if (!deleteFor) return;
    setBusy(`${deleteFor.id}:delete`);
    try {
      await instancesApi.remove(deleteFor.id);
      toast.push("实例已删除", "success");
      setDeleteFor(null);
      await instances.refresh();
    } catch (error) {
      toast.push(errorMessage(error), "error");
    } finally {
      setBusy(null);
    }
  };

  return (
    <>
      <PageHeader
        title="dsh 实例"
        description="每个实例一份自己的 home 与工作区，端口只绑定回环地址。"
        actions={
          <>
            <Button variant="ghost" icon="refresh" onClick={() => void instances.refresh()} loading={instances.loading}>
              刷新
            </Button>
            <Button variant="primary" icon="plus" onClick={() => setCreateOpen(true)}>新建实例</Button>
          </>
        }
      />

      <Card bodyClassName="flush">
        <div className="toolbar">
          <div className="search-box">
            <Icon name="search" size={16} />
            <input
              className="input search-input"
              placeholder="按名称、id 或版本过滤"
              value={query}
              onChange={(event) => setQuery(event.target.value)}
            />
            {query && <IconButton icon="close" label="清空" onClick={() => setQuery("")} />}
          </div>
          <div className="toolbar-meta">
            <Badge tone="muted">{filtered.length} 个实例</Badge>
            {tasks.size > 0 && <Badge tone="accent">{tasks.size} 个任务</Badge>}
          </div>
        </div>

        {instances.loading && !instances.data ? (
          <Spinner label="读取实例列表…" />
        ) : instances.error ? (
          <EmptyState icon="error" title="读取失败" description={instances.error} action={<Button onClick={() => void instances.refresh()}>重试</Button>} />
        ) : filtered.length === 0 ? (
          <EmptyState
            icon="server"
            title={query ? "没有匹配的实例" : "还没有实例"}
            description={query ? "换个关键词试试。" : "创建后会先安装版本，完成后即可启动。"}
            action={!query ? <Button variant="primary" icon="plus" onClick={() => setCreateOpen(true)}>新建实例</Button> : undefined}
          />
        ) : (
          <div className="table-wrap">
            <table className="table">
              <thead>
                <tr>
                  <th>实例</th>
                  <th>状态</th>
                  <th>版本</th>
                  <th>端口</th>
                  <th>账户</th>
                  <th className="right">操作</th>
                </tr>
              </thead>
              <tbody>
                {filtered.map((instance) => {
                  const live = tasks.get(instance.id);
                  const installing = instance.state === "INSTALLING" || instance.state === "STARTING";
                  return (
                    <tr key={instance.id}>
                      <td>
                        <div className="cell-main">
                          <span className={`instance-icon sm state-${instance.state.toLowerCase()}`}>
                            <Icon name="server" size={15} />
                          </span>
                          <div>
                            <Link className="cell-title" to={`/instances/${encodeURIComponent(instance.id)}`}>{instance.name}</Link>
                            <div className="cell-sub mono">{instance.id}</div>
                          </div>
                        </div>
                      </td>
                      <td>
                        <StateBadge state={instance.state} />
                        {instance.error && <div className="cell-sub error-text truncate" title={instance.error}>{instance.error}</div>}
                        {installing && live && (
                          <div className="cell-progress">
                            <Progress value={live.fraction} indeterminate={live.fraction < 0} />
                            <span>{live.message ?? live.stage ?? ""}</span>
                          </div>
                        )}
                      </td>
                      <td>
                        <span className="mono">{instance.version}</span>
                        {instance.state === "RUNNING" && instance.uptimeSec != null && (
                          <div className="cell-sub">已运行 {formatUptime(instance.uptimeSec)}</div>
                        )}
                      </td>
                      <td>
                        <span className="mono">{instance.port ?? "—"}</span>
                        <div className="cell-sub">{instance.portMode}</div>
                      </td>
                      <td>{instance.account ?? <span className="muted">未指定</span>}</td>
                      <td>
                        <div className="row-actions">
                          {instance.state === "RUNNING" ? (
                            <>
                              <Button variant="primary" size="sm" icon="external" onClick={() => void act(instance, "open")}>打开</Button>
                              <Button variant="ghost" size="sm" icon="stop" loading={busy === `${instance.id}:stop`} onClick={() => void act(instance, "stop")}>停止</Button>
                            </>
                          ) : (
                            <Button variant="tonal" size="sm" icon="play" loading={busy === `${instance.id}:launch`} onClick={() => void act(instance, "launch")}>
                              {instance.state === "INSTALLING" ? "安装中" : "启动"}
                            </Button>
                          )}
                          <IconButton icon="terminal" label="终端" onClick={() => setTerminalFor(instance)} />
                          <IconButton icon="activity" label="日志" onClick={() => setLogsFor(instance)} />
                          <IconButton icon="trash" label="删除" onClick={() => setDeleteFor(instance)} />
                        </div>
                      </td>
                    </tr>
                  );
                })}
              </tbody>
            </table>
          </div>
        )}
      </Card>

      <CreateInstanceModal
        open={createOpen}
        initialVersion={initialVersion}
        onClose={() => {
          setCreateOpen(false);
          if (searchParams.has("create") || searchParams.has("version")) setSearchParams({}, { replace: true });
        }}
        versions={versions.data ?? []}
        versionsError={versions.error}
        versionsLoading={versions.loading}
        accounts={accounts.data ?? []}
        onCreated={async () => {
          setCreateOpen(false);
          await instances.refresh();
        }}
      />

      <LogsModal instance={logsFor} onClose={() => setLogsFor(null)} />

      <Modal
        open={deleteFor != null}
        title="删除实例"
        subtitle="实例目录与 dsh home 会一起删除，无法恢复。"
        onClose={() => setDeleteFor(null)}
        footer={
          <>
            <Button variant="ghost" onClick={() => setDeleteFor(null)}>取消</Button>
            <Button variant="danger" loading={busy === `${deleteFor?.id}:delete`} onClick={() => void remove()}>删除</Button>
          </>
        }
      >
        <p>确定删除 <strong>{deleteFor?.name}</strong>（<span className="mono">{deleteFor?.id}</span>）吗？</p>
      </Modal>

      <TerminalDialog
        open={terminalFor != null}
        title={terminalFor ? `${terminalFor.name} · 终端` : "终端"}
        subtitle={terminalFor ? `${terminalFor.id} · ${terminalFor.version}` : undefined}
        onClose={() => setTerminalFor(null)}
        openTerminal={() => instancesApi.terminal(terminalFor!.id)}
      />
    </>
  );
}

function CreateInstanceModal({
  open,
  initialVersion,
  onClose,
  versions,
  versionsLoading,
  versionsError,
  accounts,
  onCreated,
}: {
  open: boolean;
  initialVersion?: string;
  onClose: () => void;
  versions: VersionEntry[];
  versionsLoading: boolean;
  versionsError: string | null;
  accounts: Account[];
  onCreated: () => Promise<void>;
}) {
  const toast = useToast();
  const [name, setName] = useState("");
  const [version, setVersion] = useState("");
  const [homeMode, setHomeMode] = useState("isolated");
  const [portMode, setPortMode] = useState("auto");
  const [account, setAccount] = useState("");
  const [autoInstall, setAutoInstall] = useState(true);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);

  const installable = versions.filter((item) => item.installable !== false);
  const suggested = installable[0]?.version ?? versions[0]?.version ?? "";

  useEffect(() => {
    if (open && initialVersion) setVersion(initialVersion);
  }, [open, initialVersion]);

  useEffect(() => {
    if (open && !initialVersion && !version) setVersion(suggested);
  }, [open, initialVersion, suggested, version]);

  const submit = async () => {
    setError(null);
    if (!name.trim()) {
      setError("请填写实例名称");
      return;
    }
    if (!version.trim()) {
      setError("请选择或填写版本");
      return;
    }
    setBusy(true);
    try {
      await instancesApi.create({
        name: name.trim(),
        version: version.trim(),
        homeMode: homeMode as "isolated" | "global" | "version_shared",
        portMode: portMode as "auto" | "fixed" | "global",
        autoInstall,
      });
      toast.push("实例已创建" + (autoInstall ? "，正在安装" : ""), "success");
      setName("");
      await onCreated();
    } catch (e) {
      setError(errorMessage(e));
    } finally {
      setBusy(false);
    }
  };

  return (
    <Modal
      open={open}
      title="新建 dsh 实例"
      subtitle="创建后按需安装；安装进度会出现在任务页与实例行里。"
      onClose={onClose}
      footer={
        <>
          <Button variant="ghost" onClick={onClose}>取消</Button>
          <Button variant="primary" loading={busy} onClick={() => void submit()}>创建实例</Button>
        </>
      }
    >
      <div className="form-grid">
        <Field label="名称">
          <input className="input" value={name} onChange={(event) => setName(event.target.value)} placeholder="例如 main" />
        </Field>
        <Field
          label="版本"
          hint={versionsLoading ? "正在读取 npm 版本清单…" : versionsError ? "版本清单读取失败，可直接手填版本号" : "默认选择最新可安装版本"}
        >
          {versions.length > 0 ? (
            <select className="input" value={version} onChange={(event) => setVersion(event.target.value)}>
              {versions.map((item) => (
                <option key={item.version} value={item.version}>
                  {item.version}{item.channel ? ` · ${item.channel}` : ""}{item.installable === false ? "（不可安装）" : ""}
                </option>
              ))}
            </select>
          ) : (
            <input className="input mono" value={version} onChange={(event) => setVersion(event.target.value)} placeholder="0.6.96" />
          )}
        </Field>
        <Field label="Home 模式" hint="isolated 每个实例一份 home；version_shared 同版本共享">
          <select className="input" value={homeMode} onChange={(event) => setHomeMode(event.target.value)}>
            <option value="isolated">独立（isolated）</option>
            <option value="version_shared">按版本共享（version_shared）</option>
            <option value="global">全局（global）</option>
          </select>
        </Field>
        <Field label="端口模式" hint="auto 从 3081–4081 分配并终身绑定">
          <select className="input" value={portMode} onChange={(event) => setPortMode(event.target.value)}>
            <option value="auto">自动（auto）</option>
            <option value="global">跟随全局</option>
          </select>
        </Field>
        <Field label="供应商账户（可选）" hint="启动时把账户密钥交给 dsh；留空表示不指定">
          <select className="input" value={account} onChange={(event) => setAccount(event.target.value)} disabled>
            <option value="">不指定</option>
            {accounts.map((item) => <option key={item.name} value={item.name}>{item.name}</option>)}
          </select>
        </Field>
        <div className="form-span">
          <Toggle checked={autoInstall} onChange={setAutoInstall} label="创建后立即安装" hint="关掉则首次启动时再安装" />
        </div>
      </div>
      {error && <div className="field-error">{error}</div>}
      <div className="note note-info">
        <Icon name="info" size={16} />
        <span>账户绑定需要在实例详情里设置；创建时只决定版本与 home。</span>
      </div>
    </Modal>
  );
}

export function LogsModal({ instance, onClose }: { instance: DshInstance | null; onClose: () => void }) {
  const [lines, setLines] = useState<string[]>([]);
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState<string | null>(null);

  useEffect(() => {
    if (!instance) return;
    let cancelled = false;
    setLoading(true);
    setError(null);
    setLines([]);
    instancesApi
      .logs(instance.id, 500)
      .then((answer) => {
        if (cancelled) return;
        const value = Array.isArray(answer.lines) ? answer.lines : typeof answer.log === "string" ? answer.log.split("\n") : [];
        setLines(value);
      })
      .catch((e) => !cancelled && setError(errorMessage(e)))
      .finally(() => !cancelled && setLoading(false));
    return () => {
      cancelled = true;
    };
  }, [instance]);

  return (
    <Modal open={instance != null} title={instance ? `${instance.name} · 日志` : "日志"} subtitle={instance?.id} onClose={onClose} wide>
      {loading ? <Spinner label="读取日志…" /> : error ? <EmptyState icon="error" title="读取失败" description={error} /> : lines.length === 0 ? (
        <EmptyState icon="activity" title="还没有日志" description="实例启动后，dsh 的输出会写在这里。" />
      ) : (
        <pre className="log-view">{lines.join("\n")}</pre>
      )}
      <div className="modal-hint">最近 500 行 · 实时输出可在实例详情页查看</div>
    </Modal>
  );
}
