import React from "react";

// 表格原语：只是类名约定，保证全站表格一张脸。
export function Table({ children }: { children: React.ReactNode }) {
  return <table className="st-table">{children}</table>;
}

export function Th({ children }: { children?: React.ReactNode }) {
  return <th>{children}</th>;
}

export function Td({
  children,
  className,
  colSpan,
  align,
  style,
}: {
  children?: React.ReactNode;
  className?: string;
  colSpan?: number;
  align?: "right";
  style?: React.CSSProperties;
}) {
  return (
    <td
      colSpan={colSpan}
      className={className}
      style={{ ...(align === "right" ? { textAlign: "right" as const } : {}), ...style }}
    >
      {children}
    </td>
  );
}
