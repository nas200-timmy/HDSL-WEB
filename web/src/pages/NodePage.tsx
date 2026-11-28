// The Node.js toolchain page (GET /api/node): the system probe, managed
// runtimes, major-line channels and who consumes what.

import React, { useEffect, useState } from "react";
import { nodeApi, type NodePage as NodePageData } from "../api/node";
import { ErrorNote, Spinner } from "../components/ui";
import { useToast } from "../state/toast";

export function NodePage() {
  const toast = useToast();
  const [data, setData] = useState<NodePageData | null>(null);
  const [error, setError] = useState<unknown>(null);

  const reload = () => {
    nodeApi.page().then(setData).catch(setError);
  };
  useEffect(reload, []);

  const act = async (action: () => Promise<unknown>, message: string) => {
    try {
      await action();
      toast.success(message);
      reload();
    } catch (e) {
      toast.error(e);
    }
  };

  return (
    <div className="page">
      <div className="page-head">
        <h1>Node.js</h1>
        <span className="spacer" />
        <button className="btn" onClick={reload}>刷新</button>
      </div>
      {error != null && <ErrorNote error={error} onRetry={reload} />}
      {!data && !error && <Spinner label="探测 Node 环境…" />}

      {data && (
        <>
          <div className="cards">
            <div className="card">
              <h2>系统 Node</h2>
              <pre className="log-view" style={{ height: "auto", minHeight: 60 }}>
                {JSON.stringify(data.system ?? "（系统上没有可用的 Node）", null, 2)}
              </pre>
            </div>
            <div className="card">
              <h2>版本要求 / 默认</h2>
              <dl className="kv">
                <dt>要求</dt><dd><code>{JSON.stringify(data.requirement)}</code></dd>
                <dt>默认选择</dt><dd><code>{data.default ?? "auto"}</code></dd>
              </dl>
            </div>
          </div>

          <h2 style={{ margin: "18px 0 8px" }}>大版本线</h2>
          <div className="cards">
            {(data.channels ?? []).map((channel, index) => {
              const entry = channel as Record<string, unknown>;
              const major = String(entry.major ?? entry.version ?? index);
              return (
                <div className="card" key={major}>
                  <h2>Node {major}</h2>
                  <dl className="kv">
                    {Object.entries(entry).filter(([key]) => key !== "major").slice(0, 6).map(([key, value]) => (
                      <React.Fragment key={key}>
                        <dt>{key}</dt><dd>{JSON.stringify(value)}</dd>
                      </React.Fragment>
                    ))}
                  </dl>
                  <div className="card-actions">
                    <button
                      className="btn btn-sm"
                      onClick={() => void act(
                        () => nodeApi.install(String(entry.latest ?? major)), "安装任务已提交")}
                    >
                      安装
                    </button>
                    <button
                      className="btn btn-sm"
                      onClick={() => void act(() => nodeApi.setDefault(major), `默认已切到 ${major}`)}
                    >
                      设为默认
                    </button>
                  </div>
                </div>
              );
            })}
          </div>

          <h2 style={{ margin: "18px 0 8px" }}>已安装的托管运行时</h2>
          <div className="table-wrap">
            <table className="table">
              <thead><tr><th>版本</th><th>状态</th><th /></tr></thead>
              <tbody>
                {(data.runtimes ?? []).map((runtime, index) => {
                  const entry = runtime as Record<string, unknown>;
                  const version = String(entry.version ?? index);
                  return (
                    <tr key={version}>
                      <td><code>{version}</code></td>
                      <td>
                        {entry.disabled
                          ? <span className="badge badge-bad">已禁用</span>
                          : <span className="badge badge-ok">可用</span>}
                        {String(data.default ?? "") === version && (
                          <span className="badge badge-idle" style={{ marginLeft: 6 }}>默认</span>
                        )}
                      </td>
                      <td>
                        <div className="row-tight">
                          <button
                            className="btn btn-sm"
                            onClick={() => void act(
                              () => nodeApi.setDisabled(version, !entry.disabled),
                              entry.disabled ? "已恢复参与自动选择" : "已从自动选择中排除")}
                          >
                            {entry.disabled ? "启用" : "禁用"}
                          </button>
                          <button
                            className="btn btn-sm btn-danger"
                            onClick={() => void act(
                              () => nodeApi.uninstall(version), "已卸载")}
                          >
                            卸载
                          </button>
                        </div>
                      </td>
                    </tr>
                  );
                })}
              </tbody>
            </table>
          </div>

          {(data.consumers ?? []).length > 0 && (
            <>
              <h2 style={{ margin: "18px 0 8px" }}>使用方</h2>
              <pre className="log-view" style={{ height: "auto" }}>
                {JSON.stringify(data.consumers, null, 2)}
              </pre>
            </>
          )}
        </>
      )}
    </div>
  );
}
