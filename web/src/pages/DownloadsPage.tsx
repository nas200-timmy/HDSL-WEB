import { useMemo, useState } from "react";
import { useNavigate } from "react-router-dom";
import { versionsApi } from "../api";
import type { VersionEntry } from "../api/instances";
import { useAsync, useDebounced } from "../lib/hooks";
import { useCurrentInstance } from "../state/current";
import { formatDateTime } from "../lib/format";
import { Badge, Button, Card, EmptyState, PageHeader, Spinner } from "../components/ui";
import { Icon } from "../components/Icon";

const CHANNELS = [
  ["all", "全部渠道"],
  ["latest", "latest"],
  ["release", "release"],
  ["rc", "rc"],
  ["nightly", "nightly"],
];

export function DownloadsPage() {
  const navigate = useNavigate();
  const current = useCurrentInstance();
  const versions = useAsync(() => versionsApi.list().then((r) => r.versions), []);
  const [query, setQuery] = useState("");
  const debounced = useDebounced(query);
  const [channel, setChannel] = useState("all");

  const installed = useMemo(
    () => new Set(current.instances.map((instance) => instance.version)),
    [current.instances],
  );

  const rows = useMemo(() => {
    const needle = debounced.trim().toLowerCase();
    return (versions.data ?? []).filter((item) => {
      if (channel !== "all" && item.channel !== channel) return false;
      return !needle || item.version.toLowerCase().includes(needle);
    });
  }, [versions.data, debounced, channel]);

  const create = (version: string) => {
    navigate(`/instances?create=1&version=${encodeURIComponent(version)}`);
  };

  return (
    <>
      <PageHeader
        title="下载"
        description="dsh 版本清单来自 npm；创建实例时再安装，不单独下载到某个目录。"
        actions={<Button variant="ghost" icon="refresh" loading={versions.loading} onClick={() => void versions.refresh()}>刷新</Button>}
      />

      <div className="download-layout">
        <Card bodyClassName="flush">
          <div className="toolbar">
            <div className="search-box">
              <Icon name="search" size={16} />
              <input
                className="input search-input"
                placeholder="按版本号搜索"
                value={query}
                onChange={(event) => setQuery(event.target.value)}
              />
            </div>
            <select className="input input-sm download-channel" value={channel} onChange={(event) => setChannel(event.target.value)}>
              {CHANNELS.map(([value, label]) => <option key={value} value={value}>{label}</option>)}
            </select>
            <div className="toolbar-meta">
              <Badge tone="muted">{rows.length} 个版本</Badge>
            </div>
          </div>

          {versions.loading && !versions.data ? (
            <Spinner label="读取版本清单…" />
          ) : versions.error ? (
            <EmptyState icon="error" title="版本清单读取失败" description={versions.error} action={<Button onClick={() => void versions.refresh()}>重试</Button>} />
          ) : rows.length === 0 ? (
            <EmptyState icon="download" title="没有匹配的版本" description="换个关键词或渠道再试。" />
          ) : (
            <div className="table-wrap">
              <table className="table download-table">
                <thead>
                  <tr>
                    <th>版本</th>
                    <th>渠道</th>
                    <th>发布时间</th>
                    <th>状态</th>
                    <th className="right">操作</th>
                  </tr>
                </thead>
                <tbody>
                  {rows.map((item: VersionEntry) => (
                    <tr key={item.version}>
                      <td>
                        <div className="cell-main">
                          <span className="list-icon"><Icon name="download" size={16} /></span>
                          <div>
                            <div className="cell-title mono">{item.version}</div>
                            {item.installable === false && <div className="cell-sub">这个版本不能直接安装</div>}
                          </div>
                        </div>
                      </td>
                      <td><Badge tone={item.channel === "latest" ? "accent" : "muted"}>{item.channel ?? "release"}</Badge></td>
                      <td className="muted">{item.time ? formatDateTime(item.time) : "—"}</td>
                      <td>{installed.has(item.version) ? <Badge tone="success">已有实例使用</Badge> : <Badge tone="muted">未安装</Badge>}</td>
                      <td>
                        <div className="row-actions">
                          <Button
                            variant={item.installable === false ? "ghost" : "tonal"}
                            size="sm"
                            icon="plus"
                            disabled={item.installable === false}
                            onClick={() => create(item.version)}
                          >
                            创建实例
                          </Button>
                        </div>
                      </td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          )}
        </Card>

        <div className="stack">
          <Card title="品牌版本" subtitle="Kimi Code、OpenCode、Claude Web 等按品牌共享构建">
            <p className="muted small">品牌版本在各自的品牌页里安装和切换，装一次所有实例共用。</p>
            <div className="settings-actions">
              <Button variant="tonal" icon="hexagon" onClick={() => navigate("/brands")}>打开品牌实例</Button>
            </div>
          </Card>
          <Card title="已有实例" subtitle={`${current.instances.length} 个`} bodyClassName="flush">
            {current.instances.length === 0 ? (
              <EmptyState icon="server" title="还没有实例" description="选一个版本创建第一个实例。" />
            ) : (
              <ul className="simple-list compact">
                {current.instances.map((instance) => (
                  <li key={instance.id}>
                    <div className="list-icon"><Icon name="server" size={16} /></div>
                    <div className="list-main">
                      <div className="list-title">{instance.name}</div>
                      <div className="list-sub"><span className="mono">{instance.version}</span><span>{instance.state}</span></div>
                    </div>
                  </li>
                ))}
              </ul>
            )}
          </Card>
        </div>
      </div>
    </>
  );
}
