import { useEffect, useState } from "react";
import { api, Asset, fmtCents, newClientRequestId } from "../api";
import MaskEditor from "./MaskEditor";
import { Button, Field, Textarea, useToast } from "./ui";

// 检查器（§9.3 右栏）：满出血预览、提示词（可改）、等宽参数、血缘 ←/→、
// 重跑/重抽/导出/删除。
export default function Inspector({
  asset,
  onClose,
  onChanged,
  onOpen,
}: {
  asset: Asset;
  onClose: () => void;
  onChanged: () => void;
  onOpen: (id: string) => void;
}) {
  const toast = useToast();
  const [lineage, setLineage] = useState<{ parent: Asset | null; children: Asset[] }>({
    parent: null,
    children: [],
  });
  const [prompt, setPrompt] = useState(asset.prompt ?? "");
  const [maskOpen, setMaskOpen] = useState(false);
  const [similar, setSimilar] = useState<Asset[] | null>(null);

  useEffect(() => {
    setPrompt(asset.prompt ?? "");
    api
      .get<{ parent: Asset | null; children: Asset[] }>(`assets/${asset.id}/lineage`)
      .then(setLineage)
      .catch(() => {});
  }, [asset.id]);

  const params = (() => {
    try {
      return asset.paramsJson ? JSON.parse(asset.paramsJson) : {};
    } catch {
      return {};
    }
  })();

  // 同配方重跑 / 只改 seed 重抽（§5 关键点 3）：都带着血缘出去。
  const rerun = async (newSeed: boolean) => {
    try {
      await api.post("jobs", {
        kind: "T2I",
        provider: asset.provider ?? "placeholder",
        model: asset.model ?? "placeholder-1",
        params: {
          ...params,
          prompt,
          seed: newSeed ? -1 : params.seed ?? asset.seed ?? -1,
          parentAssetId: asset.id,
        },
        clientRequestId: newClientRequestId(),
        actor: "user",
      });
      toast("ok", newSeed ? "已入队（新 seed）" : "已入队（同配方）");
      onChanged();
    } catch (err) {
      toast("error", err instanceof Error ? err.message : "提交失败");
    }
  };

  return (
    <aside className="inspector">
      <div className="inspector-preview">
        <img src={`api/assets/${asset.id}/file`} alt={asset.prompt ?? ""} />
      </div>
      <div className="inspector-body">
        <Field label="提示词">
          <Textarea value={prompt} onChange={(e) => setPrompt(e.target.value)} rows={3} />
        </Field>
        <div className="mono dim text-xs stack-xs">
          <span>
            {asset.provider}/{asset.model}
          </span>
          {asset.seed != null && <span>seed {asset.seed}</span>}
          {asset.width != null && (
            <span>
              {asset.width}×{asset.height}
            </span>
          )}
          <span>
            {asset.source} · {asset.mime}
          </span>
        </div>

        {(lineage.parent || lineage.children.length > 0) && (
          <div>
            <span className="field-label">血缘</span>
            <div className="row-wrap">
              {lineage.parent && <Thumb asset={lineage.parent} label="←" onOpen={onOpen} />}
              {lineage.children.map((c) => (
                <Thumb key={c.id} asset={c} label="→" onOpen={onOpen} />
              ))}
            </div>
          </div>
        )}

        {similar && similar.length > 0 && (
          <div>
            <span className="field-label">相似图</span>
            <div className="row-wrap">
              {similar.map((s) => (
                <img
                  key={s.id}
                  src={`api/assets/${s.id}/thumb`}
                  onClick={() => onOpen(s.id)}
                  className="thumb-64"
                  alt=""
                />
              ))}
            </div>
          </div>
        )}

        <div className="row-wrap">
          <Button size="sm" onClick={() => rerun(false)}>
            重跑
          </Button>
          <Button size="sm" onClick={() => rerun(true)}>
            重抽
          </Button>
          <Button
            size="sm"
            onClick={async () => {
              try {
                await api.post("jobs/sweep", {
                  kind: "T2I",
                  provider: asset.provider ?? "placeholder",
                  model: asset.model ?? "placeholder-1",
                  params: { ...params, prompt },
                  seedFrom: (asset.seed ?? 0) + 1,
                  count: 4,
                  sweepId: newClientRequestId(),
                  actor: "user",
                });
                toast("ok", "已入队：seed 连扫 4 张");
              } catch (err) {
                toast("error", err instanceof Error ? err.message : "提交失败");
              }
            }}
          >
            扫 seed ×4
          </Button>
          <Button size="sm" onClick={() => setMaskOpen(true)}>
            局部重绘
          </Button>
          <Button
            size="sm"
            onClick={async () => {
              await api.post(`assets/${asset.id}/meta`, { favorite: !asset.favorite });
              onChanged();
            }}
          >
            {asset.favorite ? "取消收藏" : "收藏"}
          </Button>
          <Button
            size="sm"
            onClick={async () => {
              setSimilar(null);
              setSimilar(await api.get<Asset[]>(`assets/${asset.id}/similar`).catch(() => []));
            }}
          >
            找相似
          </Button>
          <Button size="sm" icon="upload" onClick={() => window.open(`api/export?ids=${asset.id}`, "_blank")}>
            导出
          </Button>
          <Button
            size="sm"
            variant="danger"
            icon="trash"
            onClick={async () => {
              await api.post(`assets/${asset.id}/delete`);
              toast("info", "已移入回收站");
              onClose();
              onChanged();
            }}
          >
            删除
          </Button>
        </div>
        <div className="text-xs">
          <EstimateLine asset={asset} prompt={prompt} params={params} />
        </div>
        <Button size="sm" variant="ghost" onClick={onClose} className="inspector-close">
          关闭
        </Button>
      </div>
      {maskOpen && (
        <MaskEditor asset={asset} onClose={() => setMaskOpen(false)} onSubmitted={onChanged} />
      )}
    </aside>
  );
}

function Thumb({
  asset,
  label,
  onOpen,
}: {
  asset: Asset;
  label: string;
  onOpen: (id: string) => void;
}) {
  return (
    <div className="thumb-wrap">
      <img
        src={`api/assets/${asset.id}/thumb`}
        onClick={() => onOpen(asset.id)}
        className="thumb-64"
        alt={asset.prompt ?? ""}
      />
      <span className="mono dim text-xxs">
        {label}
      </span>
    </div>
  );
}

function EstimateLine({
  asset,
  prompt,
  params,
}: {
  asset: Asset;
  prompt: string;
  params: Record<string, unknown>;
}) {
  const [cents, setCents] = useState<number | null>(null);
  useEffect(() => {
    api
      .post<{ cents: number }>("providers/estimate", {
        kind: "T2I",
        provider: asset.provider ?? "placeholder",
        model: asset.model ?? "placeholder-1",
        params: { ...params, prompt },
      })
      .then((r) => setCents(r.cents))
      .catch(() => setCents(null));
  }, [asset.id, prompt]);
  if (cents === null) return null;
  return <span className="price mono">重跑 ≈ {fmtCents(cents)}</span>;
}
