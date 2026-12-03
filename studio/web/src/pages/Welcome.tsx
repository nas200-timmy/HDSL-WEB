import { useState } from "react";
import { useNavigate } from "react-router-dom";
import { api, newClientRequestId } from "../api";
import { BrandPage, Button, Field, Input } from "../components/ui";

// 首次向导（§9.6）：配 key → 测连通 → 跑第一张图。每步可跳过。
export default function Welcome() {
  const navigate = useNavigate();
  const [step, setStep] = useState(0);
  const [llmKey, setLlmKey] = useState("");
  const [mediaKey, setMediaKey] = useState("");
  const [message, setMessage] = useState("");
  const [busy, setBusy] = useState(false);

  const saveLlm = async () => {
    if (!llmKey.trim()) return;
    await api.post("llm/keys", { profile: "deepseek", key: llmKey.trim() }).catch(() => {});
    const r = await api
      .post<{ ok: boolean; latencyMs: number }>("llm/test", { profile: "deepseek" })
      .catch((e) => ({ ok: false, latencyMs: 0, error: e.message }) as never);
    setMessage(r.ok ? `语言模型连通正常（${r.latencyMs}ms）` : "key 已存，测试没过——稍后可在设置页重试");
  };

  const saveMedia = async () => {
    if (!mediaKey.trim()) return;
    await api
      .post("providers/keys", { provider: "siliconflow", key: mediaKey.trim() })
      .catch(() => {});
    setMessage("媒体 key 已存");
  };

  const firstRun = async () => {
    setBusy(true);
    try {
      await api.post("jobs", {
        kind: "T2I",
        provider: "placeholder",
        model: "placeholder-1",
        params: {
          prompt: "一间亮着暖光的深夜咖啡店橱窗，胶片质感",
          size: "1024x1024",
          n: 1,
        },
        clientRequestId: newClientRequestId(),
        actor: "user",
      });
      setMessage("演示占位图已入队——它不会调用真实模型；配好媒体 key 后可在创作页选真模型。");
    } finally {
      setBusy(false);
    }
  };

  const steps = ["语言模型", "媒体供应商", "第一张图"];

  return (
    <BrandPage>
      <div className="step-track">
        {steps.map((s, i) => (
          <span key={s} className={i === step ? "is-current" : undefined}>
            {i + 1}. {s}
          </span>
        ))}
      </div>

      {step === 0 && (
        <>
          <p className="dim text-sm measure m0">
            agent 模式需要一个语言模型（DeepSeek / 千问 / GLM）。没有也能用「直接生成」。
          </p>
          <Field label="DeepSeek API key" hint="只进不出">
            <Input
              type="password"
              value={llmKey}
              onChange={(e) => setLlmKey(e.target.value)}
            />
          </Field>
          <div className="row">
            <Button variant="primary" onClick={saveLlm} disabled={!llmKey.trim()}>
              保存并测试
            </Button>
            <Button variant="ghost" onClick={() => setStep(1)}>
              跳过
            </Button>
          </div>
        </>
      )}

      {step === 1 && (
        <>
          <p className="dim text-sm measure m0">
            出图默认用内置的 placeholder 演示供应商（不要 key）。有 siliconflow key 就加上，
            立刻换成真模型。
          </p>
          <Field label="siliconflow API key" hint="可跳过">
            <Input
              type="password"
              value={mediaKey}
              onChange={(e) => setMediaKey(e.target.value)}
            />
          </Field>
          <div className="row">
            <Button variant="primary" onClick={saveMedia} disabled={!mediaKey.trim()}>
              保存
            </Button>
            <Button variant="ghost" onClick={() => setStep(2)}>
              跳过
            </Button>
          </div>
        </>
      )}

      {step === 2 && (
        <>
          <p className="dim text-sm measure m0">
            用 placeholder 跑第一张，验证整条链路：入队 → 生成 → 进素材库。
          </p>
          <div className="row">
            <Button variant="primary" busy={busy} onClick={firstRun}>
              跑第一张图
            </Button>
            <Button variant="ghost" onClick={() => navigate("/", { replace: true })}>
              完成
            </Button>
          </div>
        </>
      )}

      {message && <div className="dim text-xs">{message}</div>}
    </BrandPage>
  );
}
