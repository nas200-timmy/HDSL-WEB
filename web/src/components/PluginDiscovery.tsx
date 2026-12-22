import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import { api } from "../api";
import { seedTasks, toast } from "../store";
import type { PluginCatalogItem } from "../types";
import { errMsg } from "../utils";
import { ExtensionFillIcon, SearchIcon } from "./icons";

/// 一页画多少张卡。目录有 15000 多条，全渲染会把页面卡死；分页比虚拟滚动便宜得多，
/// 而且"加载更多"本来就是这个场景想要的交互。
const PAGE_SIZE = 24;

/// 目录分类的中文词表，抄自 catalogue 的 `categories`（en/zh）。
/// 改目录时同步这一份；查不到的键按原样显示，不隐藏条目。
const CATEGORY_LABELS: Record<string, string> = {
  agi: "AGI 架构探索",
  ui: "UI 增强",
  usage: "用量与计费",
  theme: "主题与外观",
  model: "模型与账号接入",
  identity: "身份与通信",
  session: "会话与消息",
  memory: "记忆",
  tools: "工具与能力",
  wsl: "WSL 与 Windows 互操作",
  browser: "浏览器与网页",
  vision: "视觉与多模态",
  voice: "语音与音频",
  docs: "文档与渲染",
  skill: "技能包",
  workflow: "工作流与自动化",
  git: "Git 与代码评审",
  notify: "通知与集成",
  dev: "开发与运行时",
  security: "安全与权限",
  remote: "远程与移动端",
  market: "插件市场与管理",
  fun: "娱乐",
};

interface FitAnswer {
  fit: string;
  requiresDsh?: string;
  version?: string;
  reason?: string;
}

interface Props {
  instanceId: string;
  instanceVersion: string;
  /** 已装的包名，用来把按钮换成「已装」 */
  installed: string[];
}

/// 每个条目按目录钉的版本装：`包名@版本`，可复现，也才能在卡片上写出装的是哪一版。
export function specOf(plugin: PluginCatalogItem): string | null {
  if (!plugin.npm) {
    return null;
  }
  return plugin.version ? `${plugin.npm}@${plugin.version}` : plugin.npm;
}

/// 插件市场页（页签原叫「发现」）：浏览社区目录并装进这个实例。
///
/// 兼容性是**可见即判定**：目录 JSON 里没有 `engines`，真实来源是 registry 的包文档，
/// 所以只问当前画出来的这一页，服务端按包缓存。没判出来（`unknown`）的照常显示并标注
/// "未声明"——市场的做法一样，藏起来只会让人以为没有这个插件。
export function PluginDiscovery({ instanceId, instanceVersion, installed }: Props) {
  const [catalog, setCatalog] = useState<PluginCatalogItem[] | null>(null);
  /// 面板 jar 自带的第一方插件：不经过 registry，离线可用，所以单独列在最上面。
  const [firstParty, setFirstParty] = useState<{ packageName: string; version: string }[]>([]);
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState<string | null>(null);
  /// 目录自己带的生成日期；用来在页面上说清"看到的是哪天的"
  const [updated, setUpdated] = useState<string | null>(null);
  const [query, setQuery] = useState("");
  const [category, setCategory] = useState("");
  const [hideIncompatible, setHideIncompatible] = useState(true);
  const [limit, setLimit] = useState(PAGE_SIZE);
  const [fits, setFits] = useState<Record<string, FitAnswer>>({});
  const [busy, setBusy] = useState<string | null>(null);
  /// 滚动容器：目录页是 flex:1 的固定高度区域，内容再多也得自己滚，
  /// 不然会被外层 `.page-content { overflow: hidden }` 裁掉，只剩头几行。
  const scrollRef = useRef<HTMLDivElement | null>(null);

  const load = useCallback(async (refresh = false) => {
    setLoading(true);
    setError(null);
    try {
      const r = await api.pluginCatalog(refresh);
      setCatalog(r.plugins ?? []);
      setUpdated(r.updated ?? null);
    } catch (e) {
      setError(errMsg(e));
    } finally {
      setLoading(false);
    }
  }, []);

  useEffect(() => {
    void load();
    void api
      .firstPartyPlugins()
      .then((r) => setFirstParty(r.plugins ?? []))
      .catch(() => setFirstParty([]));
  }, [load]);

  const installFirstParty = async (packageName: string) => {
    setBusy(packageName);
    try {
      const r = await api.installFirstPartyPlugin(instanceId, packageName);
      void seedTasks();
      toast("success", `已提交「${packageName}」的安装任务（${r.taskId}）`);
    } catch (e) {
      toast("error", `安装失败：${errMsg(e)}`);
    } finally {
      setBusy(null);
    }
  };

  const installedSet = useMemo(() => new Set(installed), [installed]);

  const categories = useMemo(() => {
    const keys = new Set<string>();
    for (const plugin of catalog ?? []) {
      if (plugin.category) {
        keys.add(plugin.category);
      }
    }
    return Array.from(keys).sort((a, b) => (CATEGORY_LABELS[a] ?? a).localeCompare(CATEGORY_LABELS[b] ?? b));
  }, [catalog]);

  /// 默认按下载量降序：没有人工推荐之后，使用量是唯一不自欺的质量信号。
  const ordered = useMemo(() => {
    return [...(catalog ?? [])].sort((a, b) => (b.downloads ?? 0) - (a.downloads ?? 0));
  }, [catalog]);

  const filtered = useMemo(() => {
    const q = query.trim().toLowerCase();
    return ordered.filter((plugin) => {
      if (category && plugin.category !== category) {
        return false;
      }
      if (q) {
        const haystack = [plugin.name, plugin.npm ?? "", plugin.description, plugin.descriptionZh ?? ""]
          .join("\n")
          .toLowerCase();
        if (!haystack.includes(q)) {
          return false;
        }
      }
      if (hideIncompatible) {
        const spec = specOf(plugin);
        const answer = spec ? fits[spec] : undefined;
        if (answer && answer.fit === "not") {
          return false;
        }
      }
      return true;
    });
  }, [ordered, query, category, hideIncompatible, fits]);

  const page = useMemo(() => filtered.slice(0, limit), [filtered, limit]);

  // 可见即判定：只问这一页里还没判过的，一次一批，最多 40 条。
  useEffect(() => {
    const missing: string[] = [];
    for (const plugin of page) {
      const spec = specOf(plugin);
      if (spec && !fits[spec]) {
        missing.push(spec);
      }
    }
    if (missing.length === 0) {
      return;
    }
    let cancelled = false;
    void (async () => {
      try {
        const r = await api.pluginFits(instanceId, missing.slice(0, 40));
        if (!cancelled) {
          setFits((current) => ({ ...current, ...r.fits }));
        }
      } catch {
        // 判定失败不是错误：卡片照常显示，只是没有兼容徽章。
      }
    })();
    return () => {
      cancelled = true;
    };
  }, [page, fits, instanceId]);

  /// 滚到接近底部就再放一页：一万六千条目录，靠一次次点「加载更多」不现实。
  const handleScroll = () => {
    const el = scrollRef.current;
    if (!el || loading) {
      return;
    }
    if (el.scrollHeight - el.scrollTop - el.clientHeight < 600) {
      setLimit((n) => {
        const next = Math.min(n + PAGE_SIZE, filtered.length);
        return next === n ? n : next;
      });
    }
  };

  const install = async (plugin: PluginCatalogItem) => {
    const spec = specOf(plugin);
    if (!spec) {
      toast("info", "这条只有仓库地址，面板还不能直接装");
      return;
    }
    setBusy(spec);
    try {
      const r = await api.installPlugins(instanceId, [spec]);
      void seedTasks();
      toast("success", `已提交「${plugin.name}」的安装任务（${r.taskId}）`);
    } catch (e) {
      toast("error", `安装失败：${errMsg(e)}`);
    } finally {
      setBusy(null);
    }
  };

  return (
    <div style={{ display: "flex", flexDirection: "column", gap: 10, flex: 1, minHeight: 0 }}>
      <div className="card filter-bar" style={{ flexWrap: "wrap", gap: 8 }}>
        <span className="filter-label">搜索</span>
        <input
          className="input"
          placeholder="名称、包名或描述"
          value={query}
          onChange={(e) => {
            setQuery(e.target.value);
            setLimit(PAGE_SIZE);
          }}
        />
        <span className="filter-label">分类</span>
        <select
          className="input"
          value={category}
          onChange={(e) => {
            setCategory(e.target.value);
            setLimit(PAGE_SIZE);
          }}
        >
          <option value="">全部</option>
          {categories.map((key) => (
            <option key={key} value={key}>
              {CATEGORY_LABELS[key] ?? key}
            </option>
          ))}
        </select>
        <label className="check-line" style={{ fontSize: 12 }}>
          <input
            type="checkbox"
            checked={hideIncompatible}
            onChange={(e) => {
              setHideIncompatible(e.target.checked);
              setLimit(PAGE_SIZE);
            }}
          />
          只看能装的（dsh {instanceVersion}）
        </label>
        {updated && (
          <span style={{ fontSize: 12, color: "var(--monet-on-surface-variant)" }}>目录更新于 {updated}</span>
        )}
        <span className="spacer" />
        <button className="tool-btn ripple-host" disabled={loading} onClick={() => void load(true)}>
          <SearchIcon size={18} />
          {loading ? "刷新中…" : "刷新目录"}
        </button>
      </div>

      {firstParty.length > 0 && (
        <div className="card" style={{ display: "flex", alignItems: "center", gap: 8, padding: 10, flexWrap: "wrap" }}>
          <span style={{ fontSize: 12, fontWeight: 600 }}>面板自带（离线可用）</span>
          {firstParty.map((plugin) => (
            <button
              key={plugin.packageName}
              className="btn btn-outline ripple-host"
              style={{ height: 26 }}
              disabled={installedSet.has(plugin.packageName) || busy === plugin.packageName}
              onClick={() => void installFirstParty(plugin.packageName)}
            >
              {installedSet.has(plugin.packageName)
                ? `已装 ${plugin.version}`
                : `安装 ${plugin.packageName.split("/").pop()} ${plugin.version}`}
            </button>
          ))}
        </div>
      )}

      <div
        ref={scrollRef}
        onScroll={handleScroll}
        className="scroll-hover"
        style={{
          flex: 1,
          minHeight: 0,
          overflowY: "auto",
          display: "flex",
          flexDirection: "column",
          gap: 10,
          paddingRight: 2,
        }}
      >
      {loading && !catalog ? (
        <>
          <div
            style={{
              display: "flex",
              alignItems: "center",
              gap: 8,
              padding: "0 4px",
              fontSize: 12,
              color: "var(--monet-on-surface-variant)",
            }}
          >
            <span className="spinner" />
            正在拉取插件目录（约 20 MB；首次或过期后要十几秒到几十秒，缓存命中时立刻返回）…
          </div>
          <div
            className="card"
            style={{ display: "grid", gridTemplateColumns: "repeat(auto-fill, minmax(260px, 1fr))", gap: 10, padding: 12 }}
          >
            {Array.from({ length: 6 }).map((_, index) => (
              <div key={index} style={{ height: 96, borderRadius: 8, background: "var(--monet-surface-variant)", opacity: 0.4 }} />
            ))}
          </div>
        </>
      ) : error && !catalog ? (
        <div className="empty-state">
          <span>{error}</span>
          <button className="btn btn-outline ripple-host" onClick={() => void load()}>
            重试
          </button>
        </div>
      ) : filtered.length === 0 ? (
        <div className="empty-state">
          <span style={{ fontSize: 20 }}>没有匹配的插件</span>
        </div>
      ) : (
        <>
          <div
            className="card"
            style={{
              display: "grid",
              gridTemplateColumns: "repeat(auto-fill, minmax(260px, 1fr))",
              gap: 10,
              padding: 12,
            }}
          >
            {page.map((plugin) => {
              const spec = specOf(plugin);
              const answer = spec ? fits[spec] : undefined;
              const isInstalled = plugin.npm ? installedSet.has(plugin.npm) : false;
              return (
                <div
                  key={`${plugin.npm || plugin.name}@${plugin.version}`}
                  className="card"
                  style={{ display: "flex", flexDirection: "column", gap: 6, padding: 10, minHeight: 150 }}
                >
                  <div style={{ display: "flex", alignItems: "center", gap: 6 }}>
                    <ExtensionFillIcon size={18} />
                    <span style={{ fontWeight: 600, fontSize: 13, overflow: "hidden", textOverflow: "ellipsis", whiteSpace: "nowrap" }}>
                      {plugin.name}
                    </span>
                    <span className="tag plain">{plugin.version || "—"}</span>
                  </div>
                  <div style={{ fontSize: 11, color: "var(--monet-on-surface-variant)" }}>
                    {plugin.owner} · ↓{plugin.downloads ?? 0} · ★{plugin.stars ?? 0}
                  </div>
                  <div style={{ fontSize: 12, lineHeight: 1.5, flex: 1, overflow: "hidden" }}>
                    {plugin.descriptionZh || plugin.description || "暂无描述"}
                  </div>
                  <div style={{ display: "flex", alignItems: "center", gap: 6 }}>
                    {answer?.fit === "not" ? (
                      <span
                        className="tag failed"
                        title={`它要求 dsh ${answer.requiresDsh ?? "其它版本"}，本实例是 ${instanceVersion}`}
                      >
                        不兼容
                      </span>
                    ) : answer?.fit === "unknown" ? (
                      <span className="tag plain" title={answer.reason ?? "未声明要求"}>
                        未声明
                      </span>
                    ) : answer?.fit === "fits" ? (
                      <span className="tag running" title={answer.requiresDsh ?? "声明满足"}>
                        可装
                      </span>
                    ) : (
                      <span className="tag plain" style={{ opacity: 0.6 }}>
                        检测中
                      </span>
                    )}
                    {plugin.category && <span className="tag plain">{CATEGORY_LABELS[plugin.category] ?? plugin.category}</span>}
                    <span className="spacer" style={{ flex: 1 }} />
                    {isInstalled ? (
                      <span className="tag plain">已装</span>
                    ) : (
                      <button
                        className="btn btn-raised ripple-host"
                        style={{ height: 26 }}
                        disabled={!spec || busy === spec}
                        title={spec ?? "这条只有仓库地址"}
                        onClick={() => void install(plugin)}
                      >
                        安装
                      </button>
                    )}
                  </div>
                </div>
              );
            })}
          </div>
          <div style={{ display: "flex", alignItems: "center", gap: 10, padding: "0 4px 8px" }}>
            <span style={{ fontSize: 12, color: "var(--monet-on-surface-variant)" }}>
              显示 {page.length} / {filtered.length} 条
            </span>
            <span className="spacer" style={{ flex: 1 }} />
            {filtered.length > page.length && (
              <button className="btn btn-outline ripple-host" onClick={() => setLimit((n) => n + PAGE_SIZE)}>
                加载更多
              </button>
            )}
          </div>
        </>
      )}
      </div>
    </div>
  );
}
