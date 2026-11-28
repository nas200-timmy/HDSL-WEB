// Brand instances: one tab per brand (capabilities come from the server so
// "not installable here" is the panel's own sentence), version install, and
// per-instance launch/stop/open/terminal/logs. ZCode lives on the same page
// as a pseudo-brand backed by its own servlet.

import React, { useCallback, useEffect, useState } from "react";
import { Link, useNavigate, useParams } from "react-router-dom";
import { brandsApi, zcodeApi, type BrandCapability } from "../api";
import type { BrandInstance, BrandVersions, TerminalOpenResult } from "../api/types";
import {
  Empty, ErrorNote, Modal, Progress, Spinner, StateBadge,
} from "../components/ui";
import { TerminalView } from "../components/TerminalView";
import { useToast } from "../state/toast";

const ZCODE: BrandCapability = {
  id: "zcode", kind: "experimental", web: true, terminal: true, installable: true,
};

export function BrandsPage() {
  const { brand } = useParams();
  const navigate = useNavigate();
  const [capabilities, setCapabilities] = useState<BrandCapability[] | null>(null);
  const [error, setError] = useState<unknown>(null);

  useEffect(() => {
    brandsApi.capabilities()
      .then((answer) => {
        setCapabilities([...answer.brands, ZCODE]);
        if (!brand && answer.brands.length > 0) {
          navigate(`/brands/${answer.brands[0].id}`, { replace: true });
        }
      })
      .catch(setError);
  }, [brand, navigate]);

  const active = capabilities?.find((entry) => entry.id === brand) ?? null;

  return (
    <div className="page">
      <div className="page-head">
        <h1>品牌实例</h1>
        <span className="hint">同品牌版本装一次、所有实例共用；对外只有面板一个端口。</span>
      </div>
      {error != null && <ErrorNote error={error} />}
      {!capabilities && !error && <Spinner label="加载品牌…" />}

      {capabilities && (
        <div className="tabs">
          {capabilities.map((entry) => (
            <button
              key={entry.id}
              className={`tab${active?.id === entry.id ? " tab-active" : ""}`}
              onClick={() => navigate(`/brands/${entry.id}`)}
            >
              {entry.id}
              {!entry.installable && " ⚠"}
            </button>
          ))}
        </div>
      )}

      {active && !active.installable && (
        <p className="error-note">此平台上不可安装：{active.reason ?? "未知原因"}</p>
      )}

      {active && (active.id === "zcode"
        ? <ZcodePanel />
        : <BrandPanel brand={active} />)}
    </div>
  );
}

// ------------------------------------------------------------------ brand ----

function BrandPanel({ brand }: { brand: BrandCapability }) {
  const toast = useToast();
  const [versions, setVersions] = useState<BrandVersions | null>(null);
  const [instances, setInstances] = useState<BrandInstance[] | null>(null);
  const [error, setError] = useState<unknown>(null);
  const [installing, setInstalling] = useState(false);
  const [creating, setCreating] = useState(false);
  const [logsFor, setLogsFor] = useState<string | null>(null);
  const [terminalFor, setTerminalFor] = useState<{ id: string; open: () => Promise<TerminalOpenResult> } | null>(null);

  const reload = useCallback(async () => {
    try {
      const [v, i] = await Promise.all([
        brand.installable ? brandsApi.versions(brand.id) : Promise.resolve(null),
        brandsApi.listInstances(brand.id),
      ]);
      setVersions(v);
      setInstances(i.instances ?? []);
      setError(null);
    } catch (e) {
      setError(e);
    }
  }, [brand.id, brand.installable]);

  useEffect(() => { void reload(); }, [reload]);

  const act = async (action: () => Promise<unknown>, message: string) => {
    try {
      await action();
      toast.success(message);
      await reload();
    } catch (e) {
      toast.error(e);
    }
  };

  const installed = (versions?.releases ?? []).length > 0;

  return (
    <div>
      {error != null && <ErrorNote error={error} onRetry={() => void reload()} />}

      <div className="card" style={{ marginBottom: 14 }}>
        <h2>{brand.id} 版本</h2>
        {!versions ? (
          brand.installable ? <Spinner label="拉取版本目录…" /> : <p className="hint">此平台不可安装。</p>
        ) : (
          <dl className="kv">
            <dt>最新</dt><dd>{versions.latest ?? "—"}</dd>
            <dt>已安装</dt>
            <dd>{versions.releases.length > 0 ? versions.releases.join("、") : "（还没有安装任何版本）"}</dd>
            <dt>新实例默认</dt><dd>{versions.default ?? "—"}</dd>
          </dl>
        )}
        {versions && (
          <div className="card-actions">
            <button
              className="btn btn-primary btn-sm"
              disabled={!brand.installable || installing}
              onClick={async () => {
                setInstalling(true);
                try {
                  const answer = await brandsApi.install(brand.id);
                  toast.success(`安装任务已提交（${String((answer as { taskId?: string }).taskId ?? "")}），进度见「任务」页`);
                } catch (e) {
                  toast.error(e);
                } finally {
                  setInstalling(false);
                }
              }}
            >
              {installing ? "提交中…" : `安装 ${versions.latest ?? versions.default ?? "最新版"}`}
            </button>
            <button className="btn btn-sm" disabled={!installed} onClick={() => setCreating(true)}>
              新建实例
            </button>
            {!brand.web && <span className="hint">纯终端品牌：实例没有网页与端口，只有 TUI。</span>}
          </div>
        )}
      </div>

      <h2>实例（{instances?.length ?? "…"}）</h2>
      {!instances && !error && <Spinner />}
      {instances && instances.length === 0 && (
        <Empty>
          {installed ? "还没有实例。" : "先安装一个版本，才能创建实例。"}
        </Empty>
      )}
      <div className="cards">
        {instances?.map((instance) => (
          <div className="card" key={instance.id}>
            <div className="instance-card-title">
              <strong>{String(instance.name ?? instance.id)}</strong>
              <StateBadge state={String(instance.state ?? "STOPPED")} />
            </div>
            <div className="instance-meta">v{instance.version} · 端口 {String(instance.port ?? "—")}</div>
            {instance.error && <p className="error-note">{String(instance.error)}</p>}
            <div className="card-actions">
              {brand.web && (String(instance.state) === "RUNNING" || instance.url) && (
                <button
                  className="btn btn-sm"
                  onClick={() => void act(async () => {
                    const answer = await brandsApi.open(brand.id, instance.id);
                    window.open(answer.url, "_blank", "noopener");
                  }, "已打开")}
                >
                  打开网页
                </button>
              )}
              {String(instance.state).toUpperCase() !== "RUNNING" && (
                <button
                  className="btn btn-primary btn-sm"
                  onClick={() => void act(
                    () => brandsApi.launch(brand.id, instance.id), "启动中…")}
                >
                  启动
                </button>
              )}
              {String(instance.state).toUpperCase() === "RUNNING" && (
                <button
                  className="btn btn-sm btn-danger"
                  onClick={() => void act(
                    () => brandsApi.stop(brand.id, instance.id), "停止中…")}
                >
                  停止
                </button>
              )}
              {brand.terminal && (
                <button
                  className="btn btn-sm"
                  onClick={() => setTerminalFor({
                    id: instance.id,
                    open: () => brandsApi.terminal(brand.id, instance.id),
                  })}
                >
                  终端
                </button>
              )}
              <button className="btn btn-sm" onClick={() => setLogsFor(instance.id)}>日志</button>
              <button
                className="btn btn-sm btn-danger"
                onClick={() => void act(async () => {
                  await brandsApi.deleteInstance(brand.id, instance.id);
                }, "实例已删除")}
              >
                删除
              </button>
            </div>
          </div>
        ))}
      </div>

      {creating && versions && (
        <CreateBrandInstanceModal
          brandId={brand.id}
          versions={versions}
          onClose={() => setCreating(false)}
          onCreated={async () => { setCreating(false); await reload(); }}
        />
      )}
      {logsFor && (
        <BrandLogsModal brandId={brand.id} id={logsFor} onClose={() => setLogsFor(null)} />
      )}
      {terminalFor && (
        <Modal title={`${brand.id} · ${terminalFor.id} 终端`} onClose={() => setTerminalFor(null)} wide>
          <TerminalView openTicket={terminalFor.open} />
        </Modal>
      )}
    </div>
  );
}

function CreateBrandInstanceModal({ brandId, versions, onClose, onCreated }: {
  brandId: string;
  versions: BrandVersions;
  onClose: () => void;
  onCreated: () => Promise<void>;
}) {
  const toast = useToast();
  const [name, setName] = useState("");
  const [version, setVersion] = useState(versions.default ?? versions.releases[0] ?? "");
  const [busy, setBusy] = useState(false);

  return (
    <Modal title={`新建 ${brandId} 实例`} onClose={onClose}>
      <form onSubmit={async (event) => {
        event.preventDefault();
        setBusy(true);
        try {
          await brandsApi.createInstance(brandId, name.trim(), version || undefined);
          toast.success("实例已创建");
          await onCreated();
        } catch (e) {
          toast.error(e);
          setBusy(false);
        }
      }}>
        <label className="field">
          <span className="field-label">名称</span>
          <input className="input" value={name} autoFocus required
            onChange={(e) => setName(e.target.value)} />
        </label>
        <label className="field">
          <span className="field-label">版本（已安装的）</span>
          <select className="input" value={version} onChange={(e) => setVersion(e.target.value)}>
            {versions.releases.map((release) => (
              <option key={release} value={release}>{release}</option>
            ))}
          </select>
        </label>
        <div className="modal-actions">
          <button type="button" className="btn" onClick={onClose}>取消</button>
          <button className="btn btn-primary" disabled={busy || !name.trim()}>
            {busy ? "创建中…" : "创建"}
          </button>
        </div>
      </form>
    </Modal>
  );
}

function BrandLogsModal({ brandId, id, onClose }: {
  brandId: string; id: string; onClose: () => void;
}) {
  const [lines, setLines] = useState<string | null>(null);
  useEffect(() => {
    brandsApi.logs(brandId, id, 400)
      .then((answer) => {
        const body = answer as Record<string, unknown>;
        if (typeof body.log === "string") setLines(body.log);
        else if (Array.isArray(body.lines)) setLines(body.lines.join("\n"));
        else setLines(JSON.stringify(body, null, 2));
      })
      .catch((e) => setLines(String(e)));
  }, [brandId, id]);
  return (
    <Modal title={`${brandId} · ${id} 进程日志`} onClose={onClose} wide>
      <div className="log-view">{lines ?? "加载中…"}</div>
    </Modal>
  );
}

// ------------------------------------------------------------------ zcode ----

function ZcodePanel() {
  const toast = useToast();
  const [data, setData] = useState<Record<string, unknown> | null>(null);
  const [error, setError] = useState<unknown>(null);
  const [terminalFor, setTerminalFor] = useState<string | null>(null);

  const reload = useCallback(async () => {
    try {
      const instances = await zcodeApi.instances() as Record<string, unknown>;
      setData(instances);
      setError(null);
    } catch (e) {
      setError(e);
    }
  }, []);
  useEffect(() => { void reload(); }, [reload]);

  const list = (Array.isArray(data?.instances) ? data.instances : []) as Record<string, unknown>[];

  return (
    <div>
      {error != null && <ErrorNote error={error} onRetry={() => void reload()} />}
      <div className="card" style={{ marginBottom: 14 }}>
        <h2>ZCode（实验性品类）</h2>
        <p className="hint">
          发行包不带参数启动的就是它的 TUI；<code>zcode --web</code> 是网页模式。
          版本目录、最低版本闸门与凭据轮换都是这个品类自己的规则。
        </p>
        <div className="card-actions">
          <Link className="btn btn-sm" to="/tasks">构建 / 任务进度</Link>
        </div>
      </div>
      <h2>实例（{list.length}）</h2>
      {list.length === 0 && !error && <Empty>还没有 ZCode 实例。</Empty>}
      <div className="cards">
        {list.map((instance) => {
          const id = String(instance.id ?? "");
          return (
            <div className="card" key={id}>
              <div className="instance-card-title">
                <strong>{id}</strong>
                <StateBadge state={String(instance.state ?? "STOPPED")} />
              </div>
              <div className="instance-meta">v{String(instance.version ?? "?")}</div>
              <div className="card-actions">
                <button className="btn btn-sm btn-primary" onClick={async () => {
                  try { await zcodeApi.launch(id); toast.success("启动中…"); await reload(); }
                  catch (e) { toast.error(e); }
                }}>启动</button>
                <button className="btn btn-sm btn-danger" onClick={async () => {
                  try { await zcodeApi.stop(id); toast.success("停止中…"); await reload(); }
                  catch (e) { toast.error(e); }
                }}>停止</button>
                <button className="btn btn-sm" onClick={async () => {
                  try {
                    const answer = await zcodeApi.open(id);
                    window.open(answer.url, "_blank", "noopener");
                  } catch (e) { toast.error(e); }
                }}>打开网页</button>
                <button className="btn btn-sm" onClick={() => setTerminalFor(id)}>终端</button>
              </div>
            </div>
          );
        })}
      </div>
      {terminalFor && (
        <Modal title={`zcode · ${terminalFor} 终端`} onClose={() => setTerminalFor(null)} wide>
          <TerminalView openTicket={() => zcodeApi.terminal(terminalFor)} />
        </Modal>
      )}
    </div>
  );
}


