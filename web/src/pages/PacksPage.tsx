// Modpacks (GET /api/packs/market): the community index, install into a new
// instance, and .dspack upload. Build-script approvals park on the tasks page.

import React, { useEffect, useRef, useState } from "react";
import { Link } from "react-router-dom";
import { packsApi } from "../api";
import { Empty, ErrorNote, Spinner } from "../components/ui";
import { useToast } from "../state/toast";

interface PackEntry {
  id?: string;
  name?: string;
  summary?: string;
  author?: string;
  downloads?: number;
  [key: string]: unknown;
}

export function PacksPage() {
  const toast = useToast();
  const [market, setMarket] = useState<PackEntry[] | null>(null);
  const [error, setError] = useState<unknown>(null);
  const [query, setQuery] = useState("");
  const fileRef = useRef<HTMLInputElement | null>(null);

  const reload = (refresh = false) => {
    packsApi.market(refresh)
      .then((answer) => {
        const body = answer as Record<string, unknown>;
        const list = body.packs ?? body.items ?? body.market ?? [];
        setMarket(Array.isArray(list) ? list as PackEntry[] : []);
      })
      .catch(setError);
  };
  useEffect(() => reload(), []);

  const filtered = (market ?? []).filter((pack) =>
    !query || JSON.stringify(pack).toLowerCase().includes(query.toLowerCase()));

  return (
    <div className="page">
      <div className="page-head">
        <h1>整合包</h1>
        <span className="spacer" />
        <input
          className="input"
          style={{ maxWidth: 240 }}
          placeholder="筛选…"
          value={query}
          onChange={(e) => setQuery(e.target.value)}
        />
        <button className="btn" onClick={() => reload(true)}>刷新目录</button>
        <button className="btn" onClick={() => fileRef.current?.click()}>上传 .dspack</button>
        <input
          ref={fileRef}
          type="file"
          accept=".dspack,.tgz"
          style={{ display: "none" }}
          onChange={async (event) => {
            const file = event.target.files?.[0];
            event.target.value = "";
            if (!file) return;
            try {
              const answer = await packsApi.upload(file);
              toast.success(`上传安装任务已提交（${answer.taskId}），见「任务」页`);
            } catch (e) {
              toast.error(e);
            }
          }}
        />
      </div>

      {error != null && <ErrorNote error={error} onRetry={() => reload()} />}
      {!market && !error && <Spinner label="拉取整合包目录…" />}
      {market && market.length === 0 && <Empty>目录为空或拉取失败。</Empty>}

      <div className="cards">
        {filtered.slice(0, 60).map((pack, index) => {
          const id = String(pack.id ?? pack.name ?? index);
          return (
            <div className="card" key={id}>
              <h2>{String(pack.name ?? id)}</h2>
              {pack.summary && <p className="hint">{String(pack.summary)}</p>}
              <dl className="kv">
                {pack.author ? <><dt>作者</dt><dd>{String(pack.author)}</dd></> : null}
                {pack.downloads != null ? <><dt>下载</dt><dd>{String(pack.downloads)}</dd></> : null}
              </dl>
              <div className="card-actions">
                <button
                  className="btn btn-sm btn-primary"
                  onClick={async () => {
                    try {
                      const answer = await packsApi.install(id);
                      toast.success(`安装任务已提交（${answer.taskId}）`);
                    } catch (e) {
                      toast.error(e);
                    }
                  }}
                >
                  安装为新实例
                </button>
              </div>
            </div>
          );
        })}
      </div>
      {filtered.length > 60 && (
        <p className="hint">仅显示前 60 个结果，请用筛选缩小范围。任务进度见 <Link to="/tasks">任务</Link>。</p>
      )}
    </div>
  );
}
