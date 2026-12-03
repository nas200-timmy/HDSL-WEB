import React from "react";

// 空态（§9.4）：一句话 + 一个动作，不画插画。
export default function Empty({
  children,
  action,
}: {
  children: React.ReactNode;
  action?: React.ReactNode;
}) {
  return (
    <div className="empty">
      <span className="empty-text">{children}</span>
      {action}
    </div>
  );
}
