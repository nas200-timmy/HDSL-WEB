import { useCallback, useEffect, useRef, useState } from "react";
import { api, Asset, Board } from "../api";
import CompareView from "../components/CompareView";
import Inspector from "../components/Inspector";
import {
  Button,
  Dialog,
  Empty,
  Input,
  Menu,
  MenuItem,
  useToast,
} from "../components/ui";

// 素材页（§9.3）：接触印样网格 + 板侧栏 + 多选批量 + 右侧检查器。
// 导入 = 拖拽 / 粘贴（§2.12 采集入口）。
export default function Assets() {
  const toast = useToast();
  const [assets, setAssets] = useState<Asset[]>([]);
  const [boards, setBoards] = useState<Board[]>([]);
  const [board, setBoard] = useState<string | null>(null);
  const [q, setQ] = useState("");
  const [selected, setSelected] = useState<Set<string>>(new Set());
  const [openId, setOpenId] = useState<string | null>(null);
  const [comparing, setComparing] = useState(false);
  const [confirmDelete, setConfirmDelete] = useState(false);
  const [dragOver, setDragOver] = useState(false);
  const fileInput = useRef<HTMLInputElement>(null);

  const load = useCallback(() => {
    const params = new URLSearchParams({ limit: "500" });
    if (q) params.set("q", q);
    if (board) params.set("board", board);
    api.get<Asset[]>(`assets?${params}`).then(setAssets).catch(() => {});
  }, [q, board]);

  const loadBoards = useCallback(() => {
    api.get<Board[]>("boards").then(setBoards).catch(() => {});
  }, []);

  useEffect(() => {
    load();
    loadBoards();
    const es = new EventSource("api/job-events/anything?topic=jobs");
    es.onmessage = () => load();
    return () => es.close();
  }, [load, loadBoards]);

  const toggle = (id: string, e: React.MouseEvent) => {
    if (e.ctrlKey || e.metaKey) {
      setSelected((s) => {
        const next = new Set(s);
        if (next.has(id)) next.delete(id);
        else next.add(id);
        return next;
      });
    } else {
      setOpenId(id);
    }
  };

  const batch = async (action: string, extra?: Record<string, unknown>) => {
    if (selected.size === 0) return;
    await api.post("assets-batch", { assetIds: [...selected], action, ...extra }).catch(() => {});
    setSelected(new Set());
    load();
  };

  const importFiles = async (files: FileList | File[]) => {
    const form = new FormData();
    for (const f of files) form.append("files", f);
    await fetch("api/import", { method: "POST", body: form, credentials: "same-origin" })
      .then(() => {
        load();
        toast("ok", `导入 ${files.length} 张（已尝试解析内嵌配方）`);
      })
      .catch(() => toast("error", "导入失败"));
  };

  useEffect(() => {
    const onPaste = (e: ClipboardEvent) => {
      const files = [...(e.clipboardData?.files ?? [])];
      if (files.length > 0) importFiles(files);
    };
    window.addEventListener("paste", onPaste);
    return () => window.removeEventListener("paste", onPaste);
  }, []);

  const openAsset = assets.find((a) => a.id === openId) ?? null;
  const normalBoards = boards.filter((b) => b.kind === "normal");

  return (
    <div
      className="assets-layout"
      onDragOver={(e) => {
        e.preventDefault();
        setDragOver(true);
      }}
      onDragLeave={() => setDragOver(false)}
      onDrop={(e) => {
        e.preventDefault();
        setDragOver(false);
        if (e.dataTransfer.files.length) importFiles(e.dataTransfer.files);
      }}
    >
      <aside className="assets-boards">
        <div
          className={`board-item${board === null ? " is-active" : ""}`}
          onClick={() => setBoard(null)}
        >
          全部素材
        </div>
        {boards.map((b) => (
          <div
            key={b.id}
            className={`board-item${board === b.id ? " is-active" : ""}`}
            onClick={() => setBoard(b.id)}
          >
            {b.name} <span className="board-count">({b.count})</span>
          </div>
        ))}
        <NewBoard onCreated={loadBoards} />
      </aside>

      <div className="assets-main">
        <div className="assets-toolbar">
          <Input
            placeholder="搜索提示词 / 标签（/）"
            value={q}
            onChange={(e) => setQ(e.target.value)}
            className="search-input"
          />
          <Button icon="download" onClick={() => fileInput.current?.click()}>
            导入
          </Button>
          <input
            ref={fileInput}
            type="file"
            multiple
            accept="image/*"
            className="hidden"
            onChange={(e) => e.target.files && importFiles(e.target.files)}
          />
          <span className="dim text-xs">拖拽或 Ctrl-V 粘贴也能导入</span>
          <span className="spacer" />
          {selected.size > 0 && (
            <>
              <span className="mono dim text-xs">已选 {selected.size}</span>
              {selected.size >= 2 && (
                <Button size="sm" icon="columns" onClick={() => setComparing(true)}>
                  对比
                </Button>
              )}
              <Button size="sm" icon="star" onClick={() => batch("favorite")}>
                收藏
              </Button>
              {normalBoards.length > 0 && (
                <Menu trigger={<Button size="sm">入板</Button>}>
                  {normalBoards.map((b) => (
                    <MenuItem
                      key={b.id}
                      onClick={() =>
                        api
                          .post(`boards/${b.id}/assets`, { assetIds: [...selected] })
                          .then(() => {
                            setSelected(new Set());
                            loadBoards();
                            toast("ok", `已入板「${b.name}」`);
                          })
                          .catch(() => toast("error", "入板失败"))
                      }
                    >
                      {b.name}
                    </MenuItem>
                  ))}
                </Menu>
              )}
              <Button
                size="sm"
                icon="upload"
                onClick={() => window.open(`api/export?ids=${[...selected].join(",")}`, "_blank")}
              >
                导出 zip
              </Button>
              <Button size="sm" variant="danger" icon="trash" onClick={() => setConfirmDelete(true)}>
                删除
              </Button>
            </>
          )}
        </div>

        {assets.length === 0 ? (
          <Empty
            action={
              <a href="#/" className="link-accent">
                做第一张图
              </a>
            }
          >
            素材库还是空的。
          </Empty>
        ) : (
          <div className="contact-grid">
            {assets.map((a) => (
              <Cell key={a.id} asset={a} selected={selected.has(a.id)} onClick={(e) => toggle(a.id, e)} />
            ))}
          </div>
        )}
        {dragOver && <div className="drag-overlay">松开导入（会尝试解析内嵌配方）</div>}
      </div>

      {comparing && (
        <CompareView assets={assets.filter((a) => selected.has(a.id))} onClose={() => setComparing(false)} />
      )}

      {confirmDelete && (
        <Dialog
          title={`删除 ${selected.size} 张素材？`}
          onClose={() => setConfirmDelete(false)}
          actions={
            <>
              <Button variant="ghost" onClick={() => setConfirmDelete(false)}>
                取消
              </Button>
              <Button
                variant="danger"
                onClick={() => {
                  setConfirmDelete(false);
                  batch("delete");
                  toast("info", "已移入回收站");
                }}
              >
                删除
              </Button>
            </>
          }
        >
          <p className="dim text-sm m0">
            素材进回收站，不会立刻消失；引用它们的血缘链会保留。
          </p>
        </Dialog>
      )}

      {openAsset && !comparing && (
        <Inspector
          asset={openAsset}
          onClose={() => setOpenId(null)}
          onChanged={load}
          onOpen={(id) => setOpenId(id)}
        />
      )}
    </div>
  );
}

function NewBoard({ onCreated }: { onCreated: () => void }) {
  const [name, setName] = useState("");
  const create = async () => {
    if (!name.trim()) return;
    await api.post("boards", { name: name.trim() });
    setName("");
    onCreated();
  };
  return (
    <div className="new-board">
      <Input
        small
        placeholder="新建板 ↵"
        value={name}
        onChange={(e) => setName(e.target.value)}
        onKeyDown={(e) => e.key === "Enter" && create()}
      />
    </div>
  );
}

// 格子 hover 参数行用 CSS 完成（.cell-meta），不再每格一个 React state。
function Cell({
  asset,
  selected,
  onClick,
}: {
  asset: Asset;
  selected: boolean;
  onClick: (e: React.MouseEvent) => void;
}) {
  return (
    <div className={`cell${selected ? " is-selected" : ""}`} onClick={onClick} tabIndex={0}>
      <img className="bleed" src={`api/assets/${asset.id}/thumb`} alt={asset.prompt ?? ""} loading="lazy" />
      <div className="cell-meta">
        <span className="cell-meta-label">
          {asset.seed != null ? `seed ${asset.seed}` : asset.source}
          {asset.favorite ? " · ★" : ""}
        </span>
        <span className="cell-meta-hint">Ctrl+点 多选</span>
      </div>
    </div>
  );
}
