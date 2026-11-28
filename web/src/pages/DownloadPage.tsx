// ---------------------------------------------------------------------------
// Download page: the dsh version catalogue with filter and install actions.
// ---------------------------------------------------------------------------

import { useEffect, useState } from "react";
import { api } from "../api";
import { Icon } from "../icons";
import { useStore } from "../store";
import type { DshVersion } from "../types";
import { Dialog, Spinner, Tag, useToast } from "../ui";

export default function DownloadPage() {
  const toast = useToast();
  const store = useStore();
  const [versions, setVersions] = useState<DshVersion[] | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [filter, setFilter] = useState("");
  const [channel, setChannel] = useState("all");
  const [install, setInstall] = useState<DshVersion | null>(null);
  const [name, setName] = useState("");
  const [busy, setBusy] = useState(false);

  const load = (refresh = false) => {
    setError(null);
    api<{ versions: DshVersion[] }>(`/api/versions${refresh ? "?refresh=1" : ""}`)
      .then((body) => setVersions(body.versions ?? []))
      .catch((err) => setError(err instanceof Error ? err.message : String(err)));
  };

  useEffect(() => {
    load();
  }, []);

  const channels = ["all", ...Array.from(new Set((versions ?? []).map((entry) => entry.channel)))];
  const filtered = (versions ?? []).filter((entry) => {
    if (channel !== "all" && entry.channel !== channel) return false;
    return !filter || entry.version.toLowerCase().includes(filter.toLowerCase());
  });

  return (
    <div className="page-body overlay">
      <div className="card">
        <div className="comp-row">
          <div className="comp-sub" style={{ flex: "none" }}>名称</div>
          <input className="input" value={filter} onChange={(event) => setFilter(event.target.value)} placeholder="过滤版本…" />
          <select className="input" value={channel} onChange={(event) => setChannel(event.target.value)} style={{ maxWidth: 150 }}>
            <option value="all">全部类型</option>
            {channels.filter((item) => item !== "all").map((item) => (
              <option key={item} value={item}>{item}</option>
            ))}
          </select>
          <button className="btn-raised" onClick={() => load(true)}>
            <span style={{ marginRight: 4 }}><Icon name="REFRESH" size={16} /></span>刷新
          </button>
        </div>
        <div className="list-body">
          {versions == null && !error && <div style={{ padding: 24, textAlign: "center" }}><Spinner /></div>}
          {error && (
            <div className="empty-state" style={{ fontSize: 14 }}>
              {error} <button className="btn-border" onClick={() => load()}>重试</button>
            </div>
          )}
          {filtered.map((entry) => (
            <div className="list-row" key={entry.version}>
              <span className="side-icon"><Icon name="STADIA_CONTROLLER" size={24} /></span>
              <div className="row-text">
                <div className="row-title">{entry.version}</div>
                {entry.time && <div className="row-sub">{new Date(entry.time).toLocaleDateString()}</div>}
              </div>
              <Tag>{entry.channel}</Tag>
              {entry.installable === false && <Tag warn>不可安装</Tag>}
              <button className="icon-btn primary" title="安装为新实例" onClick={() => { setInstall(entry); setName(entry.version); }}>
                <Icon name="ADD" size={20} />
              </button>
            </div>
          ))}
          {versions != null && filtered.length === 0 && <div className="empty-state">没有匹配的版本</div>}
        </div>
      </div>
      {install && (
        <Dialog
          title={`安装 ${install.version}`}
          onClose={() => setInstall(null)}
          actions={[
            { label: "取消", onClick: () => setInstall(null) },
            {
              label: "创建",
              primary: true,
              disabled: !name.trim() || busy,
              onClick: async () => {
                setBusy(true);
                try {
                  await api("/api/instances", { body: { name: name.trim(), version: install.version } });
                  toast("已开始安装");
                  void store.refreshInstances();
                  setInstall(null);
                } catch (err) {
                  toast(err instanceof Error ? err.message : String(err), true);
                } finally {
                  setBusy(false);
                }
              },
            },
          ]}
        >
          <div className="comp-label" style={{ marginBottom: 4 }}>实例名称</div>
          <input className="input" value={name} onChange={(event) => setName(event.target.value)} autoFocus />
        </Dialog>
      )}
    </div>
  );
}
