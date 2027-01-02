// Ported from mcode-webui/minimax-code (MIT) — see ../UPSTREAM.md for the source commit and the
// adaptations made for this repository. Class names and behaviour are kept as upstream wrote them.
//
// Reduced port: the variant/size class contract is upstream's verbatim, so `button.css` applies
// unchanged. What is dropped is what the model picker never uses — the page-loading skeleton
// projection, the shared feedback loading overlay and the content-gap layout type.

import {
  forwardRef,
  type AnchorHTMLAttributes,
  type ButtonHTMLAttributes,
  type MouseEvent,
  type ReactElement,
  type ReactNode,
} from "react";

/** The variants the client's callers need today. */
export type WebuiButtonVariant =
  | "secondary"
  | "surface"
  | "primary"
  | "muted"
  | "danger"
  | "danger-soft"
  | "plain"
  | "outline"
  | "outline-secondary"
  | "outline-highlight"
  | "quiet-highlight"
  | "quiet-secondary"
  | "quiet-subtle"
  | "accent-toggle"
  | "send-action"
  | "surface-quiet"
  | "quiet-action"
  | "segmented"
  | "selectable-row"
  | "accent"
  | "grouped";

/** The sizes the client's callers need today. */
export type WebuiButtonSize =
  | "regular"
  | "compact"
  | "header"
  | "panel"
  | "dialog"
  | "inline"
  | "inline-dense"
  | "inline-tiny"
  | "action"
  | "pill"
  | "pill-compact"
  | "rail"
  | "option"
  | "content"
  | "composer-action"
  | "menu-trigger"
  | "heatmap-cell"
  | "row";

const VARIANT_CLASS: Record<WebuiButtonVariant, string> = {
  secondary: "webui-mavis-button-gray",
  surface: "webui-mavis-button-surface",
  primary: "webui-mavis-button-black",
  muted: "webui-mavis-button-muted",
  danger: "webui-mavis-button-danger",
  "danger-soft": "webui-mavis-button-danger-soft",
  plain: "webui-mavis-button-plain",
  outline: "webui-mavis-button-outline",
  "outline-secondary": "webui-mavis-button-outline-secondary",
  "outline-highlight": "webui-mavis-button-outline-highlight",
  "quiet-highlight": "webui-mavis-button-quiet-highlight",
  "quiet-secondary": "webui-mavis-button-quiet-secondary",
  "quiet-subtle": "webui-mavis-button-quiet-subtle",
  "accent-toggle": "webui-mavis-button-accent-toggle",
  "send-action": "webui-mavis-button-send-action",
  "surface-quiet": "webui-mavis-button-surface-quiet",
  "quiet-action": "webui-mavis-button-quiet-action",
  segmented: "webui-mavis-button-segmented",
  "selectable-row": "webui-mavis-button-selectable-row",
  accent: "webui-mavis-button-accent",
  grouped: "webui-mavis-button-grouped",
};

const SIZE_CLASS: Record<WebuiButtonSize, string> = {
  regular: "webui-mavis-button-regular",
  compact: "webui-mavis-button-compact",
  header: "webui-mavis-button-header",
  panel: "webui-mavis-button-panel",
  dialog: "webui-mavis-button-dialog",
  inline: "webui-mavis-button-inline",
  "inline-dense": "webui-mavis-button-inline-dense",
  "inline-tiny": "webui-mavis-button-inline-tiny",
  action: "webui-mavis-button-action",
  pill: "webui-mavis-button-pill",
  "pill-compact": "webui-mavis-button-pill-compact",
  rail: "webui-mavis-button-rail",
  option: "webui-mavis-button-option",
  content: "webui-mavis-button-content",
  "composer-action": "webui-mavis-button-composer-action",
  "menu-trigger": "webui-mavis-button-menu-trigger",
  "heatmap-cell": "webui-mavis-button-heatmap-cell",
  row: "webui-mavis-button-row",
};

function buttonClasses(variant: WebuiButtonVariant, size: WebuiButtonSize, className?: string): string {
  return ["webui-mavis-button", "webui-motion-feedback", VARIANT_CLASS[variant], SIZE_CLASS[size], className]
    .filter((entry) => Boolean(entry && entry.length > 0))
    .join(" ");
}

export interface WebuiButtonProps extends Omit<ButtonHTMLAttributes<HTMLButtonElement>, "className" | "onClick"> {
  readonly variant: WebuiButtonVariant;
  readonly size?: WebuiButtonSize;
  /** The caller's layout only — never the control's states or appearance. */
  readonly className?: string;
  readonly children?: ReactNode;
  readonly onClick?: (event: MouseEvent<HTMLButtonElement>) => void;
}

/** A button whose states belong to the shared layer. `type="button"` is the default on purpose. */
export const WebuiButton = forwardRef<HTMLButtonElement, WebuiButtonProps>(function WebuiButton(
  { variant, size = "regular", className, children, type = "button", onClick, disabled = false, ...rest },
  ref,
): ReactElement {
  return (
    <button
      ref={ref}
      type={type}
      className={buttonClasses(variant, size, className)}
      {...rest}
      disabled={disabled}
      onClick={onClick}
    >
      {children}
    </button>
  );
});

export interface WebuiButtonLinkProps extends Omit<AnchorHTMLAttributes<HTMLAnchorElement>, "className"> {
  readonly variant: WebuiButtonVariant;
  readonly size?: WebuiButtonSize;
  readonly className?: string;
  readonly children?: ReactNode;
}

/** A link that looks like a button: the same contract and the same appearance. */
export const WebuiButtonLink = forwardRef<HTMLAnchorElement, WebuiButtonLinkProps>(
  function WebuiButtonLink({ variant, size = "regular", className, children, ...rest }, ref): ReactElement {
    return (
      <a ref={ref} className={buttonClasses(variant, size, className)} {...rest}>
        {children}
      </a>
    );
  },
);

export interface WebuiIconButtonProps extends Omit<ButtonHTMLAttributes<HTMLButtonElement>, "className" | "children" | "onClick"> {
  /** The accessible name. An icon-only control has no text of its own. */
  readonly label: string;
  readonly tone?: "surface" | "bare" | "inverse";
  readonly size?: "regular" | "compact" | "micro" | "panel" | "rail";
  readonly className?: string;
  readonly children?: ReactNode;
  readonly onClick?: (event: MouseEvent<HTMLButtonElement>) => void;
}

/** An icon-only button: the same ownership split, at the size a header or a row uses for a glyph. */
export const WebuiIconButton = forwardRef<HTMLButtonElement, WebuiIconButtonProps>(
  function WebuiIconButton(
    { label, tone = "surface", size = "regular", className, children, type = "button", onClick, disabled = false, ...rest },
    ref,
  ): ReactElement {
    const classes = [
      "webui-icon-button",
      "webui-motion-feedback",
      tone === "bare" ? "webui-icon-button--bare" : "",
      tone === "inverse" ? "webui-icon-button--inverse" : "",
      size === "compact" ? "webui-icon-button--compact" : "",
      size === "micro" ? "webui-icon-button--micro" : "",
      size === "panel" ? "webui-icon-button--panel" : "",
      size === "rail" ? "webui-icon-button--rail" : "",
      className,
    ]
      .filter(Boolean)
      .join(" ");
    return (
      <button
        ref={ref}
        type={type}
        className={classes}
        aria-label={label}
        {...rest}
        disabled={disabled}
        onClick={onClick}
      >
        {children}
      </button>
    );
  },
);
