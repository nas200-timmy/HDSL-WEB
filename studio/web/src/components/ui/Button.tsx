import React from "react";
import Icon, { IconName } from "./Icon";

type Variant = "default" | "primary" | "ghost" | "danger";

// 按钮原语：primary（主操作）/ ghost（弱操作）/ danger（危险描边）。
// busy = 进行中（禁用 + aria-busy），不画 spinner——暗房不用假动效。
export default function Button({
  variant = "default",
  size,
  busy,
  icon,
  className,
  children,
  ...rest
}: {
  variant?: Variant;
  size?: "sm";
  busy?: boolean;
  icon?: IconName;
  className?: string;
  children?: React.ReactNode;
} & React.ButtonHTMLAttributes<HTMLButtonElement>) {
  const cls = [
    "btn",
    variant === "primary" && "btn-primary",
    variant === "ghost" && "btn-ghost",
    variant === "danger" && "btn-danger",
    size === "sm" && "btn-sm",
    className,
  ]
    .filter(Boolean)
    .join(" ");
  return (
    <button className={cls} disabled={busy || rest.disabled} aria-busy={busy || undefined} {...rest}>
      {icon && <Icon name={icon} small={size === "sm"} />}
      {children}
    </button>
  );
}
