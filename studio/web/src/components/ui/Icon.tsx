// 图标集（docs/studio.md §9.2）：1.5px 线性、不填色。只加真正用到的图标。
import React from "react";

export type IconName =
  | "pen"
  | "image"
  | "tag"
  | "layers"
  | "sliders"
  | "download"
  | "upload"
  | "columns"
  | "star"
  | "trash"
  | "x"
  | "back"
  | "plus"
  | "search"
  | "check"
  | "film"
  | "alert"
  | "user"
  | "lock"
  | "terminal"
  | "folder";

const PATHS: Record<IconName, React.ReactNode> = {
  pen: (
    <>
      <path d="M2.5 13.5l.8-2.8L10 4a1.4 1.4 0 0 1 2 2l-6.7 6.7-2.8.8z" />
      <path d="M9 5l2 2" />
    </>
  ),
  image: (
    <>
      <rect x="2" y="3" width="12" height="10" />
      <circle cx="5.5" cy="6.5" r="0.9" />
      <path d="M2 12.5l3.5-3.5 2.5 2.5 3-3 3 3" />
    </>
  ),
  tag: (
    <>
      <path d="M2 2h5l7 7-5 5-7-7V2z" />
      <circle cx="5.2" cy="5.2" r="0.9" />
    </>
  ),
  layers: (
    <>
      <path d="M8 2l6 3-6 3-6-3 6-3z" />
      <path d="M2 8.5l6 3 6-3" />
      <path d="M2 11.5l6 3 6-3" />
    </>
  ),
  sliders: (
    <>
      <path d="M2.5 5.5h11" />
      <circle cx="6" cy="5.5" r="1.6" />
      <path d="M2.5 10.5h11" />
      <circle cx="10" cy="10.5" r="1.6" />
    </>
  ),
  download: (
    <>
      <path d="M8 2.5v7" />
      <path d="M4.5 6l3.5 3.5L11.5 6" />
      <path d="M3 13h10" />
    </>
  ),
  upload: (
    <>
      <path d="M8 9.5v-7" />
      <path d="M4.5 6L8 2.5 11.5 6" />
      <path d="M3 13h10" />
    </>
  ),
  columns: (
    <>
      <rect x="2" y="3" width="5" height="10" />
      <rect x="9" y="3" width="5" height="10" />
    </>
  ),
  star: (
    <path d="M8 2.2l1.7 3.7 4.1.5-3 2.9.8 4-3.6-2-3.6 2 .8-4-3-2.9 4.1-.5L8 2.2z" />
  ),
  trash: (
    <>
      <path d="M3 4.5h10" />
      <path d="M6 4.5V2.8h4v1.7" />
      <path d="M4.5 4.5l.6 9h5.8l.6-9" />
    </>
  ),
  x: <path d="M4 4l8 8M12 4l-8 8" />,
  back: <path d="M10.5 3L5.5 8l5 5" />,
  plus: <path d="M8 3v10M3 8h10" />,
  search: (
    <>
      <circle cx="7" cy="7" r="4" />
      <path d="M10.2 10.2L14 14" />
    </>
  ),
  check: <path d="M3 8.5l3.5 3.5L13.5 4.5" />,
  film: (
    <>
      <rect x="2" y="3" width="12" height="10" />
      <path d="M5.5 3v10M10.5 3v10" />
    </>
  ),
  user: (
    <>
      <circle cx="8" cy="5.5" r="2.6" />
      <path d="M3 13.5c.7-2.6 2.6-4 5-4s4.3 1.4 5 4" />
    </>
  ),
  lock: (
    <>
      <rect x="3" y="7" width="10" height="6.5" />
      <path d="M5.5 7V5a2.5 2.5 0 0 1 5 0v2" />
      <path d="M8 9.5v1.5" />
    </>
  ),
  terminal: (
    <>
      <rect x="2.5" y="3.5" width="11" height="9" />
      <path d="M5 6l2 1.5L5 9" />
      <path d="M8.5 9.5h3" />
    </>
  ),
  folder: (
    <>
      <path d="M1.8 4h4.2l1.4 1.8h6.8v7H1.8z" />
      <path d="M1.8 7.2h12.4" />
    </>
  ),
  alert: (
    <>
      <circle cx="8" cy="8" r="6" />
      <path d="M8 4.5v4" />
      <path d="M8 11.4v.1" />
    </>
  ),
};

export default function Icon({
  name,
  small,
  className,
}: {
  name: IconName;
  small?: boolean;
  className?: string;
}) {
  return (
    <svg
      viewBox="0 0 16 16"
      className={`icon${small ? " icon-sm" : ""}${className ? ` ${className}` : ""}`}
      aria-hidden="true"
    >
      {PATHS[name]}
    </svg>
  );
}
