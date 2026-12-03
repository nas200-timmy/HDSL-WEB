import { useEffect, useRef, useState } from "react";
import { api, Asset, newClientRequestId } from "../api";
import { Button, Input, useToast } from "./ui";

// 最小 mask 重绘（§2.1 P0）：双层画布——底图在下、透明涂抹层在上；
// 导出时涂抹层按原图坐标系重采样成 mask PNG（白色=重绘区）（§11）。
export default function MaskEditor({
  asset,
  onClose,
  onSubmitted,
}: {
  asset: Asset;
  onClose: () => void;
  onSubmitted: () => void;
}) {
  const toast = useToast();
  const maskRef = useRef<HTMLCanvasElement>(null);
  const [img, setImg] = useState<HTMLImageElement | null>(null);
  const [prompt, setPrompt] = useState("");
  const [brush, setBrush] = useState(28);
  const painting = useRef(false);
  const [dirty, setDirty] = useState(false);
  const [busy, setBusy] = useState(false);

  useEffect(() => {
    const image = new Image();
    image.src = `api/assets/${asset.id}/file`;
    image.onload = () => setImg(image);
  }, [asset.id]);

  const scale = img ? Math.min(1, 560 / img.naturalWidth) : 1;
  const viewW = img ? Math.round(img.naturalWidth * scale) : 0;
  const viewH = img ? Math.round(img.naturalHeight * scale) : 0;

  const paintAt = (e: React.PointerEvent) => {
    if (!painting.current) return;
    const canvas = maskRef.current!;
    const rect = canvas.getBoundingClientRect();
    const ctx = canvas.getContext("2d")!;
    ctx.fillStyle = "rgba(200, 69, 44, 0.55)"; // 涂抹区：朱红半透明
    ctx.beginPath();
    ctx.arc(e.clientX - rect.left, e.clientY - rect.top, brush / 2, 0, Math.PI * 2);
    ctx.fill();
    setDirty(true);
  };

  const clearMask = () => {
    const canvas = maskRef.current;
    if (!canvas) return;
    canvas.getContext("2d")!.clearRect(0, 0, canvas.width, canvas.height);
    setDirty(false);
  };

  const submit = async () => {
    if (!img || !prompt.trim()) return;
    setBusy(true);
    try {
      // mask 按原图坐标系导出（与显示缩放无关）
      const view = maskRef.current!;
      const mask = document.createElement("canvas");
      mask.width = img.naturalWidth;
      mask.height = img.naturalHeight;
      const mctx = mask.getContext("2d")!;
      mctx.fillStyle = "#000";
      mctx.fillRect(0, 0, mask.width, mask.height);
      mctx.globalCompositeOperation = "source-over";
      mctx.drawImage(view, 0, 0, mask.width, mask.height);
      // 涂抹层是不透明红→白转换：把非黑像素洗白
      const data = mctx.getImageData(0, 0, mask.width, mask.height);
      for (let i = 0; i < data.data.length; i += 4) {
        if (data.data[i] + data.data[i + 1] + data.data[i + 2] > 30) {
          data.data[i] = 255;
          data.data[i + 1] = 255;
          data.data[i + 2] = 255;
        }
      }
      mctx.putImageData(data, 0, 0);
      const maskPngBase64 = mask.toDataURL("image/png").split(",")[1];

      await api.post("jobs", {
        kind: "INPAINT",
        provider: "placeholder",
        model: "placeholder-inpaint",
        params: {
          imageAssetId: asset.id,
          maskPngBase64,
          prompt: prompt.trim(),
          parentAssetId: asset.id, // 血缘：重绘产物是底图的子代
        },
        clientRequestId: newClientRequestId(),
        actor: "user",
      });
      toast("ok", "已入队，完成后作为该图的子代进素材库");
      onSubmitted();
      setTimeout(onClose, 800);
    } catch (err) {
      toast("error", err instanceof Error ? err.message : "提交失败");
      setBusy(false);
    }
  };

  return (
    <div className="dialog-backdrop" onClick={onClose}>
      <div className="popover dialog dialog-wide" onClick={(e) => e.stopPropagation()}>
        <div className="dim text-xs">涂抹要重绘的区域</div>
        <div style={{ position: "relative", width: viewW, height: viewH }}>
          {img && (
            <img
              src={`api/assets/${asset.id}/file`}
              width={viewW}
              height={viewH}
              style={{ display: "block", userSelect: "none", pointerEvents: "none" }}
              alt=""
            />
          )}
          <canvas
            ref={maskRef}
            width={viewW}
            height={viewH}
            style={{ position: "absolute", inset: 0, cursor: "crosshair", touchAction: "none" }}
            onPointerDown={(e) => {
              painting.current = true;
              paintAt(e);
            }}
            onPointerMove={paintAt}
            onPointerUp={() => (painting.current = false)}
            onPointerLeave={() => (painting.current = false)}
          />
        </div>
        <div className="row">
          <label className="dim text-xs row">
            笔刷
            <input
              type="range"
              min={10}
              max={80}
              value={brush}
              onChange={(e) => setBrush(Number(e.target.value))}
            />
          </label>
          <Button size="sm" onClick={clearMask} disabled={!dirty}>
            清除涂抹
          </Button>
        </div>
        <Input
          placeholder="这块区域重绘成什么？"
          value={prompt}
          onChange={(e) => setPrompt(e.target.value)}
        />
        <div className="dialog-actions">
          <Button onClick={onClose}>取消</Button>
          <Button variant="primary" busy={busy} onClick={submit} disabled={!prompt.trim() || !dirty}>
            重绘
          </Button>
        </div>
      </div>
    </div>
  );
}
