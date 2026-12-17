import { Fragment, useEffect, useMemo, useState } from "react";
import { useNavigate, useSearchParams } from "react-router-dom";
import { api } from "../api";
import { launchInstance, openDsh, stopInstance } from "../actions";
import { ConfirmDialog, Dialog } from "../components/Dialog";
import { BrandIcon } from "../components/BrandIcon";
import { InstanceIcon, StateBadge } from "../components/InstanceIcon";
import { ExportInstanceModal } from "../components/ExportInstanceModal";
import { TerminalWindow, type TerminalTargetInfo } from "../components/TerminalWindow";
import { ToolchainBanner } from "../components/ToolchainBanner";
import {
  AddIcon,
  CloseIcon,
  DeleteIcon,
  DeployedCodeIcon,
  EditIcon,
  MoreVertIcon,
  Package2Icon,
  PublicIcon,
  RefreshIcon,
  RocketLaunchIcon,
  SearchIcon,
  SettingsFillIcon,
  StyleIcon,
  TerminalIcon,
} from "../components/icons";
import { PopupItem, PopupMenu, PopupSep } from "../components/PopupMenu";
import {
  BrandsView,
  MediaBrandsView,
  TuiBrandsView,
  fallbackBrand,
  fallbackTuiBrand,
  isBrandKey,
  isTuiBrandKey,
  type BrandKey,
} from "../components/BrandsView";
import {
  INSTANCE_NAV_ORDER,
  fallbackMediaBrand,
  isMediaBrandKey,
  type InstanceNavGroupId,
} from "../brandGroups";
import { McInstancesView } from "../components/McInstancesView";
import { RescueInstanceCard } from "../rescue/RescueInstanceCard";
import { rescueApi, type RescueStatus } from "../rescue/rescueApi";
import { I18N } from "../i18n";
import { refreshMcFeature, useMcFeature } from "../mcFeature";
import { getSelectedInstanceId, setSelectedInstanceId, useSelectedInstanceId } from "../selection";
import { getState, refreshExternal, refreshInstances, toast, useAppState } from "../store";
import type { BrandId, Instance } from "../types";
import { errMsg, normState } from "../utils";
import { withBase } from "../base";

/** 实例列表页（InstancesPage.java 结构）。
 *
 *  内容区是**原地切换**的分栏：左侧子侧栏选「实例」= dsh 实例列表，
 *  选「品牌实例」/「TUI 品牌实例」/「媒体 / 艺术实例」= 各自的品牌视图。
 *  切换只换查询串（`?view=brands&brand=kimi`、`?view=media&brand=studio`），
 *  页面不跳转、不重挂载——各组实例的操作都在这一页里完成。
 *
 *  分组顺序固定在 brandGroups.INSTANCE_NAV_ORDER：
 *  DSH → 第三方品牌（品牌实例）→ TUI → 媒体 / 艺术 → MC 原版 → MC 第三方。 */
export function InstancesPage() {
  const nav = useNavigate();
  const s = useAppState();
  const selectedId = useSelectedInstanceId();
  const mcFeature = useMcFeature();
  const mcEnabled = mcFeature?.enabled === true;
  const [searchParams, setSearchParams] = useSearchParams();

  // 视图与品牌都从查询串来：`?view=brands` 开网页品牌视图；带 `?brand=` 的旧链接
  // （以及 /brands/<品牌> 的重定向）一律按分类归到对应的一栏，不再跳第二层页面。
  const brandParam = searchParams.get("brand");
  const viewParam = searchParams.get("view");
  const brandView =
    viewParam === "brands"
    || (viewParam == null && brandParam != null && !isTuiBrandKey(brandParam) && !isMediaBrandKey(brandParam));
  // TUI 品牌是独立的一栏：`?view=tui`，只装 Qwen / MiMo / MiniMax，
  // 与原来的七个网页品牌（含 ZCode）彻底分开。没有 view 的旧 `?brand=qwen`
  // 也按 TUI 视图处理。
  const tuiView = viewParam === "tui" || (viewParam == null && isTuiBrandKey(brandParam));
  // 媒体 / 艺术实例是独立的一栏：`?view=media`，只装 HDSL Studio 与 ComfyUI。
  // 没有 view 的旧 `?brand=studio` / `?brand=comfy` 也按媒体一栏处理。
  const mediaView = viewParam === "media" || (viewParam == null && isMediaBrandKey(brandParam));
  // MC 服务端也是这一层：`?view=mc` 把内容区换成 MC 实例列表（见 McInstancesView）。
  // 以前它是个独立页面（`/mc`），从实例列表点进去要"跳走再点返回"，和品牌实例割裂。
  const mcView = viewParam === "mc";
  // 第三方核心是独立的一栏：和原版实例彻底分开，各自的列表、各自的向导、
  // 各自的全局设置（下载源）。开关在「设置 → 品牌实例 → 第三方核心」。
  const mcThirdView = viewParam === "mc-third";
  const mcThirdEnabled = mcFeature?.thirdParty === true;
  // 应急 Agent（开发者模式开关控制）：开启后作为面板原生单实例出现在实例列表。
  const [rescueStatus, setRescueStatus] = useState<RescueStatus | null>(null);
  const rescueView = viewParam === "rescue" && rescueStatus?.enabled === true;
  const activeBrand: BrandKey = isBrandKey(brandParam) ? brandParam : fallbackBrand(s.external);
  const activeTuiBrand = isTuiBrandKey(brandParam) ? brandParam : fallbackTuiBrand(s.external);
  const activeMediaBrand = isMediaBrandKey(brandParam) ? brandParam : fallbackMediaBrand(s.external);

  // 品牌视图缺省/非法品牌：等第一份跨品牌快照落地再落到「第一个有实例的品牌」，
  // 顺便把结果写进 URL（否则刷新一次又会跳回 zcode）
  const [externalLoaded, setExternalLoaded] = useState(false);
  useEffect(() => {
    void refreshExternal().then(() => setExternalLoaded(true));
  }, []);
  useEffect(() => {
    if (!brandView || !externalLoaded || isBrandKey(brandParam)) return;
    // 用 getState 读最新快照，别把这个 effect 挂到每次轮询上
    setSearchParams(
      { view: "brands", brand: fallbackBrand(getState().external) },
      { replace: true },
    );
  }, [brandView, brandParam, externalLoaded, setSearchParams]);
  useEffect(() => {
    if (!tuiView || !externalLoaded || isTuiBrandKey(brandParam)) return;
    setSearchParams(
      { view: "tui", brand: fallbackTuiBrand(getState().external) },
      { replace: true },
    );
  }, [tuiView, brandParam, externalLoaded, setSearchParams]);
  useEffect(() => {
    if (!mediaView || !externalLoaded || isMediaBrandKey(brandParam)) return;
    setSearchParams(
      { view: "media", brand: fallbackMediaBrand(getState().external) },
      { replace: true },
    );
  }, [mediaView, brandParam, externalLoaded, setSearchParams]);

  const showBrands = (brand: BrandKey) => setSearchParams({ view: "brands", brand });
  const showTuiBrand = (brand: BrandId) => setSearchParams({ view: "tui", brand });
  const showTui = () => setSearchParams({ view: "tui", brand: activeTuiBrand });
  const showMediaBrand = (brand: BrandId) => setSearchParams({ view: "media", brand });
  const showMedia = () => setSearchParams({ view: "media", brand: activeMediaBrand });
  const showMc = () => setSearchParams({ view: "mc" });
  const showMcThird = () => setSearchParams({ view: "mc-third" });
  const showRescue = () => setSearchParams({ view: "rescue" });
  const showDsh = () => setSearchParams({});

  const [query, setQuery] = useState("");
  const [searchMode, setSearchMode] = useState(false);
  const [menuAnchor, setMenuAnchor] = useState<{ el: HTMLElement; inst: Instance } | null>(null);
  const [terminalTarget, setTerminalTarget] = useState<TerminalTargetInfo | null>(null);
  const [renameTarget, setRenameTarget] = useState<Instance | null>(null);
  const [renameValue, setRenameValue] = useState("");
  const [renameBusy, setRenameBusy] = useState(false);
  const [deleteTarget, setDeleteTarget] = useState<Instance | null>(null);
  const [deleteBusy, setDeleteBusy] = useState(false);
  const [exportTarget, setExportTarget] = useState<Instance | null>(null);
  /// Web Shell 总开关（开发者模式里控制）；关着就不显示终端按钮
  const [webShellEnabled, setWebShellEnabled] = useState(true);

  useEffect(() => {
    void refreshInstances(!getState().instancesLoaded);
    // MC 服务端的入口挂在这一页的「品牌实例」下面，所以开关状态在这儿刷一次。
    void refreshMcFeature();
    let alive = true;
    api
      .developerStatus()
      .then((status) => {
        if (alive) setWebShellEnabled(status.webShellEnabled && status.https);
      })
      .catch(() => {
        // 读不到就维持显示：后端仍会拒绝打开，按钮不是那道门
      });
    rescueApi
      .status()
      .then((s) => {
        if (alive) setRescueStatus(s);
      })
      .catch(() => {});
    return () => {
      alive = false;
    };
  }, []);

  const filtered = useMemo(() => {
    const q = query.trim().toLowerCase();
    if (!q) return s.instances;
    return s.instances.filter(
      (i) => i.name.toLowerCase().includes(q) || i.id.toLowerCase().includes(q),
    );
  }, [s.instances, query]);

  const running = s.instances.filter((i) => normState(i.state) === "RUNNING").length;

  const doRename = async () => {
    if (!renameTarget) return;
    const name = renameValue.trim();
    if (!name || name === renameTarget.name) {
      setRenameTarget(null);
      return;
    }
    setRenameBusy(true);
    try {
      await api.patchInstance(renameTarget.id, { name });
      toast("success", "实例已重命名");
      setRenameTarget(null);
      await refreshInstances(false);
    } catch (e) {
      toast("error", `重命名失败：${errMsg(e)}`);
    } finally {
      setRenameBusy(false);
    }
  };

  const doDelete = async () => {
    if (!deleteTarget) return;
    setDeleteBusy(true);
    try {
      await api.deleteInstance(deleteTarget.id);
      toast("success", I18N["dsh.instance.removed"].replace("%s", deleteTarget.id));
      if (getSelectedInstanceId() === deleteTarget.id) setSelectedInstanceId(null);
      setDeleteTarget(null);
      await refreshInstances(false);
    } catch (e) {
      toast("error", `删除失败：${errMsg(e)}`);
    } finally {
      setDeleteBusy(false);
    }
  };

  const rowAction = (inst: Instance) => {
    const st = normState(inst.state);
    if (st === "RUNNING" || st === "STARTING") void stopInstance(inst);
    else void launchInstance(inst, () => {});
  };

  /// 只有 dsh 实例列表这一层会把 DSH 项点亮；品牌 / TUI / 媒体 / MC / 应急 Agent 各自有自己的选中态。
  const dshView = !rescueView && !brandView && !tuiView && !mediaView && !mcView && !mcThirdView;

  /// 子侧栏每一项都按 INSTANCE_NAV_ORDER 的顺序渲染；MC 两项仍受功能开关约束。
  const renderNavItem = (id: InstanceNavGroupId) => {
    switch (id) {
      case "dsh":
        return (
          <div
            className={`side-item ripple-host${dshView ? " selected" : ""}`}
            style={{ cursor: "pointer" }}
            role="button"
            onClick={showDsh}
          >
            <span className="side-graphic">
              <BrandIcon brand="dsh" size={20} />
            </span>
            <span className="side-text">
              <span className="side-title">DeepSeek Harness</span>
              <span className="side-subtitle">服务端实例</span>
            </span>
          </div>
        );
      case "brand":
        // 第三方品牌实例：同一页内的第二层视图，点它右侧内容区原地换成品牌区
        // （不再跳 /brands）。Studio / ComfyUI 已从这里彻底拆到「媒体 / 艺术实例」。
        return (
          <button
            className={`side-item ripple-host${brandView ? " selected" : ""}`}
            onClick={() => showBrands(activeBrand)}
          >
            <span className="side-graphic">
              <PublicIcon size={20} />
            </span>
            <span className="side-text">
              <span className="side-title">{I18N["dsh.brand.page.title"]}</span>
            </span>
          </button>
        );
      case "tui":
        // TUI 品牌实例：与网页品牌并列的独立一栏，只装 Qwen / MiMo / MiniMax。
        return (
          <button
            className={`side-item ripple-host${tuiView ? " selected" : ""}`}
            onClick={showTui}
          >
            <span className="side-graphic">
              <TerminalIcon size={20} />
            </span>
            <span className="side-text">
              <span className="side-title">{I18N["dsh.brand.tui.section"]}</span>
              <span className="side-subtitle">Qwen / MiMo / MiniMax · TUI</span>
            </span>
          </button>
        );
      case "media":
        // 媒体 / 艺术实例：Studio 与 ComfyUI 独立成组，负责 AI 生图、生视频与美术生产。
        return (
          <button
            className={`side-item ripple-host${mediaView ? " selected" : ""}`}
            title={I18N["dsh.brand.media.section.en"]}
            onClick={showMedia}
          >
            <span className="side-graphic">
              <StyleIcon size={20} />
            </span>
            <span className="side-text">
              <span className="side-title">{I18N["dsh.brand.media.section"]}</span>
              <span className="side-subtitle">{I18N["dsh.brand.media.description"]}</span>
            </span>
          </button>
        );
      case "mc":
        // MC 服务端（第三方功能）：功能开启后才出现；同一页内原地切换（`?view=mc`）。
        return mcEnabled ? (
          <button
            className={`side-item ripple-host${mcView ? " selected" : ""}`}
            onClick={showMc}
          >
            <span className="side-graphic">
              <DeployedCodeIcon size={20} />
            </span>
            <span className="side-text">
              <span className="side-title">MC 原版服务器实例</span>
              <span className="side-subtitle">原版服务端 · 实验性</span>
            </span>
          </button>
        ) : null;
      case "mc-third":
        // 第三方核心：原版功能开启、且第二道关也开启后才出现。独立一栏，
        // 不复用原版列表——两条链路的下载、向导、设置都不该互相影响。
        return mcEnabled && mcThirdEnabled ? (
          <button
            className={`side-item ripple-host${mcThirdView ? " selected" : ""}`}
            onClick={showMcThird}
          >
            <span className="side-graphic">
              <Package2Icon size={20} />
            </span>
            <span className="side-text">
              <span className="side-title">MC 第三方服务器实例</span>
              <span className="side-subtitle">Paper / Fabric / Forge · 插件与模组</span>
            </span>
          </button>
        ) : null;
    }
  };

  return (
    <div className="page-with-sidebar">
      {/* 子侧栏：每一栏都是一次原地切换；顺序见 INSTANCE_NAV_ORDER。
          底部操作框（限高 144）。分区标题自带的 1px 底线就是两层之间的分割线。 */}
      <nav className="sidebar-sub">
        {/* 分组顺序来自 brandGroups.INSTANCE_NAV_ORDER，测试直接断言那一份：
            DSH 实例 → 第三方品牌 → 品牌实例 → TUI 品牌实例 → 媒体 / 艺术实例
            → MC 原版服务器实例 → MC 第三方服务器实例。 */}
        {rescueStatus?.enabled && (
          <>
            <div className="side-category">面板原生</div>
            <button
              className={`side-item ripple-host${rescueView ? " selected" : ""}`}
              onClick={showRescue}
              title="面板最后手段，权限过大，不建议日常使用"
            >
              <span className="side-graphic" style={{ color: "#d97706" }}>⚕</span>
              <span className="side-text">
                <span className="side-title">应急 Agent</span>
                <span className="side-subtitle">
                  {rescueStatus.running ? "运行中 · 最后手段" : "已停止 · 权限过大"}
                </span>
              </span>
            </button>
          </>
        )}
        {INSTANCE_NAV_ORDER.map((group) => (
          <Fragment key={group.id}>
            {group.heading && (
              <div className="side-category">
                {I18N[group.heading === "dsh"
                  ? "dsh.brand.side.category.dsh"
                  : "dsh.brand.side.category"]}
              </div>
            )}
            {renderNavItem(group.id)}
          </Fragment>
        ))}
        <div className="sidebar-spacer" />
        <div className="side-actions">
            <button className="side-item ripple-host" onClick={() => nav("/instances/new")}>
              <span className="side-graphic">
                <AddIcon size={20} />
              </span>
              <span className="side-text">
                <span className="side-title">{I18N["dsh.instance.install"]}</span>
              </span>
            </button>
            <button className="side-item ripple-host" onClick={() => nav("/install/modpack")}>
              <span className="side-graphic">
                <Package2Icon size={20} />
              </span>
              <span className="side-text">
                <span className="side-title">{I18N["install.modpack"]}</span>
              </span>
            </button>
            <button className="side-item ripple-host" onClick={() => nav("/settings")}>
              <span className="side-graphic">
                <SettingsFillIcon size={20} />
              </span>
              <span className="side-text">
                <span className="side-title">{I18N["dsh.settings.global"]}</span>
              </span>
            </button>

        </div>
      </nav>

      <div className="page-content">
        {/* 裸部署最常见的缺失：Node.js / pnpm。缺了才出现，装好自己消失 */}
        <ToolchainBanner />
        {mcThirdView ? (
          /* 第三方核心：独立一栏，独立列表与向导 */
          <McInstancesView scope="thirdparty" />
        ) : mcView ? (
          /* MC 原版服务端实例：同一页内的第三层视图 */
          <McInstancesView scope="vanilla" />
        ) : tuiView ? (
          /* TUI 品牌实例：独立一栏，只装 Qwen / MiMo / MiniMax */
          <TuiBrandsView brand={activeTuiBrand} onSelect={showTuiBrand} />
        ) : mediaView ? (
          /* 媒体 / 艺术实例：独立一栏，只装 HDSL Studio 与 ComfyUI */
          <MediaBrandsView brand={activeMediaBrand} onSelect={showMediaBrand} />
        ) : brandView ? (
          /* 品牌实例视图：原地换内容（不跳页、不重挂载页面） */
          <BrandsView brand={activeBrand} onSelect={showBrands} />
        ) : (
        <>
        {/* 应急 Agent 面板原生单实例视图 */}
        {rescueView && rescueStatus ? (
          <div style={{ display: "flex", flexDirection: "column", gap: 12 }}>
            <div className="card toolbar-row">
              <span style={{ fontSize: 15, fontWeight: 600 }}>应急 Agent</span>
              <span style={{ fontSize: 12, color: "var(--monet-on-surface-variant)" }}>
                面板原生 · 半独立 · 全局单实例
              </span>
            </div>
            <RescueInstanceCard status={rescueStatus} onStatusChange={setRescueStatus} />
            <div className="card" style={{ padding: "10px 14px", fontSize: 12, lineHeight: 1.7, color: "var(--monet-on-surface-variant)" }}>
              说明：应急 Agent 是面板最后手段，不可以经常日常使用，权限过大，请确认你明白自己在做什么。
              它随面板生命周期存在（不可删除、不可新建），但必须手动启动才能对话与执行维修；
              停止后会取消所有进行中的回合。面板重启后实例默认回到「已停止」，需要重新启动。
            </div>
          </div>
        ) : (
        <>
        {/* 工具栏：刷新/搜索（搜索态整行变输入框） */}
        {searchMode ? (
          <div className="card toolbar-row" style={{ flexWrap: "nowrap" }}>
            <SearchIcon size={18} style={{ color: "var(--monet-on-surface-variant)" }} />
            <input
              className="input"
              style={{ flex: 1 }}
              autoFocus
              placeholder={I18N["search"]}
              value={query}
              onChange={(e) => setQuery(e.target.value)}
              onKeyDown={(e) => {
                if (e.key === "Escape") {
                  setQuery("");
                  setSearchMode(false);
                }
              }}
            />
            <button
              className="icon-btn on-variant ripple-host"
              onClick={() => {
                setQuery("");
                setSearchMode(false);
              }}
            >
              <CloseIcon size={18} />
            </button>
          </div>
        ) : (
          <div className="card toolbar-row">
            <button
              className="tool-btn ripple-host"
              disabled={s.instancesLoading}
              title={I18N["button.refresh"]}
              onClick={() => void refreshInstances(true)}
            >
              <RefreshIcon size={20} />
              {I18N["button.refresh"]}
            </button>
            <span style={{ fontSize: 12, color: "var(--monet-on-surface-variant)" }}>
              {s.instancesLoaded
                ? I18N["dsh.instance.count"].replace("%d", String(s.instances.length)) +
                  (running > 0 ? ` · ${running} 个运行中` : "")
                : "加载中…"}
            </span>
            <span className="spacer" />
            <button className="tool-btn ripple-host" title={I18N["search"]} onClick={() => setSearchMode(true)}>
              <SearchIcon size={20} />
              {I18N["search"]}
            </button>
          </div>
        )}

        {/* 应急 Agent（面板原生单实例）置顶卡片：开启开发者模式开关后出现 */}
        {rescueStatus?.enabled && (
          <RescueInstanceCard status={rescueStatus} onStatusChange={setRescueStatus} />
        )}

        {/* 实例列表 */}
        <div className="card" style={{ flex: 1, minHeight: 0, display: "flex", flexDirection: "column", padding: 0 }}>
          <div className="list-body scroll-hover">
            {filtered.length === 0 ? (
              <div className="empty-state">
                <span>
                  {query ? I18N["search.no_results_found"] : I18N["dsh.instance.empty"]}
                </span>
                {!query && (
                  <>
                    <span className="empty-sub">{I18N["dsh.instance.empty.hint"]}</span>
                    <button className="btn btn-raised" onClick={() => nav("/instances/new")}>
                      创建实例
                    </button>
                  </>
                )}
              </div>
            ) : (
              filtered.map((inst, idx) => {
                const st = normState(inst.state);
                const selected = inst.id === selectedId;
                return (
                  <div key={inst.id}>
                    <div
                      className="tlli ripple-host"
                      style={{ cursor: "pointer", padding: "8px 12px" }}
                      onClick={() => {
                        setSelectedInstanceId(inst.id);
                        nav(`/instances/${inst.id}`);
                      }}
                    >
                      <label className="input-check" onClick={(e) => e.stopPropagation()}>
                        <input
                          type="radio"
                          name="instance-select"
                          checked={selected}
                          onChange={() => setSelectedInstanceId(inst.id)}
                        />
                      </label>
                      <InstanceIcon inst={inst} size={32} />
                      <span className="tlli-text">
                        <span className="tlli-title">
                          {inst.name}
                          <StateBadge state={inst.state} />
                        </span>
                        <span className="tlli-subtitle" title={inst.error ?? undefined}>
                          {inst.id} · {inst.version}
                          {st === "RUNNING" && inst.url ? ` · ${withBase(inst.url)}` : ""}
                          {/* 失败要说原因：启动被拒（安装不完整、缺运行时）之前只显示一个
                              「失败」，原因藏在实例详情的事件流里，等于没有。 */}
                          {st === "FAILED" && inst.error ? ` · ${inst.error}` : ""}
                        </span>
                      </span>
                      <span className="row-actions" onClick={(e) => e.stopPropagation()}>
                        <button
                          className="icon-btn on-variant ripple-host"
                          title={st === "RUNNING" || st === "STARTING" ? I18N["dsh.stop"] : I18N["dsh.launch"]}
                          disabled={st === "INSTALLING" || st === "STOPPING"}
                          onClick={(e) => {
                            e.stopPropagation();
                            rowAction(inst);
                          }}
                        >
                          <RocketLaunchIcon size={18} />
                        </button>
                        <button
                          className="icon-btn on-variant ripple-host"
                          title={webShellEnabled ? I18N["terminal.open"] : I18N["terminal.unavailable"]}
                          disabled={!webShellEnabled || st === "INSTALLING"}
                          onClick={(e) => {
                            e.stopPropagation();
                            setTerminalTarget({ kind: "dsh", id: inst.id, name: inst.name });
                          }}
                        >
                          <TerminalIcon size={18} />
                        </button>
                        <button
                          className="icon-btn on-variant ripple-host"
                          title={I18N["dsh.instance.menu"]}
                          onClick={(e) => setMenuAnchor({ el: e.currentTarget, inst })}
                        >
                          <MoreVertIcon size={18} />
                        </button>
                      </span>
                    </div>
                    {idx < filtered.length - 1 && <div className="divider" style={{ marginLeft: 12 }} />}
                  </div>
                );
              })
            )}
          </div>
        </div>
        </>
        )}
        </>
        )}
      </div>

      {/* 更多菜单（HMCL IconedMenuItem 风格） */}
      <PopupMenu
        open={menuAnchor !== null}
        anchor={menuAnchor?.el ?? null}
        onClose={() => setMenuAnchor(null)}
      >
        <PopupItem
          icon={<SettingsFillIcon size={16} />}
          onClick={() => {
            const inst = menuAnchor?.inst;
            setMenuAnchor(null);
            if (inst) nav(`/instances/${inst.id}`);
          }}
        >
          {I18N["dsh.instance.manage"]}
        </PopupItem>
        {menuAnchor && normState(menuAnchor.inst.state) === "RUNNING" && (
          <PopupItem
            icon={<PublicIcon size={16} />}
            onClick={() => {
              const inst = menuAnchor.inst;
              setMenuAnchor(null);
              openDsh(inst.id);
            }}
          >
            {I18N["dsh.instance.open_browser"]}
          </PopupItem>
        )}
        <PopupItem
          icon={<EditIcon size={16} />}
          onClick={() => {
            const inst = menuAnchor?.inst;
            setMenuAnchor(null);
            if (inst) {
              setRenameValue(inst.name);
              setRenameTarget(inst);
            }
          }}
        >
          {I18N["instance.manage.rename"]}
        </PopupItem>
        <PopupItem
          icon={<Package2Icon size={16} />}
          onClick={() => {
            const inst = menuAnchor?.inst;
            setMenuAnchor(null);
            if (inst) setExportTarget(inst);
          }}
        >
          {I18N["modpack.export"]}
        </PopupItem>
        <PopupSep />
        <PopupItem
          danger
          icon={<DeleteIcon size={16} />}
          onClick={() => {
            const inst = menuAnchor?.inst;
            setMenuAnchor(null);
            if (inst) setDeleteTarget(inst);
          }}
        >
          {I18N["dsh.instance.remove"]}
        </PopupItem>
      </PopupMenu>

      {/* 重命名 */}
      <Dialog
        open={renameTarget !== null}
        title={I18N["instance.manage.rename"]}
        onClose={() => !renameBusy && setRenameTarget(null)}
      >
        <div className="form-row">
          <span className="form-label">{I18N["dsh.instance.name"]}</span>
          <input
            className="input"
            autoFocus
            value={renameValue}
            onChange={(e) => setRenameValue(e.target.value)}
            onKeyDown={(e) => {
              if (e.key === "Enter" && !renameBusy) void doRename();
            }}
          />
        </div>
        <div className="dialog-actions">
          <button className="btn btn-text dim" onClick={() => setRenameTarget(null)} disabled={renameBusy}>
            {I18N["button.cancel"]}
          </button>
          <button className="btn btn-text" onClick={() => void doRename()} disabled={renameBusy}>
            {I18N["button.ok"]}
          </button>
        </div>
      </Dialog>

      {/* 删除确认 */}
      <ConfirmDialog
        open={deleteTarget !== null}
        title={I18N["dsh.instance.remove"]}
        message={I18N["dsh.instance.remove.confirm"].replace("%s", deleteTarget?.id ?? "")}
        confirmLabel={I18N["button.delete"]}
        danger
        busy={deleteBusy}
        onConfirm={() => void doDelete()}
        onCancel={() => setDeleteTarget(null)}
      />

      {exportTarget && (
        <ExportInstanceModal
          instance={exportTarget}
          open
          onClose={() => setExportTarget(null)}
        />
      )}

      <TerminalWindow target={terminalTarget} onClose={() => setTerminalTarget(null)} />
    </div>
  );
}
