// The dsh instance list and the create dialog. Live state comes off the WS
// bus (`instance-state`, `instance-*` CRUD notices) with a REST refetch.

import React, { useCallback, useEffect, useState } from "react";
import { Link } from "react-router-dom";
import { instancesApi, versionsApi } from "../api";
import type { DshInstance } from "../api/types";
import {
  Empty, ErrorNote, Field, Modal, Progress, Spinner, StateBadge,
} from "../components/ui";
import { useToast } from "../state/toast";
import { useBusEvents } from "../state/gateway";
import { formatUptime } from "../lib/format";

interface VersionEntry {
  version: string;
  time?: string;
  channel?: string;
  installable?: boolean;
}

export function InstancesPage() {
  const toast = useToast();
  const [instances, setInstances] = useState<DshInstance[] | null>(null);
  const [error, setError] = useState<unknown>(null);
  const [creating, setCreating] = useState(false);

  const reload = useCallback(async () => {
    try {
      const answer = await instancesApi.list();
      setInstances(answer.instances);
      setError(null);
    } catch (e) {
      setError(e);
    }
  }, []);

  useEffect(() => { void reload(); }, [reload]);

  useBusEvents((event) => {
    const type = event.type;
    if (type === "instance-state" || type === "instance-created"
      || type === "instance-updated" || type === "instance-deleted") {
      void reload();
    }
  });

  const act = async (action: () => Promise<unknown>, okMessage: string) => {
    try {
      await action();
      toast.success(okMessage);
      await reload();
    } catch (e) {
      toast.error(e);
    }
  };

  return (
    <div className="page">
      <div className="page-head">
        <h1>dsh 实例</h1>
        <span className="spacer" />
        <button className="btn" onClick={() => void reload()}>刷新</button>
        <button className="btn btn-primary" onClick={() => setCreating(true)}>新建实例</button>
      </div>

      {error != null && <ErrorNote error={error} onRetry={() => void reload()} />}
      {!instances && !error && <Spinner label="加载实例…" />}

      {instances && instances.length === 0 && (
        <Empty>
          还没有 dsh 实例。点「新建实例」，创建即安装，装好即可启动。
        </Empty>
      )}

      <div className="cards">
        {instances?.map((instance) => (
          <div className="card" key={instance.id}>
            <div className="instance-card-title">
              <Link to={`/instances/${encodeURIComponent(instance.id)}`}>
                <strong>{instance.name}</strong>
              </Link>
              <StateBadge state={String(instance.state)} />
            </div>
            <div className="instance-meta">
              v{instance.version} · home {instance.homeMode} · 端口 {instance.port ?? "自动"}
              {instance.state === "RUNNING" && instance.uptimeSec != null
                ? ` · 已运行 ${formatUptime(instance.uptimeSec)}` : ""}
            </div>
            {instance.error && <p className="error-note">{instance.error}</p>}
            {instance.installProgress && instance.installProgress.state === "running" && (
              <Progress
                fraction={instance.installProgress.fraction}
                label={instance.installProgress.message ?? undefined}
              />
            )}
            <div className="card-actions">
              {(instance.state === "STOPPED" || instance.state === "FAILED") && (
                <button
                  className="btn btn-primary btn-sm"
                  onClick={() => void act(
                    () => instancesApi.launch(instance.id), `正在启动 ${instance.name}`)}
                >
                  启动
                </button>
              )}
              {(instance.state === "RUNNING" || instance.state === "STARTING") && (
                <>
                  <button
                    className="btn btn-sm"
                    onClick={() => void act(
                      async () => {
                        const answer = await instancesApi.open(instance.id);
                        window.open(answer.url, "_blank", "noopener");
                      }, "已在新标签页打开")
                    }
                  >
                    打开网页
                  </button>
                  <button
                    className="btn btn-sm"
                    onClick={() => void act(
                      () => instancesApi.stop(instance.id), `正在停止 ${instance.name}`)}
                  >
                    停止
                  </button>
                </>
              )}
              <Link className="btn btn-sm" to={`/instances/${encodeURIComponent(instance.id)}`}>
                详情
              </Link>
            </div>
          </div>
        ))}
      </div>

      {creating && (
        <CreateInstanceModal
          onClose={() => setCreating(false)}
          onCreated={async () => {
            setCreating(false);
            await reload();
          }}
        />
      )}
    </div>
  );
}

function CreateInstanceModal({ onClose, onCreated }: {
  onClose: () => void;
  onCreated: () => Promise<void>;
}) {
  const toast = useToast();
  const [versions, setVersions] = useState<VersionEntry[] | null>(null);
  const [loadError, setLoadError] = useState<unknown>(null);
  const [name, setName] = useState("");
  const [version, setVersion] = useState("");
  const [homeMode, setHomeMode] = useState("isolated");
  const [busy, setBusy] = useState(false);

  useEffect(() => {
    versionsApi.list()
      .then((answer) => {
        const body = answer as { versions?: VersionEntry[] };
        const list = Array.isArray(body.versions) ? body.versions : [];
        setVersions(list);
        const firstInstallable = list.find((entry) => entry.installable !== false);
        setVersion((firstInstallable ?? list[0])?.version ?? "");
      })
      .catch(setLoadError);
  }, []);

  const submit = async (event: React.FormEvent) => {
    event.preventDefault();
    setBusy(true);
    try {
      const answer = await instancesApi.create({
        name: name.trim(),
        version,
        homeMode: homeMode as "isolated" | "global" | "version_shared",
      });
      toast.success(`实例 ${answer.instance.name} 已创建，安装已开始`);
      await onCreated();
    } catch (e) {
      toast.error(e);
      setBusy(false);
    }
  };

  return (
    <Modal title="新建 dsh 实例" onClose={onClose}>
      {loadError != null && <ErrorNote error={loadError} />}
      <form onSubmit={submit}>
        <Field label="名称" hint="用于实例 id：字母、数字、连字符。">
          <input
            className="input"
            value={name}
            onChange={(e) => setName(e.target.value)}
            placeholder="例如 dev"
            required
            autoFocus
          />
        </Field>
        <Field label="版本">
          {!versions && !loadError ? (
            <Spinner label="正在从 npm 拉取版本列表…" />
          ) : (
            <select
              className="input"
              value={version}
              onChange={(e) => setVersion(e.target.value)}
              required
            >
              {(versions ?? []).map((entry) => (
                <option key={entry.version} value={entry.version} disabled={entry.installable === false}>
                  {entry.version}
                  {entry.channel && entry.channel !== "latest" ? ` (${entry.channel})` : ""}
                  {entry.installable === false ? " — 过旧，不可安装" : ""}
                </option>
              ))}
            </select>
          )}
        </Field>
        <Field label="DSH_HOME 模式" hint="isolated：实例独享一份 home；version_shared：同版本共用；global：全局一份。">
          <select className="input" value={homeMode} onChange={(e) => setHomeMode(e.target.value)}>
            <option value="isolated">isolated（独立）</option>
            <option value="version_shared">version_shared（同版本共享）</option>
            <option value="global">global（全局共享）</option>
          </select>
        </Field>
        <div className="modal-actions">
          <button type="button" className="btn" onClick={onClose}>取消</button>
          <button className="btn btn-primary" type="submit" disabled={busy || !name.trim() || !version}>
            {busy ? "创建中…" : "创建并安装"}
          </button>
        </div>
      </form>
    </Modal>
  );
}
