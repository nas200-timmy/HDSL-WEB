// Ported from mcode-webui/minimax-code (MIT) — see ../UPSTREAM.md for the source commit and the
// adaptations made for this repository. Class names and behaviour are kept as upstream wrote them.
//
// Reduced port of the shared dropdown skeleton. It keeps what the model picker depends on —
// the caller's own open state, the portal + viewport placement, the exit animation, the
// outside-press and Escape dismissal, and the `onManagedRoute` hook the picker uses to step
// back from a folder to the root list before it closes.
//
// What is dropped is the overlay coordinator stack (`overlay-coordinator`, `overlay-listeners`,
// `page`, `browser-capabilities`): this repository has no app-level layer registry, and the two
// popups the picker opens are mutually exclusive, so the dismissal is answered by one document
// listener per open popup.

import {
  useCallback,
  useEffect,
  useId,
  useLayoutEffect,
  useRef,
  useState,
  type CSSProperties,
  type HTMLAttributes,
  type KeyboardEvent,
  type ReactElement,
  type ReactNode,
  type RefObject,
} from "react";
import { createPortal } from "react-dom";
import {
  placeWebuiDropdown,
  type WebuiDropdownAlign,
  type WebuiDropdownAnchorRect,
  type WebuiDropdownCollision,
  type WebuiDropdownPlacement,
  type WebuiDropdownSide,
  type WebuiDropdownWidth,
} from "../projection/dropdown-placement.ts";

export type {
  WebuiDropdownAlign,
  WebuiDropdownAnchorRect,
  WebuiDropdownCollision,
  WebuiDropdownPlacement,
  WebuiDropdownSide,
  WebuiDropdownWidth,
};

/** How long the exit animation runs; the stylesheet reads the same number. */
export const WEBUI_DROPDOWN_EXIT_MS = 120;

const useIsomorphicLayoutEffect = typeof window === "undefined" ? useEffect : useLayoutEffect;

/** What the trigger receives. */
export interface WebuiDropdownTriggerProps {
  readonly onClick: () => void;
  readonly onKeyDown: (event: KeyboardEvent) => void;
  readonly "aria-expanded": boolean;
  readonly "aria-haspopup": "menu" | "listbox" | "dialog";
  readonly "aria-controls"?: string;
  readonly id: string;
  readonly ref: (node: HTMLElement | null) => void;
}

export interface WebuiDropdownProps {
  readonly open: boolean;
  readonly onOpen: () => void;
  readonly onClose: () => void;
  readonly trigger?: (props: WebuiDropdownTriggerProps) => ReactNode;
  readonly children: ReactNode;
  readonly className?: string;
  readonly wrapperClassName?: string;
  readonly testId?: string;
  readonly popupDataAttributes?: Readonly<Record<string, string>>;
  readonly role?: "menu" | "listbox" | "dialog" | "presentation";
  readonly triggerHasPopup?: "menu" | "listbox" | "dialog";
  readonly ariaLabel?: string;
  readonly labelledBy?: string;
  readonly side?: WebuiDropdownSide;
  readonly align?: WebuiDropdownAlign;
  readonly width?: WebuiDropdownWidth;
  readonly offset?: number;
  readonly placementKey?: string | number;
  readonly anchorRect?: () => WebuiDropdownAnchorRect | undefined;
  readonly anchorElementRef?: RefObject<HTMLElement | null>;
  readonly placement?: WebuiDropdownPlacement;
  readonly collision?: WebuiDropdownCollision;
  /** Accepted for signature parity with upstream; the reduced port has no layer registry. */
  readonly managed?: true;
  readonly managedLayerId?: string;
  readonly managedDismissal?: "dismissible" | "blocked" | "deferred";
  /**
   * How the popup answers a dismissal aimed at it. Supplied by a popup with its own semantics
   * (the model picker steps back from a folder to its list before it closes); when absent the
   * popup closes and returns focus to its trigger.
   */
  readonly onManagedRoute?: (
    route: "handle" | "request-close" | "block" | "ignore",
    event?: {
      readonly kind: "escape" | "pointerdown";
      readonly insideLayerIds: readonly string[];
    },
  ) => void;
}

/** A positioned flyout surface with the shared presence contract. */
export function WebuiFlyoutSurface({
  present,
  className,
  children,
  ...attributes
}: Omit<HTMLAttributes<HTMLDivElement>, "children"> & {
  readonly present: boolean;
  readonly kind?: "content" | "dialog";
  readonly children: ReactNode;
}): ReactElement | null {
  if (!present) return null;
  return (
    <div {...attributes} className={`webui-flyout-surface${className ? ` ${className}` : ""}`}>
      {children}
    </div>
  );
}

export function WebuiDropdown({
  open,
  onOpen,
  onClose,
  trigger,
  children,
  className,
  wrapperClassName,
  testId,
  popupDataAttributes,
  role = "menu",
  triggerHasPopup,
  ariaLabel,
  labelledBy,
  side = "bottom",
  align = "start",
  width = "content",
  offset = 4,
  placementKey,
  anchorRect,
  anchorElementRef,
  placement,
  collision = "none",
  onManagedRoute,
}: WebuiDropdownProps): ReactElement {
  const wrapperRef = useRef<HTMLDivElement | null>(null);
  const triggerRef = useRef<HTMLElement | null>(null);
  const popupRef = useRef<HTMLDivElement | null>(null);
  const popupId = useId();
  const triggerId = useId();
  const [mounted, setMounted] = useState(open);
  const [leaving, setLeaving] = useState(false);
  const [applied, setApplied] = useState<CSSProperties>({});
  const [openedSide, setOpenedSide] = useState<WebuiDropdownSide>(side);

  // The caller's callbacks are read through refs so an inline arrow does not re-place the popup.
  const anchorRectRef = useRef(anchorRect);
  anchorRectRef.current = anchorRect;
  const anchorElementRefRef = useRef(anchorElementRef);
  anchorElementRefRef.current = anchorElementRef;
  const placementRef = useRef(placement);
  placementRef.current = placement;
  const onCloseRef = useRef(onClose);
  onCloseRef.current = onClose;
  const onManagedRouteRef = useRef(onManagedRoute);
  onManagedRouteRef.current = onManagedRoute;

  useEffect(() => {
    if (open) {
      setMounted(true);
      setLeaving(false);
      return;
    }
    if (!mounted) return;
    setLeaving(true);
    const timer = setTimeout(() => {
      setMounted(false);
      setLeaving(false);
    }, WEBUI_DROPDOWN_EXIT_MS);
    return () => clearTimeout(timer);
  }, [open, mounted]);

  const resolveAnchor = useCallback((): WebuiDropdownAnchorRect | undefined => {
    const resolved = anchorRectRef.current?.();
    if (resolved) return resolved;
    const element = anchorElementRefRef.current?.current ?? triggerRef.current;
    if (!element) return undefined;
    const rect = element.getBoundingClientRect();
    return { left: rect.left, top: rect.top, width: rect.width, height: rect.height };
  }, []);

  const place = useCallback(() => {
    const anchor = resolveAnchor();
    if (!anchor) return;
    const popup = popupRef.current;
    const surface = { width: popup?.offsetWidth ?? 0, height: popup?.offsetHeight ?? 0 };
    const viewport = { width: window.innerWidth, height: window.innerHeight };
    const next = placementRef.current
      ? placementRef.current({ anchor, surface, viewport })
      : placeWebuiDropdown({ anchor, surface, viewport, side, align, width, offset, collision });
    setOpenedSide(next.side ?? side);
    setApplied((current) => {
      const nextStyle: CSSProperties = {
        top: `${next.top}px`,
        left: `${next.left}px`,
        ...(next.minWidth === undefined ? {} : { minWidth: next.minWidth }),
        ...(next.width === undefined ? {} : { width: next.width }),
      };
      const same =
        current.top === nextStyle.top &&
        current.left === nextStyle.left &&
        current.minWidth === nextStyle.minWidth &&
        current.width === nextStyle.width;
      return same ? current : nextStyle;
    });
  }, [align, collision, offset, resolveAnchor, side, width]);

  useIsomorphicLayoutEffect(() => {
    if (!mounted) return;
    place();
    window.addEventListener("resize", place);
    window.addEventListener("scroll", place, true);
    const popup = popupRef.current;
    const observer = popup && typeof ResizeObserver !== "undefined" ? new ResizeObserver(place) : undefined;
    if (popup && observer) observer.observe(popup);
    return () => {
      window.removeEventListener("resize", place);
      window.removeEventListener("scroll", place, true);
      observer?.disconnect();
    };
  }, [mounted, place, placementKey]);

  // Dismissal: a press outside the trigger or the popup closes it, and so does Escape. The press
  // is read at `pointerdown` so the popup is gone before the click reaches what the user aimed at.
  useEffect(() => {
    if (!open) return;
    const dismiss = (kind: "escape" | "pointerdown", insideLayerIds: readonly string[]): void => {
      const route = onManagedRouteRef.current;
      if (route) {
        route("request-close", { kind, insideLayerIds });
        return;
      }
      onCloseRef.current();
      if (kind === "escape") triggerRef.current?.focus?.();
    };
    const onPointerDown = (event: PointerEvent): void => {
      const target = event.target as Node | null;
      if (!target) return;
      if (popupRef.current?.contains(target) || triggerRef.current?.contains(target)) return;
      dismiss("pointerdown", []);
    };
    const onKeyDown = (event: globalThis.KeyboardEvent): void => {
      if (event.key !== "Escape") return;
      event.stopPropagation();
      dismiss("escape", []);
    };
    document.addEventListener("pointerdown", onPointerDown, true);
    document.addEventListener("keydown", onKeyDown, true);
    return () => {
      document.removeEventListener("pointerdown", onPointerDown, true);
      document.removeEventListener("keydown", onKeyDown, true);
    };
  }, [open]);

  const handleTriggerClick = useCallback(() => {
    if (open) onClose();
    else {
      triggerRef.current?.focus();
      onOpen();
    }
  }, [onClose, onOpen, open]);

  const handleTriggerKeyDown = useCallback(
    (event: KeyboardEvent) => {
      if (event.key !== "Escape" || !open) return;
      event.stopPropagation();
      onClose();
    },
    [onClose, open],
  );

  const triggerProps: WebuiDropdownTriggerProps = {
    onClick: handleTriggerClick,
    onKeyDown: handleTriggerKeyDown,
    "aria-expanded": open,
    "aria-haspopup": triggerHasPopup ?? (role === "dialog" ? "dialog" : role === "presentation" ? "menu" : role),
    ...(open ? { "aria-controls": popupId } : {}),
    id: triggerId,
    ref: (node) => {
      triggerRef.current = node;
    },
  };

  const popupAttributes = {
    id: popupId,
    ref: popupRef,
    role,
    ...(ariaLabel === undefined ? {} : { "aria-label": ariaLabel }),
    ...(labelledBy === undefined ? {} : { "aria-labelledby": labelledBy }),
    className: `webui-dropdown-popup${leaving ? " is-leaving" : ""}${className ? ` ${className}` : ""}`,
    "data-webui-dropdown-side": openedSide,
    ...(popupDataAttributes ?? {}),
    style: {
      ...applied,
      "--webui-dropdown-exit-duration": `${WEBUI_DROPDOWN_EXIT_MS}ms`,
    } as CSSProperties,
  };
  const popup = mounted ? <div {...popupAttributes}>{children}</div> : null;

  // The popup is portalled so no scrolling ancestor clips it, but it must stay inside `.mm-root`:
  // the workbench's tokens and these styles are scoped there.
  const portalTarget = wrapperRef.current?.closest(".mm-root") ?? (typeof document === "undefined" ? null : document.body);

  return (
    <div
      className={`webui-dropdown${trigger ? "" : " webui-dropdown--detached"}${wrapperClassName ? ` ${wrapperClassName}` : ""}`}
      ref={wrapperRef}
      data-webui-dropdown={open ? "open" : "closed"}
      {...(testId === undefined ? {} : { "data-testid": testId })}
    >
      {trigger ? trigger(triggerProps) : null}
      {popup ? (portalTarget ? createPortal(popup, portalTarget) : popup) : null}
    </div>
  );
}
