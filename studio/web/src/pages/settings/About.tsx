import { useEffect, useState } from "react";
import { api } from "../../api";
import { Card } from "../../components/ui";

// 关于：版本、部署形态、许可证。
export default function About() {
  const [manifest, setManifest] = useState<Record<string, unknown> | null>(null);

  useEffect(() => {
    api.get<Record<string, unknown>>("manifest").then(setManifest).catch(() => {});
  }, []);

  return (
    <div className="stack-lg">
      <Card title="关于">
        <div className="stack">
          {manifest && (
            <>
              <div className="row-between">
                <span className="dim text-sm">版本</span>
                <span className="mono">{String(manifest.version)}</span>
              </div>
              <div className="row-between">
                <span className="dim text-sm">模式</span>
                <span className="mono">{String(manifest.mode)}</span>
              </div>
            </>
          )}
          <div className="row-between">
            <span className="dim text-sm">许可证</span>
            <span>GPL-3.0-or-later</span>
          </div>
          <p className="dim text-xs m0">设计契约 docs/studio.md · 数据都在本实例</p>
        </div>
      </Card>
    </div>
  );
}
