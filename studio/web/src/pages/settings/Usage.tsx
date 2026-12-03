import { useEffect, useState } from "react";
import { api, fmtCents } from "../../api";
import { Card, Empty, Table, Td } from "../../components/ui";

// 用量（近 30 天）：按供应商/模型/类型聚合。
export default function Usage() {
  const [usage, setUsage] = useState<{
    totalCents: number;
    byProvider: { provider: string; model: string; kind: string; units: number; cents: number }[];
  } | null>(null);

  useEffect(() => {
    api
      .get<{ totalCents: number; byProvider: never[] }>("usage")
      .then((u) => setUsage(u as typeof usage))
      .catch(() => {});
  }, []);

  if (!usage) return null;
  return (
    <div className="stack-lg">
      <Card title="用量（近 30 天）">
        <div className="price text-xl">{fmtCents(usage.totalCents)}</div>
        {usage.byProvider.length === 0 ? (
          <Empty>还没有花销记录。</Empty>
        ) : (
          <Table>
            <tbody>
              {usage.byProvider.map((r, i) => (
                <tr key={i}>
                  <Td className="mono text-xs">
                    {r.provider}/{r.model}
                  </Td>
                  <Td className="dim text-xs">{r.kind}</Td>
                  <Td align="right" className="mono dim text-xs">
                    {r.units} {r.kind === "T2I" ? "张" : "次"}
                  </Td>
                  <Td align="right" className="price mono text-xs">
                    {fmtCents(r.cents)}
                  </Td>
                </tr>
              ))}
            </tbody>
          </Table>
        )}
      </Card>
    </div>
  );
}
