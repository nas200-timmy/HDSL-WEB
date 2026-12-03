import React, { useEffect } from "react";
import Button from "./Button";

// Dialog：模态浮层（全站唯一允许一层投影的地方）。Esc 或点背板关闭。
export default function Dialog({
  title,
  onClose,
  children,
  actions,
}: {
  title: React.ReactNode;
  onClose: () => void;
  children?: React.ReactNode;
  actions?: React.ReactNode;
}) {
  useEffect(() => {
    const onKey = (e: KeyboardEvent) => {
      if (e.key === "Escape") onClose();
    };
    window.addEventListener("keydown", onKey);
    return () => window.removeEventListener("keydown", onKey);
  }, [onClose]);

  return (
    <div className="dialog-backdrop" onClick={onClose}>
      <div className="popover dialog" role="dialog" aria-modal="true" onClick={(e) => e.stopPropagation()}>
        <h2 className="dialog-title">{title}</h2>
        {children}
        <div className="dialog-actions">
          {actions ?? <Button onClick={onClose}>关闭</Button>}
        </div>
      </div>
    </div>
  );
}
