// The runtime-environment ledger (GET /api/bootstrap): what the panel can
// provide on a minimal image, what is missing and what an install would
// fetch. Installing is always an explicit click; progress is a task.

import React, { useEffect, useState } from "react";
import { Link } from "react-router-dom";
import { bootstrapApi } from "../api";
import { ErrorNote, Spinner } from "../components/ui";
import { useToast } from "../state/toast";

interface Bundle {
  id?: string;
  label?: string;
  name?: string;
  state?: string;
  detail?: string;
  why?: string;
  missing?: unknown;
  source?: unknown;
  target?: unknown;
  [key: string]: unknown;
}

export function RuntimePage() {
  const toast = useToast();
  const [data, setData] = useState<{ bundles?: Bundle[]; [key: string]: unknown } | null>(null);
  const [error, setError] = useState<unknown>(null);

  const reload = () => {
    bootstrapApi.page()
      .then((answer) => setData(answer as { bundles?: Bundle[] }))
      .catch(setError);
  };
  useEffect(reload, []);

  return (
    <div className="page">
      <div className="page-head">
        <h1>运行环境</h1>
        <span className="hint">极简镜像里缺什么、从哪来、落到哪，都在这张账本上。</span>
        <span className="spacer" />
        <button className="btn" onClick={reload}>刷新</button>
      </div>
      {error != null && <ErrorNote error={error} onRetry={reload} />}
      {!data && !error && <Spinner label="检查运行环境…" />}

      {data && (
        <>
          {(data.bundles ?? []).length === 0 && (
            <div className="card"><p className="hint">当前环境没有缺失项。</p></div>
          )}
          <div className="cards">
            {(data.bundles ?? []).map((bundle, index) => {
              const id = String(bundle.id ?? bundle.name ?? index);
              return (
                <div className="card" key={id}>
                  <h2>{String(bundle.label ?? bundle.name ?? id)}</h2>
                  <div className="row-tight" style={{ marginBottom: 6 }}>
                    <span className={`badge ${bundle.state === "ready" ? "badge-ok"
                      : bundle.state === "missing" ? "badge-bad" : "badge-idle"}`}>
                      {String(bundle.state ?? "—")}
                    </span>
                  </div>
                  {bundle.detail && <p className="hint">{String(bundle.detail)}</p>}
                  {bundle.why && <p className="hint">{String(bundle.why)}</p>}
                  {(bundle.missing != null || bundle.source != null || bundle.target != null) && (
                    <dl className="kv">
                      <dt>缺失</dt><dd><code>{JSON.stringify(bundle.missing ?? [])}</code></dd>
                      <dt>来源</dt><dd><code>{JSON.stringify(bundle.source ?? "—")}</code></dd>
                      <dt>落点</dt><dd><code>{JSON.stringify(bundle.target ?? "—")}</code></dd>
                    </dl>
                  )}
                  <div className="card-actions">
                    <button
                      className="btn btn-primary btn-sm"
                      disabled={bundle.state === "ready"}
                      onClick={async () => {
                        try {
                          const answer = await bootstrapApi.install(id);
                          toast.success(`安装任务已提交（${answer.taskId}）`);
                        } catch (e) {
                          toast.error(e);
                        }
                      }}
                    >
                      安装
                    </button>
                    <Link className="btn btn-sm" to="/tasks">任务进度</Link>
                  </div>
                </div>
              );
            })}
          </div>
          {data.catalog && (
            <details style={{ marginTop: 14 }}>
              <summary className="hint">目录原始数据（catalog）</summary>
              <pre className="log-view" style={{ height: 300 }}>{JSON.stringify(data.catalog, null, 2)}</pre>
            </details>
          )}
        </>
      )}
    </div>
  );
}
