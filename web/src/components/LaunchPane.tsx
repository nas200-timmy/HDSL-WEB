// ---------------------------------------------------------------------------
// Launch pane (bottom-right of the home page): launch/stop the current
// instance plus the drop-up instance switcher (docs/ui-spec.md §3).
// ---------------------------------------------------------------------------

import { useState } from "react";
import { useNavigate } from "react-router-dom";
import { Icon } from "../icons";
import { brandToRef, running, toRef, useStore, type InstanceRef } from "../store";
import { PopupMenu, ProgressBar, useToast, type MenuItem } from "../ui";
import { TerminalButton } from "../components/TerminalOverlay";

export default function LaunchPane() {
  const store = useStore();
  const toast = useToast();
  const navigate = useNavigate();
  const [anchor, setAnchor] = useState<{ x: number; y: number } | null>(null);
  const [busy, setBusy] = useState(false);
  const current = store.current;
  const isRunning = current ? running(current.state) : false;

  const allInstances: InstanceRef[] = [
    ...store.dshInstances.map(toRef),
    ...store.externalInstances.map(brandToRef),
  ];

  const items: MenuItem[] = allInstances.map((ref) => ({
    label: `${ref.name} · ${ref.version}`,
    icon: ref.family === "dsh" ? "STADIA_CONTROLLER" : "PUBLIC",
    onClick: () => store.selectCurrent(ref),
  }));

  const activeTasks = store.tasks.filter(
    (task) => task.state === "running" && task.instance && current && task.instance === current.id,
  );

  const toggle = async () => {
    if (!current) {
      navigate("/download");
      return;
    }
    setBusy(true);
    try {
      const error = isRunning ? await store.stop(current) : await store.launch(current);
      if (error) {
        toast(error, true);
      } else {
        setTimeout(() => {
          void store.refreshInstances();
          void store.refreshExternal();
        }, 300);
      }
    } finally {
      setBusy(false);
    }
  };

  return (
    <>
      {activeTasks.length > 0 && (
        <div className="launch-status card">
          {activeTasks.map((task) => (
            <div key={task.id} style={{ padding: 4 }}>
              <div className="comp-sub">{task.message ?? task.title ?? "处理中…"}</div>
              <ProgressBar fraction={task.fraction} />
            </div>
          ))}
        </div>
      )}
      <div className="launch-pane">
        <button className="launch-main" onClick={toggle} disabled={busy || (current?.kind === "tui")}>
          <span className="launch-action">
            {current == null ? "安装新实例" : isRunning ? "停止" : "启动"}
          </span>
          <span className="launch-detail">
            {current ? `${current.name} · ${current.version}` : "尚无实例"}
          </span>
        </button>
        <div className="launch-divider" />
        <button
          className="launch-menu-btn"
          title="选择实例"
          onClick={(event) => {
            const rect = (event.currentTarget as HTMLElement).getBoundingClientRect();
            setAnchor({ x: rect.left, y: rect.top - 4 });
          }}
        >
          <Icon name="ARROW_DROP_UP" size={18} />
        </button>
      </div>
      {anchor && (
        <PopupMenu
          anchor={anchor}
          items={items.length > 0 ? items : [{ label: "尚无实例", disabled: true, onClick: () => {} }]}
          onClose={() => setAnchor(null)}
        />
      )}
      {current && <TerminalButton ref_={current} compact />}
    </>
  );
}
