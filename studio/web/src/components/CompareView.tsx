import { Asset } from "../api";
import { Button } from "./ui";

// 对比视图（§9.7）：同配方不同 seed/模型并排，差异参数高亮——抽卡的核心工具。
export default function CompareView({
  assets,
  onClose,
}: {
  assets: Asset[];
  onClose: () => void;
}) {
  const rows: { label: string; get: (a: Asset) => string }[] = [
    { label: "seed", get: (a) => (a.seed != null ? String(a.seed) : "—") },
    { label: "模型", get: (a) => `${a.provider ?? "—"}/${a.model ?? "—"}` },
    { label: "尺寸", get: (a) => (a.width ? `${a.width}×${a.height}` : "—") },
    { label: "提示词", get: (a) => a.prompt ?? "—" },
    { label: "来源", get: (a) => a.source },
    { label: "主色", get: (a) => a.dominantColor ?? "—" },
  ];
  const differs = rows.map((r) => {
    const values = new Set(assets.map(r.get));
    return values.size > 1;
  });

  return (
    <div className="workbench">
      <div className="row mb-4">
        <span className="text-lg">对比 {assets.length} 张</span>
        <span className="spacer" />
        <Button onClick={onClose}>返回</Button>
      </div>
      <div
        style={{
          display: "grid",
          gridTemplateColumns: `repeat(${assets.length}, 1fr)`,
          gap: 2,
        }}
      >
        {assets.map((a) => (
          <img key={a.id} className="bleed" src={`api/assets/${a.id}/file`} alt="" />
        ))}
      </div>
      <table className="st-table mono mt-4">
        <tbody>
          {rows.map((r, i) => (
            <tr key={r.label}>
              <td className="dim text-xs w-80">
                {r.label}
              </td>
              {assets.map((a) => (
                <td
                  key={a.id}
                  className="text-xs"
                  style={{
                    // 差异高亮是工具，不是装饰
                    color: differs[i] ? "var(--st-accent)" : "var(--st-text-dim)",
                    maxWidth: 260,
                    overflow: "hidden",
                    textOverflow: "ellipsis",
                    whiteSpace: "nowrap",
                  }}
                >
                  {r.get(a)}
                </td>
              ))}
            </tr>
          ))}
        </tbody>
      </table>
    </div>
  );
}
