import { ICON_PATHS } from "./icons-paths";

export function Icon({ name, size = 24, className }: { name: string; size?: number; className?: string }) {
  const path = ICON_PATHS[name] ?? "";
  return (
    <svg
      className={className}
      width={size}
      height={size}
      viewBox="0 0 24 24"
      fill="currentColor"
      aria-hidden="true"
    >
      <path d={path} />
    </svg>
  );
}
