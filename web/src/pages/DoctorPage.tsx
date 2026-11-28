// The health check page (GET /api/doctor): the real dsh doctor report,
// parsed into structured checks by the server.

import React, { useState } from "react";
import { doctorApi } from "../api";
import { ErrorNote, Spinner } from "../components/ui";

interface Check {
  id: string;
  name: string;
  status: string;
  detail?: string;
}

const STATUS_BADGE: Record<string, string> = {
  OK: "badge-ok",
  PASSED: "badge-ok",
  WARNING: "badge-warn",
  WARN: "badge-warn",
  FAILED: "badge-bad",
  ERROR: "badge-bad",
};

export function DoctorPage() {
  const [checks, setChecks] = useState<Check[] | null>(null);
  const [generatedAt, setGeneratedAt] = useState<string | null>(null);
  const [error, setError] = useState<unknown>(null);
  const [running, setRunning] = useState(false);

  const run = async () => {
    setRunning(true);
    setError(null);
    try {
      const answer = await doctorApi.run();
      setChecks(answer.checks ?? []);
      setGeneratedAt(answer.generatedAt ?? null);
    } catch (e) {
      setError(e);
    } finally {
      setRunning(false);
    }
  };

  return (
    <div className="page">
      <div className="page-head">
        <h1>体检</h1>
        <span className="spacer" />
        <button className="btn btn-primary" onClick={() => void run()} disabled={running}>
          {running ? "检查中…" : "运行体检"}
        </button>
      </div>
      {error != null && <ErrorNote error={error} onRetry={() => void run()} />}
      {running && !checks && <Spinner label="正在运行 dsh doctor（可能需要几十秒）…" />}

      {checks && (
        <>
          {generatedAt && <p className="hint">生成于 {generatedAt}</p>}
          <div className="table-wrap">
            <table className="table">
              <thead><tr><th>检查项</th><th>状态</th><th>详情</th></tr></thead>
              <tbody>
                {checks.map((check) => (
                  <tr key={check.id}>
                    <td>{check.name}</td>
                    <td>
                      <span className={`badge ${STATUS_BADGE[check.status?.toUpperCase()] ?? "badge-idle"}`}>
                        {check.status}
                      </span>
                    </td>
                    <td>{check.detail ? <pre style={{ margin: 0, whiteSpace: "pre-wrap" }}>{check.detail}</pre> : "—"}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        </>
      )}
    </div>
  );
}
