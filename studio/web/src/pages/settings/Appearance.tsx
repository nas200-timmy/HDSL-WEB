import { useEffect, useState } from "react";
import { Button, Card, useToast } from "../../components/ui";

// 外观：主题（暗房/纸）+ 登录页背景图（像面板一样的自定义背景）。
export default function Appearance() {
  const toast = useToast();
  const [hasBg, setHasBg] = useState(false);
  const [version, setVersion] = useState(Date.now());
  const [busy, setBusy] = useState(false);

  useEffect(() => {
    fetch("api/appearance/background", { credentials: "same-origin" })
      .then((r) => setHasBg(r.ok))
      .catch(() => setHasBg(false));
  }, []);

  const upload = async (file: File) => {
    setBusy(true);
    try {
      const form = new FormData();
      form.append("file", file);
      const r = await fetch("api/appearance/background", {
        method: "POST",
        body: form,
        credentials: "same-origin",
      });
      if (!r.ok) {
        const text = await r.text();
        let msg = "上传失败";
        try {
          msg = JSON.parse(text).message ?? msg;
        } catch {
          /* not json */
        }
        throw new Error(msg);
      }
      setHasBg(true);
      setVersion(Date.now());
      window.dispatchEvent(new Event("studio:appearance-changed"));
      toast("ok", "背景已更新（登录页与工作台共用）");
    } catch (e) {
      toast("error", e instanceof Error ? e.message : "上传失败");
    } finally {
      setBusy(false);
    }
  };

  const remove = async () => {
    setBusy(true);
    try {
      await fetch("api/appearance/remove", { method: "POST", credentials: "same-origin" });
      setHasBg(false);
      window.dispatchEvent(new Event("studio:appearance-changed"));
      toast("info", "已恢复内置插画");
    } catch {
      toast("error", "删除失败");
    } finally {
      setBusy(false);
    }
  };

  return (
    <div className="stack-lg">
      <Card
        title="登录页背景"
        desc="登录页与工作台共用：工作台会以半透明面板压在图上。建议用深色、留白的图；没上传时登录页用内置插画、工作台保持纯黑。"
      >
        <div className="stack">
          {hasBg ? (
            <img
              className="appearance-preview"
              src={`api/appearance/background?v=${version}`}
              alt="当前背景"
            />
          ) : (
            <div className="appearance-preview appearance-empty">当前使用内置插画</div>
          )}
          <div className="row">
            <label className="btn">
              <input
                type="file"
                accept="image/*"
                className="hidden"
                onChange={(e) => {
                  const f = e.target.files?.[0];
                  if (f) void upload(f);
                  e.currentTarget.value = "";
                }}
              />
              {busy ? "处理中…" : hasBg ? "更换图片" : "上传图片"}
            </label>
            {hasBg && (
              <Button variant="danger" busy={busy} onClick={remove}>
                恢复内置插画
              </Button>
            )}
          </div>
          <span className="dim text-xs">支持 JPEG / PNG / WebP / SVG，最大 12 MB。</span>
        </div>
      </Card>
    </div>
  );
}
