import { useEffect, useMemo, useState } from "react";
import { api } from "../api";
import { Dialog } from "./Dialog";
import { KeyboardArrowDownIcon } from "./icons";
import { toast } from "../store";
import { errMsg } from "../utils";
import type {
  ComfyComponent,
  ComfyManifest,
  ComfyPlanConflict,
  ComfyPlanIncompatible,
} from "../types";

/** 硬件标签 → 用户能读懂的硬件名，和后端 ComfyHardware 的文案保持一致。 */
const HARDWARE_LABEL: Record<string, string> = {
  nvidia: "NVIDIA GPU",
  amd: "AMD GPU",
  apple: "Apple GPU",
  intel: "Intel GPU",
  cpu: "CPU",
};

/** 0 表示"本项不单独占空间"（运行时只是切换 wheel 源），不显示成 0 MB。 */
function formatMb(mb: number): string {
  if (!Number.isFinite(mb) || mb <= 0) return "—";
  if (mb >= 1024) {
    const gb = mb / 1024;
    return `${gb >= 10 ? Math.round(gb) : gb.toFixed(1)} GB`;
  }
  return `${Math.round(mb)} MB`;
}

/** 依赖闭包：勾选组件 + 递归 requires。和 /api/comfy/plan 的语义一致。 */
function closureOf(manifest: ComfyManifest, explicit: Set<string>): Set<string> {
  const byId = new Map(manifest.components.map((component) => [component.id, component]));
  const result = new Set<string>();
  const visit = (id: string) => {
    if (result.has(id)) return;
    const component = byId.get(id);
    if (!component) return;
    result.add(id);
    for (const required of component.requires) visit(required);
  };
  for (const id of explicit) visit(id);
  return result;
}

function isSupported(component: ComfyComponent, backends: string[]): boolean {
  return component.hardware.some((tag) => backends.includes(tag));
}

/** 运行时 id → 它提供的硬件后端；和后端 ComfyHardware.runtimeBackend 一致。 */
function runtimeBackend(runtimeId: string): string | null {
  if (runtimeId.startsWith("runtime.cuda")) return "nvidia";
  switch (runtimeId) {
    case "runtime.rocm6":
      return "amd";
    case "runtime.apple-mps":
      return "apple";
    case "runtime.xpu":
      return "intel";
    case "runtime.cpu":
      return "cpu";
    default:
      return null;
  }
}

function incompatibleReason(component: ComfyComponent, backends: string[]): string {
  const missing = component.hardware
    .filter((tag) => !backends.includes(tag))
    .map((tag) => HARDWARE_LABEL[tag] ?? tag);
  if (missing.length === 0) return "与当前硬件不兼容";
  return `需要 ${missing.join(" / ")}；本机未检测到该硬件`;
}

export interface ComfyComponentPickerProps {
  open: boolean;
  /** 打开时预填的实例名（沿用工具栏里那个输入框） */
  name: string;
  /** 已安装的 ComfyUI 版本；空 = 还不能创建 */
  version: string;
  onClose: () => void;
  /** 创建 + 写回清单成功；调用方负责刷新列表并关闭弹窗 */
  onCreated: () => void;
}

/**
 * 新建 ComfyUI 实例时的树形组件勾选。
 *
 * 清单来自 `GET /api/comfy/manifest`，勾选先在本地算依赖闭包与冲突（即时反馈），
 * 确认时先创建实例，再让后端重新解析并写 `<home>/components.json`（pending）。
 * 后端是唯一权威：本地冲突只用来禁用按钮，不代替 plan/install 的校验。
 */
export function ComfyComponentPicker({
  open,
  name: initialName,
  version,
  onClose,
  onCreated,
}: ComfyComponentPickerProps) {
  const [manifest, setManifest] = useState<ComfyManifest | null>(null);
  const [explicit, setExplicit] = useState<Set<string>>(new Set());
  const [expanded, setExpanded] = useState<Set<string>>(new Set());
  const [name, setName] = useState(initialName);
  const [loading, setLoading] = useState(false);
  const [loadError, setLoadError] = useState<string | null>(null);
  const [reloadKey, setReloadKey] = useState(0);
  const [busy, setBusy] = useState(false);

  useEffect(() => {
    if (!open) return;
    setName(initialName);
    setManifest(null);
    setLoadError(null);
    setExplicit(new Set());
    setLoading(true);
    let alive = true;
    api
      .comfyManifest()
      .then((data) => {
        if (!alive) return;
        setManifest(data);
        setExplicit(new Set(data.recommended));
        setExpanded(new Set(data.groups.map((group) => group.id)));
      })
      .catch((error) => {
        if (alive) setLoadError(errMsg(error));
      })
      .finally(() => {
        if (alive) setLoading(false);
      });
    return () => {
      alive = false;
    };
  }, [open, initialName, reloadKey]);

  const backends = manifest?.hardware.backends ?? [];
  const byId = useMemo(
    () => new Map((manifest?.components ?? []).map((component) => [component.id, component])),
    [manifest],
  );
  const selected = useMemo(
    () => (manifest ? closureOf(manifest, explicit) : new Set<string>()),
    [manifest, explicit],
  );
  const selectedComponents = useMemo(
    () => (manifest ? manifest.components.filter((component) => selected.has(component.id)) : []),
    [manifest, selected],
  );
  const totalMb = selectedComponents.reduce((sum, component) => sum + Math.max(0, component.sizeMb), 0);
  const runtimeCount = selectedComponents.filter((component) => component.group === "runtime").length;

  const runtimeComponent = selectedComponents.find((component) => component.group === "runtime");
  const runtimeBackendTag = runtimeComponent ? runtimeBackend(runtimeComponent.id) : null;
  /** CUDA-only 加速库不能配 CPU 运行时（后端 /api/comfy/plan 同样会拒绝）。 */
  const runtimeMismatch = runtimeComponent && runtimeBackendTag
    ? selectedComponents.filter(
        (component) =>
          component.group === "framework"
          && !component.hardware.includes("cpu")
          && !component.hardware.includes(runtimeBackendTag),
      )
    : [];

  const conflicts = useMemo(() => {
    const pairs: ComfyPlanConflict[] = [];
    const seen = new Set<string>();
    for (const component of selectedComponents) {
      for (const other of component.conflicts) {
        if (!selected.has(other)) continue;
        const key = component.id < other ? `${component.id}\u0000${other}` : `${other}\u0000${component.id}`;
        if (seen.has(key)) continue;
        seen.add(key);
        const bothRuntime =
          byId.get(component.id)?.group === "runtime" && byId.get(other)?.group === "runtime";
        pairs.push({
          a: component.id < other ? component.id : other,
          b: component.id < other ? other : component.id,
          reason: bothRuntime ? "运行时只能启用一个" : "组件声明互斥，不能同时安装",
        });
      }
    }
    return pairs;
  }, [selectedComponents, selected, byId]);

  const incompatibleSelected: ComfyPlanIncompatible[] = useMemo(
    () =>
      selectedComponents
        .filter((component) => !isSupported(component, backends))
        .map((component) => ({
          id: component.id,
          reason: incompatibleReason(component, backends),
        })),
    [selectedComponents, backends],
  );

  /** 为什么现在不能确认：给按钮的 title，也让底部汇总显示同一句。 */
  const blockReason = (() => {
    if (loading) return "正在读取组件清单…";
    if (loadError) return "组件清单读取失败";
    if (!manifest) return "组件清单尚未就绪";
    if (!version) return "先安装一个 ComfyUI 版本";
    if (!name.trim()) return "请填写实例名称";
    if (runtimeCount === 0) return "请选择一个运行时";
    if (runtimeCount > 1) return "运行时只能选择一个";
    if (runtimeMismatch.length > 0) {
      return `所选运行时不提供：${runtimeMismatch
        .slice(0, 2)
        .map((component) => component.label)
        .join("、")}`;
    }
    if (conflicts.length > 0) {
      const labels = conflicts
        .slice(0, 2)
        .map((pair) => `${byId.get(pair.a)?.label ?? pair.a} ↔ ${byId.get(pair.b)?.label ?? pair.b}`);
      return `存在冲突：${labels.join("；")}`;
    }
    if (incompatibleSelected.length > 0) {
      const labels = incompatibleSelected
        .slice(0, 2)
        .map((item) => byId.get(item.id)?.label ?? item.id);
      return `所选组件与硬件不兼容：${labels.join("、")}`;
    }
    if (selected.size === 0) return "请至少选择一个组件";
    return null;
  })();

  const toggleGroup = (groupId: string) => {
    setExpanded((current) => {
      const next = new Set(current);
      if (next.has(groupId)) next.delete(groupId);
      else next.add(groupId);
      return next;
    });
  };

  const toggle = (component: ComfyComponent) => {
    if (!manifest || busy) return;
    if (!isSupported(component, backends) && !selected.has(component.id)) {
      toast("info", `${component.label}：${incompatibleReason(component, backends)}`);
      return;
    }
    // 运行时是单选：点它只换后端，其他运行时让位；torch 是通用项，保留。
    if (component.group === "runtime") {
      if (selected.has(component.id)) return;
      const next = new Set(explicit);
      for (const id of [...next]) {
        if (byId.get(id)?.group === "runtime") next.delete(id);
      }
      next.add(component.id);
      setExplicit(next);
      return;
    }
    if (selected.has(component.id)) {
      if (!explicit.has(component.id)) return; // 依赖自动带出，不能单独取消
      const next = new Set(explicit);
      next.delete(component.id);
      if (closureOf(manifest, next).has(component.id)) {
        const parent = manifest.components.find(
          (candidate) =>
            next.has(candidate.id) && closureOf(manifest, new Set([candidate.id])).has(component.id),
        );
        toast(
          "info",
          `${component.label} 正被 ${parent?.label ?? "其他已选组件"} 依赖，先取消那个组件`,
        );
        return;
      }
      setExplicit(next);
      return;
    }
    const next = new Set(explicit);
    next.add(component.id);
    setExplicit(next);
  };

  const create = async () => {
    if (!manifest || blockReason || busy) return;
    setBusy(true);
    let createdId: string | null = null;
    try {
      const created = await api.createBrandInstance("comfy", { name: name.trim(), version });
      createdId = created.instance.id;
      const installed = await api.comfyInstall(createdId, [...selected]);
      toast(
        "success",
        `实例已创建；${installed.plan.closure.length} 个组件已写入清单（${installed.status}）`,
      );
      onCreated();
    } catch (error) {
      if (createdId) {
        // 创建成功但清单写失败：回滚实例，别留下一个看似可用的空实例。
        try {
          await api.deleteBrandInstance("comfy", createdId);
        } catch {
          // 回滚失败时实例仍在；错误信息已经说明清单没写进去。
        }
        toast("error", `组件清单写入失败，已回滚实例：${errMsg(error)}`);
      } else {
        toast("error", `创建失败：${errMsg(error)}`);
      }
    } finally {
      setBusy(false);
    }
  };

  const footer = (
    <>
      <span style={{ flex: 1, minWidth: 180, fontSize: 12, color: "var(--monet-on-surface-variant)" }}>
        将安装 {selected.size} 个组件，约 {formatMb(totalMb)}
        {manifest && manifest.hardware.gpus.length > 0 ? "；硬件已探测" : ""}
      </span>
      <button className="btn btn-text" onClick={onClose} disabled={busy}>
        取消
      </button>
      <button
        className="btn btn-raised"
        disabled={!!blockReason || busy}
        title={blockReason ?? undefined}
        onClick={() => void create()}
      >
        {busy ? "正在写入…" : "创建并写入清单"}
      </button>
    </>
  );

  return (
    <Dialog open={open} title="新建 ComfyUI 实例 · 选择组件" onClose={busy ? undefined : onClose} wide footer={footer}>
      {loading && <div className="dim" style={{ padding: "12px 2px" }}>正在读取组件清单与硬件信息…</div>}

      {loadError && (
        <div className="hint error" style={{ display: "grid", gap: 8 }}>
          <span>读取组件清单失败：{loadError}</span>
          <button className="btn btn-text" onClick={() => setReloadKey((key) => key + 1)}>
            重试
          </button>
        </div>
      )}

      {manifest && (
        <div style={{ display: "grid", gap: 10 }}>
          <div className="hint" style={{ display: "grid", gap: 4 }}>
            <b style={{ fontSize: 12 }}>本机硬件</b>
            <span style={{ fontSize: 12 }}>
              {manifest.hardware.gpus.length === 0
                ? "未检测到 GPU"
                : manifest.hardware.gpus
                    .map((gpu) => {
                      const memory = gpu.memoryMb > 0 ? `${gpu.memoryMb} MB` : "显存未知";
                      const driver = gpu.driver ? ` · 驱动 ${gpu.driver}` : "";
                      return `${gpu.name} · ${memory}${driver}`;
                    })
                    .join(" ／ ")}
            </span>
            <span style={{ fontSize: 11, color: "var(--monet-on-surface-variant)" }}>
              可用后端：{manifest.hardware.backends.join(" / ")}
              {manifest.hardware.note ? ` · ${manifest.hardware.note}` : ""}
            </span>
          </div>

          <label style={{ display: "grid", gap: 4 }}>
            <span style={{ fontSize: 12, color: "var(--monet-on-surface-variant)" }}>实例名称</span>
            <input
              className="input"
              value={name}
              disabled={busy}
              placeholder="ComfyUI"
              onChange={(event) => setName(event.target.value)}
            />
          </label>

          <div style={{ display: "grid", gap: 2 }}>
            {manifest.groups.map((group) => {
              const components = manifest.components.filter((component) => component.group === group.id);
              const openGroup = expanded.has(group.id);
              return (
                <div key={group.id} className="chat-model-popup-tree">
                  <div className="chat-model-tree-row chat-model-tree-source">
                    <button
                      className="chat-model-tree-toggle"
                      onClick={() => toggleGroup(group.id)}
                      title={openGroup ? "收起这一组" : "展开这一组"}
                    >
                      <KeyboardArrowDownIcon
                        size={14}
                        className={`chat-model-popup-chevron${openGroup ? "" : " collapsed"}`}
                      />
                      <span className="chat-model-tree-label">{group.label}</span>
                      <span className="chat-model-popup-count">{components.length}</span>
                    </button>
                  </div>
                  {openGroup && (
                    <>
                      <div
                        className="dim"
                        style={{ fontSize: 11, padding: "0 8px 4px 26px", lineHeight: 1.5 }}
                      >
                        {group.description}
                      </div>
                      {components.map((component) => {
                        const isSelected = selected.has(component.id);
                        const supported = isSupported(component, backends);
                        const auto = isSelected && !explicit.has(component.id);
                        const disabled =
                          busy || (!supported && !isSelected) || auto
                          || (component.group === "runtime" && isSelected);
                        const reason = supported
                          ? auto
                            ? "由依赖自动带出；取消依赖它的组件后才会消失"
                            : undefined
                          : incompatibleReason(component, backends);
                        return (
                          <label
                            key={component.id}
                            title={reason}
                            style={{
                              display: "flex",
                              alignItems: "flex-start",
                              gap: 8,
                              padding: "4px 8px 4px 26px",
                              borderRadius: 4,
                              cursor: disabled ? "default" : "pointer",
                              opacity: !supported ? 0.45 : auto ? 0.82 : 1,
                            }}
                          >
                            <input
                              type="checkbox"
                              checked={isSelected}
                              disabled={disabled}
                              onChange={() => toggle(component)}
                              style={{ marginTop: 3, flex: "none" }}
                            />
                            <span style={{ flex: 1, minWidth: 0, display: "grid", gap: 2 }}>
                              <span style={{ display: "flex", alignItems: "center", gap: 6, flexWrap: "wrap" }}>
                                <span style={{ fontSize: 13 }}>{component.label}</span>
                                {component.optional && <span className="tag">可选</span>}
                                {auto && <span className="tag plain">依赖</span>}
                                {!supported && <span className="tag error">不兼容</span>}
                              </span>
                              <span
                                className="dim"
                                style={{ fontSize: 11, lineHeight: 1.5 }}
                              >
                                {component.description}
                              </span>
                              {!supported && (
                                <span style={{ fontSize: 11, color: "var(--monet-error)" }}>{reason}</span>
                              )}
                            </span>
                            <span
                              className="dim"
                              style={{ fontSize: 11, whiteSpace: "nowrap", marginTop: 2 }}
                            >
                              {formatMb(component.sizeMb)}
                            </span>
                          </label>
                        );
                      })}
                    </>
                  )}
                </div>
              );
            })}
          </div>

          {runtimeCount === 0 && (
            <div className="hint warning">请选择一个运行时：它决定 torch 的加速后端。</div>
          )}
          {runtimeMismatch.length > 0 && (
            <div className="hint error">
              所选运行时不提供：
              {runtimeMismatch.map((component) => component.label).join("、")}
              （换一个运行时，或取消这些组件）
            </div>
          )}
          {conflicts.length > 0 && (
            <div className="hint error">
              存在冲突：
              {conflicts
                .map((pair) => `${byId.get(pair.a)?.label ?? pair.a} ↔ ${byId.get(pair.b)?.label ?? pair.b}`)
                .join("；")}
            </div>
          )}
          {incompatibleSelected.length > 0 && (
            <div className="hint error">
              所选组件与本机硬件不兼容：
              {incompatibleSelected
                .map((item) => `${byId.get(item.id)?.label ?? item.id}（${item.reason}）`)
                .join("；")}
            </div>
          )}
        </div>
      )}
    </Dialog>
  );
}
