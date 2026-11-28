// ---------------------------------------------------------------------------
// Instances page. Two in-place layers switch inside the page (docs/ui-spec.md
// §4): dsh instances, web brands, and TUI brands — only the query string
// changes, no remount. Old links (/instances?brand=x) land on the brand layer.
// ---------------------------------------------------------------------------

import { useEffect, useMemo, useState } from "react";
import { useNavigate, useSearchParams } from "react-router-dom";
import { api } from "../api";
import { Icon } from "../icons";
import { running, toRef, useStore, type InstanceRef } from "../store";
import type { BrandCapability, DshVersion } from "../types";
import { ConfirmDialog, Dialog, Hint, MoreButton, Spinner, Tag, useToast } from "../ui";
import { TerminalButton } from "../components/TerminalOverlay";
import BrandsView from "../components/BrandsView";

type Layer = "dsh" | "brands" | "tui";

const WEB_BRANDS = ["zcode", "kimi", "opencode", "claude-web", "hermes", "pi-web", "octop"];
const TUI_BRANDS = ["qwen", "mimo", "minimax"];

export const BRAND_TITLES: Record<string, string> = {
  zcode: "ZCode",
  kimi: "Kimi Code",
  opencode: "OpenCode",
  "claude-web": "Claude Web",
  hermes: "Hermes",
  "pi-web": "PI WEB",
  octop: "Octop",
  qwen: "Qwen Code",
  mimo: "MiMo Code",
  minimax: "MiniMax Code",
};

export default function InstancesPage() {
  const store = useStore();
  const navigate = useNavigate();
  const [params, setParams] = useSearchParams();
  const view = params.get("view");
  const brandParam = params.get("brand");
  const layer: Layer = view === "brands" || view === "tui" || (!view && brandParam) ? (view === "tui" ? "tui" : "brands") : "dsh";
  const [caps, setCaps] = useState<BrandCapability[]>([]);

  useEffect(() => {
    api<{ brands: BrandCapability[] }>("/api/brands/capabilities")
      .then((body) => setCaps(body.brands ?? []))
      .catch(() => {});
  }, []);

  const setLayer = (next: Layer, brand?: string) => {
    const query = new URLSearchParams();
    if (next === "brands") {
      query.set("view", "brands");
      query.set("brand", brand ?? brandParam ?? WEB_BRANDS[0]);
    } else if (next === "tui") {
      query.set("view", "tui");
      query.set("brand", brand ?? brandParam ?? TUI_BRANDS[0]);
    }
    setParams(query, { replace: true });
  };

  const webBrands = useMemo(
    () => (caps.length > 0 ? caps.filter((cap) => cap.kind !== "tui").map((cap) => cap.id) : WEB_BRANDS),
    [caps],
  );
  const tuiBrands = useMemo(
    () => (caps.length > 0 ? caps.filter((cap) => cap.kind === "tui").map((cap) => cap.id) : TUI_BRANDS),
    [caps],
  );
  const activeBrand = brandParam ?? (layer === "tui" ? tuiBrands[0] : webBrands[0]);

  return (
    <div className="page-with-sidebar">
      <nav className="sidebar-sub">
        <div>
          <div className="side-category">dsh 实例</div>
          <button className={`side-item${layer === "dsh" ? " selected" : ""}`} onClick={() => setLayer("dsh")}>
            <span className="side-icon"><Icon name="STADIA_CONTROLLER" size={20} /></span>
            <span className="side-text"><div className="side-title">实例列表</div></span>
          </button>
        </div>
        <div>
          <div className="side-category">第三方品牌</div>
          <button className={`side-item${layer === "brands" ? " selected" : ""}`} onClick={() => setLayer("brands")}>
            <span className="side-icon"><Icon name="PUBLIC" size={20} /></span>
            <span className="side-text"><div className="side-title">品牌实例</div></span>
          </button>
          <button className={`side-item${layer === "tui" ? " selected" : ""}`} onClick={() => setLayer("tui")}>
            <span className="side-icon"><Icon name="SCREENSHOT_MONITOR" size={20} /></span>
            <span className="side-text"><div className="side-title">TUI 品牌实例</div></span>
          </button>
        </div>
      </nav>
      <div className="sub-content">
        {layer === "dsh" ? (
          <DshLayer onNavigate={(id) => navigate(`/instances/${id}`)} />
        ) : (
          <BrandsView
            brands={layer === "tui" ? tuiBrands : webBrands}
            active={activeBrand ?? ""}
            capabilities={caps}
            tui={layer === "tui"}
            onTab={(brand) => setLayer(layer, brand)}
          />
        )}
        {layer === "dsh" && (
          <div className="card" style={{ maxHeight: 144, marginTop: 10 }}>
            <div className="comp-row">
              <button className="btn-tool" onClick={() => navigate("/download")}>
                <Icon name="ADD" size={20} /> 安装新实例
              </button>
              <button className="btn-tool" onClick={() => navigate("/download?pack=1")}>
                <Icon name="PACKAGE2" size={20} /> 安装整合包
              </button>
              <button className="btn-tool" onClick={() => navigate("/settings")}>
                <Icon name="SETTINGS" size={20} /> 全局设置
              </button>
            </div>
          </div>
        )}
        {store.guardMessage && layer === "dsh" && (
          <Hint kind="warning">{store.guardMessage}</Hint>
        )}
      </div>
    </div>
  );
}

// ------------------------------------------------------------------ dsh --

function DshLayer({ onNavigate }: { onNavigate: (id: string) => void }) {
  const store = useStore();
  const toast = useToast();
  const [query, setQuery] = useState("");
  const [searching, setSearching] = useState(false);
  const [installOpen, setInstallOpen] = useState(false);
  const [deleting, setDeleting] = useState<string | null>(null);
  const [renaming, setRenaming] = useState<string | null>(null);

  const filtered = store.dshInstances.filter(
    (instance) =>
      !query ||
      instance.id.toLowerCase().includes(query.toLowerCase()) ||
      instance.version.toLowerCase().includes(query.toLowerCase()),
  );

  const launch = async (ref: InstanceRef) => {
    const isRunning = running(ref.state);
    const error = isRunning ? await store.stop(ref) : await store.launch(ref);
    if (error) toast(error, true);
    setTimeout(() => void store.refreshInstances(), 300);
  };

  return (
    <div className="card">
      <div className="toolbar">
        {searching ? (
          <>
            <input
              className="input"
              placeholder="搜索实例…"
              value={query}
              onChange={(event) => setQuery(event.target.value)}
              autoFocus
              style={{ flex: 1 }}
            />
            <button className="icon-btn" onClick={() => { setSearching(false); setQuery(""); }}>
              <Icon name="CLOSE" size={20} />
            </button>
          </>
        ) : (
          <>
            <button className="icon-btn" title="刷新" onClick={() => void store.refreshInstances()}>
              <Icon name="REFRESH" size={20} />
            </button>
            <button className="icon-btn" title="搜索" onClick={() => setSearching(true)}>
              <Icon name="SEARCH" size={20} />
            </button>
            <div className="spacer" />
            <button className="btn-tool" onClick={() => setInstallOpen(true)}>
              <Icon name="ADD" size={18} /> 安装新实例
            </button>
          </>
        )}
      </div>
      <div className="list-body">
        {filtered.length === 0 && <div className="empty-state">尚无实例</div>}
        {filtered.map((instance) => {
          const ref = toRef(instance);
          const selected = store.current?.family === "dsh" && store.current.id === instance.id;
          const isRunning = running(instance.state);
          return (
            <div className="list-row" key={instance.id}>
              <button
                className={`radio${selected ? " checked" : ""}`}
                title="设为当前实例"
                onClick={() => store.selectCurrent(ref)}
              />
              <span className="side-icon"><Icon name="STADIA_CONTROLLER" size={24} /></span>
              <div className="row-text">
                <div className="row-title">{instance.id}</div>
                <div className="row-sub">
                  {instance.version} · {instance.homeMode} · 端口 {instance.port}
                </div>
              </div>
              <StateBadge state={instance.state} error={instance.error} />
              {instance.url && (
                <button className="icon-btn primary" title="打开网页" onClick={() => window.open(instance.url, "_blank")}>
                  <Icon name="OPEN_IN_NEW" size={20} />
                </button>
              )}
              <TerminalButton ref_={ref} compact />
              <button className="icon-btn primary" title={isRunning ? "停止" : "启动"} onClick={() => void launch(ref)}>
                <Icon name={isRunning ? "CANCEL" : "ROCKET_LAUNCH"} size={20} />
              </button>
              <MoreButton
                items={[
                  { label: "详情", icon: "INFO", onClick: () => onNavigate(instance.id) },
                  { label: "重命名", icon: "EDIT", onClick: () => setRenaming(instance.id) },
                  {
                    label: "删除", icon: "DELETE_FOREVER", danger: true,
                    onClick: () => setDeleting(instance.id),
                  },
                ]}
              />
            </div>
          );
        })}
      </div>
      {installOpen && <InstallInstanceDialog onClose={() => setInstallOpen(false)} />}
      {deleting && (
        <ConfirmDialog
          title="删除实例"
          message={`删除实例「${deleting}」？工作区与配置一并删除，不可恢复。`}
          confirmLabel="删除"
          danger
          onClose={() => setDeleting(null)}
          onConfirm={async () => {
            await api(`/api/instances/${encodeURIComponent(deleting)}`, { method: "DELETE" });
            toast("已删除");
            void store.refreshInstances();
          }}
        />
      )}
      {renaming && (
        <RenameDialog
          current={renaming}
          onClose={() => setRenaming(null)}
          onRename={async (name) => {
            await api(`/api/instances/${encodeURIComponent(renaming)}`, { method: "PATCH", body: { name } });
            toast("已重命名");
            void store.refreshInstances();
            setRenaming(null);
          }}
        />
      )}
    </div>
  );
}

export function StateBadge({ state, error }: { state: string; error?: string | null }) {
  const lower = state.toLowerCase();
  if (lower === "running") return <Tag>运行中</Tag>;
  if (lower === "starting" || lower === "installing") return <Tag>启动中</Tag>;
  if (lower === "failed" || lower === "error") return <span title={error ?? undefined}><Tag warn>失败</Tag></span>;
  return <Tag>已停止</Tag>;
}

export function RenameDialog({ current, onClose, onRename }: { current: string; onClose: () => void; onRename: (name: string) => Promise<void> }) {
  const [name, setName] = useState(current);
  return (
    <Dialog
      title="重命名"
      onClose={onClose}
      actions={[
        { label: "取消", onClick: onClose },
        { label: "确定", primary: true, onClick: () => onRename(name.trim()) },
      ]}
    >
      <input className="input" value={name} onChange={(event) => setName(event.target.value)} autoFocus />
    </Dialog>
  );
}

function InstallInstanceDialog({ onClose }: { onClose: () => void }) {
  const toast = useToast();
  const store = useStore();
  const [versions, setVersions] = useState<DshVersion[] | null>(null);
  const [version, setVersion] = useState("");
  const [name, setName] = useState("");
  const [busy, setBusy] = useState(false);

  useEffect(() => {
    api<{ versions: DshVersion[] }>("/api/versions")
      .then((body) => {
        const list = body.versions ?? [];
        setVersions(list);
        if (list.length > 0) setVersion(list[0].version);
      })
      .catch((error) => toast(error instanceof Error ? error.message : String(error), true));
  }, [toast]);

  return (
    <Dialog
      title="安装新实例"
      onClose={onClose}
      actions={[
        { label: "取消", onClick: onClose },
        {
          label: "创建",
          primary: true,
          disabled: !name.trim() || !version || busy,
          onClick: async () => {
            setBusy(true);
            try {
              await api("/api/instances", { body: { name: name.trim(), version } });
              toast("已开始安装");
              void store.refreshInstances();
              onClose();
            } catch (error) {
              toast(error instanceof Error ? error.message : String(error), true);
            } finally {
              setBusy(false);
            }
          },
        },
      ]}
    >
      <div className="comp-label" style={{ marginBottom: 4 }}>名称</div>
      <input className="input" value={name} onChange={(event) => setName(event.target.value)} placeholder="实例名称" autoFocus style={{ marginBottom: 12 }} />
      <div className="comp-label" style={{ marginBottom: 4 }}>版本</div>
      {versions == null ? <Spinner /> : (
        <select className="input" value={version} onChange={(event) => setVersion(event.target.value)}>
          {versions.map((entry) => (
            <option key={entry.version} value={entry.version}>
              {entry.version}（{entry.channel}）
            </option>
          ))}
        </select>
      )}
    </Dialog>
  );
}
