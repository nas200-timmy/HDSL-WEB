import { useCallback, useEffect, useState } from "react";
import { api } from "../api";
import type { JavaSourcesInfo } from "../api";
import { isElevationRequired, requestDeveloperPassword } from "../elevation";
import { toast } from "../store";
import type { BrandId, BrandSettings, BrandSourceChoice, BrandSourceProbe, BrandSourceState } from "../types";
import { errMsg } from "../utils";

type Kind = "pypi" | "python" | "archive" | "release";

interface Draft {
  preset: string;
  url: string;
}

interface SourceRowSpec {
  key: string;
  kind: Kind;
  brand?: BrandId;
  title: string;
  state: BrandSourceState;
}

const ORIGIN_LABEL: Record<string, string> = {
  setting: "面板设置",
  environment: "部署环境变量",
  default: "默认",
};

export function PackageSourcesCard() {
  const [brandData, setBrandData] = useState<BrandSettings | null>(null);
  const [javaData, setJavaData] = useState<JavaSourcesInfo | null>(null);
  const [drafts, setDrafts] = useState<Record<string, Draft>>({});
  const [javaPolicyDraft, setJavaPolicyDraft] = useState<string>("auto");
  const [loading, setLoading] = useState(true);
  const [saving, setSaving] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [probing, setProbing] = useState<Record<string, boolean>>({});
  const [probeText, setProbeText] = useState<Record<string, string>>({});

  const applyBrand = useCallback((next: BrandSettings) => {
    setBrandData(next);
    setDrafts({});
  }, []);

  const applyJava = useCallback((next: JavaSourcesInfo) => {
    setJavaData(next);
    setJavaPolicyDraft(next.policy || "auto");
  }, []);

  const load = useCallback(async () => {
    setLoading(true);
    setError(null);
    try {
      const [b, j] = await Promise.all([api.brandSettings(), api.mc.javaSources()]);
      applyBrand(b);
      applyJava(j);
    } catch (e) {
      setError(errMsg(e));
    } finally {
      setLoading(false);
    }
  }, [applyBrand, applyJava]);

  useEffect(() => {
    void load();
  }, [load]);

  const withElevation = useCallback(async <T,>(action: () => Promise<T>): Promise<T> => {
    try {
      return await action();
    } catch (e) {
      if (!isElevationRequired(e)) throw e;
      if (!(await requestDeveloperPassword())) throw e;
      return await action();
    }
  }, []);

  if (loading && !brandData) {
    return (
      <div className="card" style={{ padding: 16 }}>
        <span className="spinner" /> 正在读取其他下载源设置…
      </div>
    );
  }
  if (error && !brandData) {
    return (
      <div className="card" style={{ padding: 16 }}>
        <span className="form-error">下载源读取失败：{error}</span>
        <button className="btn btn-outline" style={{ marginLeft: 12 }} onClick={() => void load()}>
          重试
        </button>
      </div>
    );
  }
  if (!brandData) return null;

  const rows: SourceRowSpec[] = [
    { key: "pypi", kind: "pypi", title: "PyPI / uv 下载源", state: brandData.sources.pypi },
    { key: "python", kind: "python", title: "Python（CPython）预编译包源", state: brandData.sources.python },
    { key: "archive", kind: "archive", title: "版本源码归档源（codeload 形式）", state: brandData.sources.archive },
    ...Object.entries(brandData.sources.release).map(([id, st]) => ({
      key: `release:${id}`,
      kind: "release" as const,
      brand: id as BrandId,
      title: `品牌发行包源：${id}`,
      state: st,
    })),
  ];

  const draftOf = (row: SourceRowSpec): Draft =>
    drafts[row.key] ?? { preset: row.state.preset, url: row.state.url };

  const setDraft = (key: string, patch: Partial<Draft>) => {
    setDrafts((cur) => ({ ...cur, [key]: { ...(cur[key] ?? { preset: "", url: "" }), ...patch } }));
  };

  const isDirty =
    Object.keys(drafts).length > 0 ||
    (javaData != null && javaPolicyDraft !== (javaData.policy || "auto"));

  const probeRow = async (row: SourceRowSpec) => {
    const d = draftOf(row);
    const chosen = row.state.presets.find((p) => p.id === d.preset);
    const target = d.preset === "custom" ? d.url.trim() : (chosen?.url || row.state.effective);
    setProbing((p) => ({ ...p, [row.key]: true }));
    try {
      const r: BrandSourceProbe = await withElevation(() =>
        api.probeBrandSource(row.kind, row.brand, target || undefined),
      );
      setProbeText((p) => ({
        ...p,
        [row.key]: r.ok ? `可用 · ${r.millis} ms` : `失败（${r.error ?? r.status ?? "无响应"}）`,
      }));
    } catch (e) {
      setProbeText((p) => ({ ...p, [row.key]: `失败：${errMsg(e)}` }));
    } finally {
      setProbing((p) => ({ ...p, [row.key]: false }));
    }
  };

  const save = async () => {
    setSaving(true);
    try {
      await withElevation(async () => {
        const choices: Record<string, BrandSourceChoice> = {};
        for (const row of rows) {
          const d = draftOf(row);
          choices[row.key] = d.preset === "custom" ? { preset: "custom", url: d.url.trim() } : { preset: d.preset };
        }
        const release: Record<string, BrandSourceChoice> = {};
        for (const row of rows) {
          if (row.kind === "release" && row.brand) release[row.brand] = choices[row.key];
        }
        const nextBrand = await api.setBrandSources({
          pypi: choices.pypi,
          python: choices.python,
          archive: choices.archive,
          release,
        });
        applyBrand(nextBrand);
        if (javaData && javaPolicyDraft !== javaData.policy) {
          const nextJava = await api.mc.setJavaSourcePolicy(javaPolicyDraft);
          applyJava(nextJava);
        }
      });
      toast("success", "下载源已保存，对新下载任务生效");
    } catch (e) {
      toast("error", `保存下载源失败：${errMsg(e)}`);
    } finally {
      setSaving(false);
    }
  };

  const probeJava = async () => {
    setProbing((p) => ({ ...p, java: true }));
    try {
      const next = await api.mc.probeJavaSources();
      applyJava(next);
    } catch (e) {
      toast("error", `JDK 源测速失败：${errMsg(e)}`);
    } finally {
      setProbing((p) => ({ ...p, java: false }));
    }
  };

  return (
    <div className="card" style={{ marginTop: 16 }}>
      <div className="comp-row" style={{ fontWeight: 500 }}>
        <span>包与工具链下载源</span>
        <span style={{ fontSize: 12, fontWeight: 400, color: "var(--monet-on-surface-variant)" }}>
          默认优先国内镜像；均可在此切换官方源、指定镜像或自定义地址
        </span>
      </div>

      {rows.map((row) => {
        const d = draftOf(row);
        const chosen = row.state.presets.find((p) => p.id === d.preset);
        return (
          <div key={row.key} style={{ borderTop: "1px solid var(--monet-border, #e5e2eb)", paddingTop: 8, marginTop: 8 }}>
            <div className="comp-row">
              <span className="comp-label">{row.title}</span>
              <span className="comp-value">
                <select
                  className="input"
                  style={{ minWidth: 200, fontWeight: 400 }}
                  value={d.preset}
                  onChange={(e) => setDraft(row.key, { preset: e.target.value })}
                  disabled={saving}
                >
                  {row.state.presets.map((p) => (
                    <option key={p.id} value={p.id}>
                      {p.label}
                    </option>
                  ))}
                  <option value="custom">自定义…</option>
                </select>
              </span>
            </div>
            {d.preset === "custom" && (
              <div className="comp-row">
                <span className="comp-label">自定义地址</span>
                <span className="comp-value">
                  <input
                    className="input"
                    style={{ width: "100%", maxWidth: 460, fontWeight: 400 }}
                    value={d.url}
                    onChange={(e) => setDraft(row.key, { url: e.target.value })}
                    placeholder="https://mirror.example.com/path"
                    disabled={saving}
                  />
                </span>
              </div>
            )}
            <div className="comp-row">
              <span className="comp-label">当前生效</span>
              <span className="comp-value" style={{ fontSize: 12, flexDirection: "column", alignItems: "flex-start", gap: 4 }}>
                <span>
                  <span className="tag plain">{ORIGIN_LABEL[row.state.source] ?? row.state.source}</span>{" "}
                  <span className="mono">{row.state.effective}</span>
                </span>
                {chosen?.note && (
                  <span style={{ color: "var(--monet-on-surface-variant)" }}>{chosen.note}</span>
                )}
              </span>
            </div>
            <div className="comp-row">
              <span className="comp-label">测速</span>
              <span className="comp-value" style={{ display: "flex", alignItems: "center", gap: 8, flexWrap: "wrap" }}>
                <button
                  className="btn btn-outline"
                  disabled={!!probing[row.key] || saving}
                  onClick={() => void probeRow(row)}
                >
                  {probing[row.key] ? "测速中…" : "测当前选中的源"}
                </button>
                {probeText[row.key] && (
                  <span style={{ fontSize: 12, color: "var(--monet-on-surface-variant)" }}>{probeText[row.key]}</span>
                )}
              </span>
            </div>
          </div>
        );
      })}

      {javaData && (
        <div style={{ borderTop: "1px solid var(--monet-border, #e5e2eb)", paddingTop: 10, marginTop: 10 }}>
          <div className="comp-row">
            <span className="comp-label">JDK 源（Temurin / OpenJDK）</span>
            <span className="comp-value">
              <select
                className="input"
                style={{ minWidth: 230, fontWeight: 400 }}
                value={javaPolicyDraft}
                onChange={(e) => setJavaPolicyDraft(e.target.value)}
                disabled={saving}
              >
                <option value="auto">自动测速（国内镜像优先，默认）</option>
                <option value="official">官方源（GitHub Adoptium / java.net）</option>
                {javaData.sources
                  .filter((s) => s.id !== "auto" && s.id !== "official")
                  .map((s) => (
                    <option key={s.id} value={s.id}>
                      {s.label}（{s.vendors.join(" / ")}）
                    </option>
                  ))}
              </select>
            </span>
          </div>
          <div className="comp-row">
            <span className="comp-label">说明</span>
            <span className="comp-value" style={{ fontSize: 12, color: "var(--monet-on-surface-variant)", flexDirection: "column", alignItems: "flex-start", gap: 4 }}>
              <span>
                发行商元数据与 SHA-256 仍来自官方接口，镜像只替换包体下载地址（temurin 走清华 Adoptium，openjdk 走华为云 OpenJDK）。
              </span>
              {javaData.sources
                .filter((s) => s.id !== "official")
                .map((s) => (
                  <span key={s.id}>
                    {s.label}：{s.ok === undefined ? "未测速" : s.ok ? `可用 ${Math.round(s.speedKBps ?? 0)} KB/s` : `不可用${s.error ? `（${s.error}）` : ""}`}
                  </span>
                ))}
            </span>
          </div>
          <div className="comp-row">
            <span className="comp-label">JDK 测速</span>
            <span className="comp-value">
              <button className="btn btn-outline" disabled={!!probing.java} onClick={() => void probeJava()}>
                {probing.java ? "测速中…" : "实测各 JDK 源下载速度"}
              </button>
            </span>
          </div>
        </div>
      )}

      <div className="comp-row" style={{ paddingTop: 12 }}>
        <span className="comp-label" />
        <span className="comp-value" style={{ display: "flex", alignItems: "center", gap: 10 }}>
          <button className="btn btn-raised" disabled={saving || !isDirty} onClick={() => void save()}>
            {saving ? "保存中…" : "保存下载源设置"}
          </button>
          {isDirty && (
            <button
              className="btn btn-text"
              disabled={saving}
              onClick={() => {
                setDrafts({});
                if (javaData) setJavaPolicyDraft(javaData.policy || "auto");
              }}
            >
              撤销未保存改动
            </button>
          )}
        </span>
      </div>
    </div>
  );
}
