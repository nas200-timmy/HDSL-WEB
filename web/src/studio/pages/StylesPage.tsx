// Studio 风格页——风格档案与角色卡：列表卡片 + 右侧编辑器。
// 预设（builtin）可停用、可改内容，但不可删除；参考图从素材库选，标 style/subject。

import { useEffect, useState } from "react";
import { useStudio } from "../StudioContext";
import {
  assetList,
  type Asset,
  type StyleProfile,
  type StyleReference,
} from "../studioApi";
import { AddIcon, CloseIcon, DeleteIcon, EditIcon, StyleIcon } from "../../components/icons";

type ProfileKind = "style" | "character";
type KindFilter = "all" | ProfileKind;

interface Draft {
  id: string | null;
  kind: ProfileKind;
  name: string;
  description: string;
  positive: string;
  negative: string;
  aliasesText: string;
  appearance: string;
  defaultSize: string;
  defaultQuality: string;
  references: StyleReference[];
  enabled: boolean;
  builtin: boolean;
}

const SIZE_OPTIONS = [
  "1024x1024",
  "1024x1536",
  "1536x1024",
  "832x1216",
  "1216x832",
  "1280x720",
  "720x1280",
];

const KIND_LABEL: Record<ProfileKind, string> = {
  style: "风格",
  character: "角色卡",
};

function emptyDraft(kind: ProfileKind): Draft {
  return {
    id: null,
    kind,
    name: "",
    description: "",
    positive: "",
    negative: "",
    aliasesText: "",
    appearance: "",
    defaultSize: kind === "character" ? "1024x1536" : "",
    defaultQuality: "",
    references: [],
    enabled: true,
    builtin: false,
  };
}

function draftFrom(profile: StyleProfile): Draft {
  return {
    id: profile.id,
    kind: profile.kind,
    name: profile.name,
    description: profile.description,
    positive: profile.positive,
    negative: profile.negative,
    aliasesText: (profile.aliases ?? []).join("，"),
    appearance: profile.appearance,
    defaultSize: profile.defaultSize,
    defaultQuality: profile.defaultQuality,
    references: (profile.references ?? []).map((ref) => ({
      assetId: ref.assetId,
      role: ref.role,
    })),
    enabled: profile.enabled,
    builtin: profile.builtin,
  };
}

function apiBase(kind: ProfileKind): string {
  return kind === "style" ? "styles" : "characters";
}

function trimSummary(text: string, max = 90): string {
  const flat = (text ?? "").replace(/\s+/g, " ").trim();
  if (!flat) return "还没有片段";
  return flat.length <= max ? flat : `${flat.slice(0, max)}…`;
}

export default function StudioStylesPage() {
  const { api } = useStudio();
  const [profiles, setProfiles] = useState<StyleProfile[]>([]);
  const [assets, setAssets] = useState<Asset[]>([]);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);
  const [filter, setFilter] = useState<KindFilter>("all");
  const [draft, setDraft] = useState<Draft | null>(null);
  const [saving, setSaving] = useState(false);
  const [formError, setFormError] = useState<string | null>(null);
  const [pickerOpen, setPickerOpen] = useState(false);
  const [notice, setNotice] = useState<{ tone: "ok" | "error"; text: string } | null>(null);
  const [busyId, setBusyId] = useState<string | null>(null);

  const load = () => {
    setLoading(true);
    setError(null);
    Promise.all([
      api.get<StyleProfile[]>("styles"),
      api.get<StyleProfile[]>("characters"),
      api.get<Asset[] | { assets?: Asset[] }>("assets?limit=200&kind=image").catch(() => []),
    ])
      .then(([styles, characters, assetRes]) => {
        setProfiles([...(styles ?? []), ...(characters ?? [])]);
        setAssets(assetList(assetRes));
      })
      .catch((e: unknown) => {
        setProfiles([]);
        setError((e as Error).message || "读取风格档案失败");
      })
      .finally(() => setLoading(false));
  };

  useEffect(load, [api]);

  useEffect(() => {
    if (!draft) return;
    const onKey = (event: KeyboardEvent) => {
      if (event.key === "Escape" && !saving) setDraft(null);
    };
    window.addEventListener("keydown", onKey);
    return () => window.removeEventListener("keydown", onKey);
  }, [draft, saving]);

  const filtered = profiles.filter((profile) => filter === "all" || profile.kind === filter);
  const styleCount = profiles.filter((profile) => profile.kind === "style").length;
  const characterCount = profiles.length - styleCount;

  const openCreate = (kind: ProfileKind) => {
    setDraft(emptyDraft(kind));
    setFormError(null);
    setPickerOpen(false);
    setNotice(null);
  };

  const openEdit = (profile: StyleProfile) => {
    setDraft(draftFrom(profile));
    setFormError(null);
    setPickerOpen(false);
    setNotice(null);
  };

  const patchDraft = (patch: Partial<Draft>) => {
    setDraft((current) => (current ? { ...current, ...patch } : current));
  };

  const save = async () => {
    if (!draft) return;
    if (!draft.name.trim()) {
      setFormError("名称必填");
      return;
    }
    setSaving(true);
    setFormError(null);
    const body = {
      name: draft.name.trim(),
      description: draft.description,
      positive: draft.positive,
      negative: draft.negative,
      aliases: draft.kind === "character" ? draft.aliasesText : [],
      appearance: draft.kind === "character" ? draft.appearance : "",
      defaultSize: draft.defaultSize,
      defaultQuality: draft.defaultQuality,
      references: draft.references.map((ref) => ({
        assetId: ref.assetId,
        role: draft.kind === "character" ? "subject" : ref.role,
      })),
      enabled: draft.enabled,
    };
    try {
      if (draft.id) {
        await api.put<StyleProfile>(`${apiBase(draft.kind)}/${draft.id}`, body);
      } else {
        await api.post<StyleProfile>(apiBase(draft.kind), { ...body, kind: draft.kind });
      }
      setDraft(null);
      setNotice({ tone: "ok", text: draft.id ? "已保存" : "已创建" });
      load();
    } catch (e) {
      setFormError((e as Error).message || "保存失败");
    } finally {
      setSaving(false);
    }
  };

  const toggleEnabled = async (profile: StyleProfile) => {
    setBusyId(profile.id);
    setNotice(null);
    try {
      await api.put<StyleProfile>(`${apiBase(profile.kind)}/${profile.id}`, {
        enabled: !profile.enabled,
      });
      setNotice({ tone: "ok", text: `已${profile.enabled ? "停用" : "启用"}「${profile.name}」` });
      load();
    } catch (e) {
      setNotice({ tone: "error", text: (e as Error).message || "操作失败" });
    } finally {
      setBusyId(null);
    }
  };

  const remove = async (profile: StyleProfile) => {
    if (profile.builtin) {
      setNotice({ tone: "error", text: "内置预设不可删除，只能停用" });
      return;
    }
    if (!window.confirm(`删除${KIND_LABEL[profile.kind]}「${profile.name}」？`)) return;
    setBusyId(profile.id);
    setNotice(null);
    try {
      await api.delete(`${apiBase(profile.kind)}/${profile.id}`);
      if (draft?.id === profile.id) setDraft(null);
      setNotice({ tone: "ok", text: `已删除「${profile.name}」` });
      load();
    } catch (e) {
      setNotice({ tone: "error", text: (e as Error).message || "删除失败" });
    } finally {
      setBusyId(null);
    }
  };

  const toggleReference = (asset: Asset) => {
    if (!draft) return;
    const selected = draft.references.some((ref) => ref.assetId === asset.id);
    const references = selected
      ? draft.references.filter((ref) => ref.assetId !== asset.id)
      : [
          ...draft.references,
          {
            assetId: asset.id,
            role: draft.kind === "character" ? "subject" : "style",
          } as StyleReference,
        ];
    patchDraft({ references });
  };

  const setReferenceRole = (assetId: string, role: StyleReference["role"]) => {
    if (!draft) return;
    patchDraft({
      references: draft.references.map((ref) =>
        ref.assetId === assetId ? { ...ref, role } : ref
      ),
    });
  };

  const removeReference = (assetId: string) => {
    if (!draft) return;
    patchDraft({ references: draft.references.filter((ref) => ref.assetId !== assetId) });
  };

  return (
    <div style={{ display: "flex", height: "100%", minHeight: 0 }}>
      <div className="studio-main">
        <div className="studio-filter-row">
          <button
            className={`btn btn-text${filter === "all" ? " is-active" : ""}`}
            onClick={() => setFilter("all")}
          >
            全部 {profiles.length}
          </button>
          <button
            className={`btn btn-text${filter === "style" ? " is-active" : ""}`}
            onClick={() => setFilter("style")}
          >
            风格 {styleCount}
          </button>
          <button
            className={`btn btn-text${filter === "character" ? " is-active" : ""}`}
            onClick={() => setFilter("character")}
          >
            角色卡 {characterCount}
          </button>
          <span className="spacer" />
          <button className="btn btn-text" onClick={() => openCreate("style")}>
            <AddIcon size={16} /> 新建风格
          </button>
          <button className="btn btn-text" onClick={() => openCreate("character")}>
            <AddIcon size={16} /> 新建角色卡
          </button>
        </div>

        {notice && (
          <div className={`studio-note is-${notice.tone}`} style={{ padding: "8px 16px", margin: 0 }}>
            {notice.text}
          </div>
        )}

        <div style={{ flex: 1, minHeight: 0, overflow: "auto", padding: 16 }}>
          {loading ? (
            <div className="studio-loading">
              <span className="spinner" />
              加载中…
            </div>
          ) : error ? (
            <div className="chat-session-empty" style={{ paddingTop: 64 }}>
              <span className="chat-session-empty-icon">
                <StyleIcon size={40} />
              </span>
              <span>读不到风格档案</span>
              <span className="chat-session-empty-hint">{error}</span>
              <button className="btn btn-text" style={{ marginTop: 8 }} onClick={load}>
                重试
              </button>
            </div>
          ) : filtered.length === 0 ? (
            <div className="chat-session-empty" style={{ paddingTop: 64 }}>
              <span className="chat-session-empty-icon">
                <StyleIcon size={40} />
              </span>
              <span>{profiles.length === 0 ? "还没有风格档案" : "该类型下还没有档案"}</span>
              <span className="chat-session-empty-hint">
                风格档案把提示词片段、负向词和参考图打包在一起，agent 用「档案名/角色名」就能点名复用。
                内置的二次元设定板、官方立绘、Q 版、角色卡锚定可以直接启用。
              </span>
              <div style={{ display: "flex", gap: 8, marginTop: 8 }}>
                <button className="btn btn-text" onClick={() => openCreate("style")}>
                  新建风格
                </button>
                <button className="btn btn-text" onClick={() => openCreate("character")}>
                  新建角色卡
                </button>
              </div>
            </div>
          ) : (
            <div className="studio-style-grid">
              {filtered.map((profile) => {
                const refs = profile.references ?? [];
                return (
                  <article
                    key={profile.id}
                    className={`studio-style-card${profile.enabled ? "" : " is-disabled"}`}
                    onClick={() => openEdit(profile)}
                  >
                    <div className="studio-style-card-head">
                      <span className="studio-style-name" title={profile.name}>
                        {profile.name}
                      </span>
                      <span className="studio-chip">{KIND_LABEL[profile.kind]}</span>
                      {profile.builtin && <span className="studio-chip">内置</span>}
                      <span className={`studio-chip${profile.enabled ? " is-on" : ""}`}>
                        {profile.enabled ? "已启用" : "已停用"}
                      </span>
                    </div>

                    <div className="studio-style-thumbs">
                      {refs.length === 0 ? (
                        <div className="studio-style-thumb-empty">
                          <StyleIcon size={22} />
                          <span>无参考图</span>
                        </div>
                      ) : (
                        refs.slice(0, 3).map((ref) => (
                          <img
                            key={ref.assetId}
                            className="studio-style-thumb"
                            src={api.assetUrl(`api/assets/${ref.assetId}/thumb`)}
                            alt=""
                            loading="lazy"
                          />
                        ))
                      )}
                      {refs.length > 3 && (
                        <span className="studio-style-thumb-more">+{refs.length - 3}</span>
                      )}
                    </div>

                    <div className="studio-style-desc" title={profile.description || profile.positive}>
                      {trimSummary(profile.positive)}
                    </div>
                    <div className="studio-style-meta">
                      <span>{profile.defaultSize || "尺寸跟随会话"}</span>
                      <span>
                        {profile.defaultQuality === "draft"
                          ? "草稿"
                          : profile.defaultQuality === "final"
                            ? "正式"
                            : "档位跟随会话"}
                      </span>
                      <span>{refs.length} 张参考图</span>
                    </div>

                    <div
                      className="studio-style-card-actions"
                      onClick={(event) => event.stopPropagation()}
                    >
                      <button className="btn btn-text" onClick={() => openEdit(profile)}>
                        <EditIcon size={15} /> 编辑
                      </button>
                      <button
                        className="btn btn-text"
                        disabled={busyId === profile.id}
                        onClick={() => void toggleEnabled(profile)}
                      >
                        {profile.enabled ? "停用" : "启用"}
                      </button>
                      <span className="spacer" style={{ flex: 1 }} />
                      <button
                        className="btn btn-text danger"
                        disabled={profile.builtin || busyId === profile.id}
                        title={profile.builtin ? "内置预设不可删除，只能停用" : "删除"}
                        onClick={() => void remove(profile)}
                      >
                        <DeleteIcon size={15} />
                      </button>
                    </div>
                  </article>
                );
              })}
            </div>
          )}
        </div>
      </div>

      {draft && (
        <aside className="studio-inspector studio-style-editor">
          <div className="studio-style-editor-head">
            <div>
              <strong>
                {draft.id ? "编辑" : "新建"}
                {KIND_LABEL[draft.kind]}
              </strong>
              {draft.builtin && (
                <div className="studio-muted" style={{ fontSize: 12, marginTop: 2 }}>
                  内置预设：可停用、可改内容，不可删除。
                </div>
              )}
            </div>
            <button
              className="icon-btn on-variant"
              aria-label="关闭"
              onClick={() => setDraft(null)}
            >
              <CloseIcon size={18} />
            </button>
          </div>

          <div className="studio-style-form">
            <label className="studio-style-field">
              <span>名称</span>
              <input
                className="studio-input"
                value={draft.name}
                maxLength={64}
                placeholder={draft.kind === "style" ? "例如：厚涂水彩" : "例如：小雨"}
                onChange={(event) => patchDraft({ name: event.target.value })}
              />
            </label>

            <label className="studio-style-field">
              <span>类型</span>
              <select
                className="studio-input"
                value={draft.kind}
                disabled={Boolean(draft.id)}
                onChange={(event) => patchDraft({ kind: event.target.value as ProfileKind })}
              >
                <option value="style">风格档案</option>
                <option value="character">角色卡</option>
              </select>
            </label>

            <label className="studio-style-field">
              <span>描述</span>
              <textarea
                className="studio-input"
                rows={2}
                value={draft.description}
                placeholder="一句话说明它适合什么场景"
                onChange={(event) => patchDraft({ description: event.target.value })}
              />
            </label>

            {draft.kind === "character" && (
              <>
                <label className="studio-style-field">
                  <span>外观锚点</span>
                  <textarea
                    className="studio-input"
                    rows={2}
                    value={draft.appearance}
                    placeholder="发型、瞳色、服装、配饰等不能变的特征"
                    onChange={(event) => patchDraft({ appearance: event.target.value })}
                  />
                </label>
                <label className="studio-style-field">
                  <span>别名（逗号分隔）</span>
                  <input
                    className="studio-input"
                    value={draft.aliasesText}
                    placeholder="小雨，阿雨"
                    onChange={(event) => patchDraft({ aliasesText: event.target.value })}
                  />
                </label>
              </>
            )}

            <label className="studio-style-field">
              <span>正向片段（提示词）</span>
              <textarea
                className="studio-input"
                rows={5}
                value={draft.positive}
                placeholder="风格/画面描述，agent 会把它并进 prompt"
                onChange={(event) => patchDraft({ positive: event.target.value })}
              />
            </label>

            <label className="studio-style-field">
              <span>负向词</span>
              <textarea
                className="studio-input"
                rows={3}
                value={draft.negative}
                placeholder="不想要的效果，agent 会把它并进 negativePrompt"
                onChange={(event) => patchDraft({ negative: event.target.value })}
              />
            </label>

            <div className="studio-style-field-row">
              <label className="studio-style-field">
                <span>默认尺寸</span>
                <select
                  className="studio-input"
                  value={draft.defaultSize}
                  onChange={(event) => patchDraft({ defaultSize: event.target.value })}
                >
                  <option value="">跟随会话</option>
                  {SIZE_OPTIONS.map((size) => (
                    <option key={size} value={size}>
                      {size}
                    </option>
                  ))}
                  {draft.defaultSize && !SIZE_OPTIONS.includes(draft.defaultSize) && (
                    <option value={draft.defaultSize}>{draft.defaultSize}</option>
                  )}
                </select>
              </label>
              <label className="studio-style-field">
                <span>默认档位</span>
                <select
                  className="studio-input"
                  value={draft.defaultQuality}
                  onChange={(event) => patchDraft({ defaultQuality: event.target.value })}
                >
                  <option value="">跟随会话</option>
                  <option value="draft">草稿（省钱）</option>
                  <option value="final">正式</option>
                </select>
              </label>
            </div>

            <div className="studio-style-field">
              <span>参考图（从素材库选，标 style / subject）</span>
              {draft.references.length === 0 ? (
                <div className="studio-note is-info">还没有参考图。风格可标 style，角色卡固定 subject。</div>
              ) : (
                <div className="studio-style-ref-list">
                  {draft.references.map((ref) => (
                    <span className="studio-style-ref" key={ref.assetId}>
                      <img
                        src={api.assetUrl(`api/assets/${ref.assetId}/thumb`)}
                        alt=""
                        loading="lazy"
                      />
                      {draft.kind === "character" ? (
                        <span>subject</span>
                      ) : (
                        <select
                          value={ref.role}
                          aria-label="参考图角色"
                          onChange={(event) =>
                            setReferenceRole(ref.assetId, event.target.value as StyleReference["role"])
                          }
                        >
                          <option value="style">style</option>
                          <option value="subject">subject</option>
                        </select>
                      )}
                      <button
                        type="button"
                        className="studio-style-ref-remove"
                        aria-label="移除参考图"
                        onClick={() => removeReference(ref.assetId)}
                      >
                        ×
                      </button>
                    </span>
                  ))}
                </div>
              )}
              <button
                type="button"
                className="btn btn-text"
                style={{ alignSelf: "flex-start" }}
                onClick={() => setPickerOpen((open) => !open)}
              >
                {pickerOpen ? "收起素材库" : "从素材库选择"}
              </button>
              {pickerOpen && (
                <div className="studio-style-picker">
                  {assets.length === 0 ? (
                    <div className="studio-note is-info" style={{ gridColumn: "1 / -1" }}>
                      素材库还没有图片。先到「创作」生成或到「素材」上传。
                    </div>
                  ) : (
                    assets.map((asset) => {
                      const selected = draft.references.some((ref) => ref.assetId === asset.id);
                      return (
                        <button
                          type="button"
                          key={asset.id}
                          className={selected ? "is-selected" : ""}
                          title={asset.prompt ?? asset.id}
                          onClick={() => toggleReference(asset)}
                        >
                          <img
                            src={api.assetUrl(`api/assets/${asset.id}/thumb`)}
                            alt={asset.prompt ?? ""}
                            loading="lazy"
                          />
                          {selected && <span className="studio-style-picker-check">✓</span>}
                        </button>
                      );
                    })
                  )}
                </div>
              )}
            </div>

            <label className="studio-style-checkbox">
              <input
                type="checkbox"
                checked={draft.enabled}
                onChange={(event) => patchDraft({ enabled: event.target.checked })}
              />
              启用（停用后 agent 点名会被拒绝）
            </label>

            {formError && <div className="studio-note is-error">{formError}</div>}

            <div className="studio-style-editor-actions">
              <button className="btn btn-primary" disabled={saving} onClick={() => void save()}>
                {saving ? "保存中…" : "保存"}
              </button>
              <button className="btn btn-text" disabled={saving} onClick={() => setDraft(null)}>
                取消
              </button>
              <span style={{ flex: 1 }} />
              {draft.id && (
                <button
                  className="btn btn-text danger"
                  disabled={draft.builtin || saving}
                  title={draft.builtin ? "内置预设不可删除，只能停用" : "删除"}
                  onClick={() => {
                    const profile = profiles.find((item) => item.id === draft.id);
                    if (profile) void remove(profile);
                  }}
                >
                  <DeleteIcon size={15} /> 删除
                </button>
              )}
            </div>
          </div>
        </aside>
      )}
    </div>
  );
}
