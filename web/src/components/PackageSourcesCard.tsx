import { useCallback, useEffect, useState } from "react";
import { api, type JavaSourcesInfo, type NodeStatus } from "../api";
import { isElevationRequired, requestDeveloperPassword } from "../elevation";
import { toast } from "../store";
import type { BrandId, BrandSettings, BrandSourceChoice, BrandSourceProbe, BrandSourceState } from "../types";
import { errMsg } from "../utils";

type Kind = "pypi" | "python" | "archive" | "release";

interface Draft {
  preset: string;
  url: string;
}

interface RowSpec {
  key: string;
  kind: Kind;
  brand?: BrandId;
  title: string;
  state: BrandSourceState;
}

const ORIGIN_LABEL: Record<string, string> = {
  setting: "面板设置",
  environment: "环境变量",
  default: "默认",
};

const NODE_PRESETS: { id: string; label: string; note: string }[] = [
  { id: "mirror", label: "npmmirror（国内，默认）", note: "国内 npm 镜像站分发的 Node 二进制包" },
  { id: "official", label: "Node.js 官方", note: "nodejs.org 海外官方分发" },
  { id: "unofficial-mirror", label: "npmmirror musl 专用镜像", note: "国内镜像站分发的 unofficial-builds musl 构建" },
  { id: "unofficial", label: "unofficial-builds（海外）", note: "musl 构建的海外发布站，网络受限时较慢" },
];

export function PackageSourcesCard({ showNpmLink = false }: { showNpmLink?: boolean }) {
  const [brandData, setBrandData] = useState<BrandSettings | null>(null);
  const [nodeData, setNodeData] = useState<NodeStatus | null>(null);
  const [javaData, setJavaData] = useState<JavaSourcesInfo | null>(null);
  const [npmText, setNpmText] = useState("");
  const [drafts, setDrafts] = useState<Record<string, Draft>>({});
  const [nodeDraft, setNodeDraft] = useState("mirror");
  const [javaDraft, setJavaDraft] = useState("auto");
  const [measured, setMeasured] = useState<Record<string, Record<string, BrandSourceProbe>>>({});
  const [loading, setLoading] = useState(true);
  const [saving, setSaving] = useState(false);
  const [loadError, setLoadError] = useState<string | null>(null);
  const [probing, setProbing] = useState<Record<string, boolean>>({});

  const load = useCallback(async () => {
    setLoading(true);
    setLoadError(null);
    try {
      const [b, n, j] = await Promise.all([
        api.brandSettings(),
        api.nodeStatus().catch(() => null),
        api.mc.javaSources(),
      ]);
      setBrandData(b);
      setNodeData(n);
      setJavaData(j);
      setDrafts({});
      setNodeDraft(n?.source || "mirror");
      setJavaDraft(j.policy || "auto");
      setMeasured({});
      if (showNpmLink) {
        try {
          const reg = await api.getRegistry();
          setNpmText(reg.effective || reg.registry || "");
        } catch {
          setNpmText("见「设置 → 下载源」");
        }
      }
    } catch (e) {
      setLoadError(errMsg(e));
    } finally {
      setLoading(false);
    }
  }, [showNpmLink]);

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
        <span className="spinner" /> 正在读取下载源设置…
      </div>
    );
  }

  if (loadError && !brandData) {
    return (
      <div className="card" style={{ padding: 16 }}>
        <span className="form-error">下载源读取失败：{loadError}</span>
        <button className="btn btn-outline" style={{ marginLeft: 12 }} onClick={() => void load()}>
          重试
        </button>
      </div>
    );
  }

  if (!brandData) return null;

  const rows: RowSpec[] = [
    { key: "pypi", kind: "pypi", title: "PyPI / uv 下载源", state: brandData.sources.pypi },
    { key: "python", kind: "python", title: "Python（CPython）预编译包源", state: brandData.sources.python },
    { key: "archive", kind: "archive", title: "版本源码归档源（codeload 形式）", state: brandData.sources.archive },
  ];
  for (const [id, st] of Object.entries(brandData.sources.release)) {
    rows.push({ key: `release:${id}`, kind: "release", brand: id as BrandId, title: `品牌发行包源：${id}`, state: st });
  }

  const draftOf = (row: RowSpec): Draft =>
    drafts[row.key] ?? { preset: row.state.preset, url: row.state.url };

  const setDraft = (key: string, patch: Partial<Draft>) => {
    setDrafts((cur) => {
      const prev = cur[key] ?? { preset: "", url: "" };
      return { ...cur, [key]: { ...prev, ...patch } };
    });
  };

  const nodeCurrent = nodeData?.source || "mirror";
  const javaCurrent = javaData?.policy || "auto";
  const isDirty =
    Object.keys(drafts).length > 0 ||
    (nodeData != null && nodeDraft !== nodeCurrent) ||
    (javaData != null && javaDraft !== javaCurrent);

  const probeRow = async (row: RowSpec) => {
    setProbing((p) => ({ ...p, [row.key]: true }));
    try {
      const results = await withElevation(() =>
        Promise.all(
          row.state.presets.map(async (preset): Promise<{ id: string; probe: BrandSourceProbe } | null> => {
            const target = preset.url || row.state.effective;
            if (!target) return null;
            try {
              const probe = await api.probeBrandSource(row.kind, row.brand, target);
              return { id: preset.id, probe };
            } catch {
              return null;
            }
          }),
        ),
      );
      const got: Record<string, BrandSourceProbe> = {};
      for (const item of results) {
        if (item) got[item.id] = item.probe;
      }
      setMeasured((m) => ({ ...m, [row.key]: got }));
      if (Object.keys(got).length === 0) toast("error", "没有可测的地址：请先选预设或填写自定义地址");
    } catch (e) {
      toast("error", `测速失败：${errMsg(e)}`);
    } finally {
      setProbing((p) => ({ ...p, [row.key]: false }));
    }
  };

  const fastestLabel = (row: RowSpec): string | null => {
    const m = measured[row.key];
    if (!m) return null;
    let bestId = "";
    let bestMs = 0;
    for (const [id, p] of Object.entries(m)) {
      if (!p.ok) continue;
      if (!bestId || p.millis < bestMs) {
        bestId = id;
        bestMs = p.millis;
      }
    }
    if (!bestId) return null;
    const label = row.state.presets.find((x) => x.id === bestId)?.label ?? bestId;
    return `${label}（${bestMs} ms）`;
  };

  const save = async () => {
    setSaving(true);
    try {
      await withElevation(async () => {
        const choice = (row: RowSpec): BrandSourceChoice => {
          const d = draftOf(row);
          return d.preset === "custom" ? { preset: "custom", url: d.url.trim() } : { preset: d.preset };
        };
        const byKey: Record<string, BrandSourceChoice> = {};
        const release: Record<string, BrandSourceChoice> = {};
        for (const r of rows) {
          byKey[r.key] = choice(r);
          if (r.kind === "release" && r.brand) release[r.brand] = byKey[r.key];
        }
        await api.setBrandSources({
          pypi: byKey.pypi,
          python: byKey.python,
          archive: byKey.archive,
          release,
        });
        if (nodeData && nodeDraft !== nodeCurrent) {
          await api.nodeSetSource(nodeDraft);
        }
        if (javaData && javaDraft !== javaCurrent) {
          await api.mc.setJavaSourcePolicy(javaDraft);
        }
      });
      toast("success", "下载源已保存，对下一次安装/下载生效");
      await load();
    } catch (e) {
      toast("error", `保存下载源失败：${errMsg(e)}`);
      await load();
    } finally {
      setSaving(false);
    }
  };

  const probeJava = async () => {
    setProbing((p) => ({ ...p, java: true }));
    try {
      const next = await api.mc.probeJavaSources();
      setJavaData(next);
    } catch (e) {
      toast("error", `JDK 源测速失败：${errMsg(e)}`);
    } finally {
      setProbing((p) => ({ ...p, java: false }));
    }
  };

  const nodeNote = NODE_PRESETS.find((p) => p.id === nodeDraft)?.note ?? "";

  return (
    <>
      {showNpmLink && (
        <div className="card">
          <div className="comp-row">
            <span className="comp-label">npm 包源</span>
            <span className="comp-value mono" style={{ fontSize: 12, wordBreak: "break-all" }}>
              {npmText || "见「设置 → 下载源」"}
            </span>
          </div>
          <div style={{ padding: "4px 8px 0" }}>
            <a className="btn btn-text" href="settings?tab=download-source">
              去「设置 → 下载源」修改 npm 源与出站证书 →
            </a>
          </div>
        </div>
      )}

      <div className="card">
        <div className="comp-row">
          <span className="comp-label">下载源</span>
          <span className="comp-value" style={{ fontSize: 12, color: "var(--monet-on-surface-variant)" }}>
            默认优先国内镜像；PyPI / Python / 源码归档 / Release / Node / JDK 都在这里统一设置
          </span>
        </div>
        <p style={{ fontSize: 12, color: "var(--monet-on-surface-variant)", padding: "4px 8px 0", lineHeight: 1.6 }}>
          点「测速各候选源」会从面板这台机器实测该行所有候选，最快的标「推荐」；保存后从下一张安装/下载任务开始生效。
        </p>
      </div>

      {rows.map((row) => {
        const d = draftOf(row);
        const m = measured[row.key] ?? {};
        const fastest = fastestLabel(row);
        const chosen = row.state.presets.find((p) => p.id === d.preset);
        return (
          <div className="card" key={row.key}>
            <div className="comp-row">
              <span className="comp-label">{row.title}</span>
              <span className="comp-value">
                <span className="tag plain">{ORIGIN_LABEL[row.state.source] ?? row.state.source}</span>
              </span>
            </div>
            <div className="comp-row">
              <span className="comp-label">当前生效</span>
              <span className="comp-value mono" style={{ fontSize: 12, wordBreak: "break-all" }}>
                {row.state.effective || "—"}
              </span>
            </div>
            <div className="comp-row">
              <span className="comp-label">选择</span>
              <span className="comp-value" style={{ flexDirection: "column", alignItems: "flex-start", gap: 4 }}>
                <select
                  className="input"
                  style={{ minWidth: 240, fontWeight: 400 }}
                  value={d.preset}
                  disabled={saving}
                  onChange={(e) => setDraft(row.key, { preset: e.target.value })}
                >
                  {row.state.presets.map((p) => (
                    <option key={p.id} value={p.id}>
                      {p.label}{m[p.id] ? ` · ${m[p.id].ok ? `${m[p.id].millis} ms` : "不可用"}` : ""}
                    </option>
                  ))}
                  <option value="custom">自定义地址…</option>
                </select>
                {chosen?.note && (
                  <span style={{ fontSize: 12, color: "var(--monet-on-surface-variant)" }}>{chosen.note}</span>
                )}
              </span>
            </div>
            {d.preset === "custom" && (
              <div className="comp-row">
                <span className="comp-label">自定义地址</span>
                <span className="comp-value">
                  <input
                    className="input"
                    style={{ flex: 1, minWidth: 0, fontWeight: 400 }}
                    value={d.url}
                    onChange={(e) => setDraft(row.key, { url: e.target.value })}
                    placeholder="https://mirror.example.com/path"
                    disabled={saving}
                  />
                </span>
              </div>
            )}
            <div style={{ display: "flex", flexWrap: "wrap", gap: 8, alignItems: "center", paddingTop: 8 }}>
              <button className="btn btn-outline" disabled={!!probing[row.key] || saving} onClick={() => void probeRow(row)}>
                {probing[row.key] ? "测速中…" : "测速各候选源"}
              </button>
              {fastest && <span className="tag running">推荐：{fastest}</span>}
            </div>
          </div>
        );
      })}

      {nodeData && (
        <div className="card">
          <div className="comp-row">
            <span className="comp-label">Node.js 下载源</span>
            <span className="comp-value">
              <select
                className="input"
                style={{ minWidth: 250, fontWeight: 400 }}
                value={nodeDraft}
                disabled={saving}
                onChange={(e) => setNodeDraft(e.target.value)}
              >
                {NODE_PRESETS.map((p) => (
                  <option key={p.id} value={p.id}>{p.label}</option>
                ))}
              </select>
            </span>
          </div>
          <p style={{ fontSize: 12, color: "var(--monet-on-surface-variant)", padding: "4px 8px 0", lineHeight: 1.6 }}>
            {nodeNote}；保存后对「不指定来源的新安装与频道更新」生效。musl（Alpine）平台会自动匹配 musl 构建并在国内/海外 musl 源之间回退。
          </p>
        </div>
      )}

      {javaData && (
        <div className="card">
          <div className="comp-row">
            <span className="comp-label">JDK 源（Temurin / OpenJDK）</span>
            <span className="comp-value">
              <select
                className="input"
                style={{ minWidth: 230, fontWeight: 400 }}
                value={javaDraft}
                disabled={saving}
                onChange={(e) => setJavaDraft(e.target.value)}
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
          <p style={{ fontSize: 12, color: "var(--monet-on-surface-variant)", padding: "4px 8px 0", lineHeight: 1.6 }}>
            Temurin 国内走清华 Adoptium、OpenJDK 国内走华为云；版本目录与 SHA-256 仍来自官方接口，镜像只替换包体地址。
          </p>
          {javaData.sources
            .filter((s) => s.id !== "official")
            .map((s) => (
              <div className="comp-row" key={s.id}>
                <span className="comp-label">{s.label}</span>
                <span className="comp-value" style={{ fontSize: 12 }}>
                  {s.ok === undefined ? "尚未测速" : s.ok ? `可用 · 约 ${Math.round(s.speedKBps ?? 0)} KB/s` : `不可用${s.error ? `（${s.error}）` : ""}`}
                </span>
              </div>
            ))}
          <div style={{ paddingTop: 6 }}>
            <button className="btn btn-outline" disabled={!!probing.java} onClick={() => void probeJava()}>
              {probing.java ? "测速中…" : "实测各 JDK 源下载速度"}
            </button>
          </div>
        </div>
      )}

      <div className="card">
        <div className="comp-row">
          <span className="comp-label">原生 Git 源（含 musl）</span>
          <span className="comp-value" style={{ fontSize: 12, color: "var(--monet-on-surface-variant)" }}>
            Windows 固定 MinGit；musl 自动从国内 Alpine 源（清华 → 阿里云 → 官方 CDN）取包并内置依赖库；glibc Linux 用固定发行包自动测速镜像。
          </span>
        </div>
      </div>

      <div style={{ display: "flex", gap: 8, alignItems: "center", flexWrap: "wrap", padding: "4px 4px 8px" }}>
        <button className="btn btn-raised" disabled={saving || !isDirty} onClick={() => void save()}>
          {saving ? "保存中…" : "保存全部下载源"}
        </button>
        {isDirty && (
          <button
            className="btn btn-text"
            disabled={saving}
            onClick={() => {
              setDrafts({});
              setNodeDraft(nodeCurrent);
              setJavaDraft(javaCurrent);
            }}
          >
            撤销未保存改动
          </button>
        )}
      </div>
    </>
  );
}
