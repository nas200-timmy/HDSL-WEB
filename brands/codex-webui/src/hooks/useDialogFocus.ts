import { useEffect, useRef, type RefObject } from "react";

export function useDialogFocus(
  dialog: RefObject<HTMLElement | null>,
  onEscape: () => void,
  suspended = false,
) {
  const escape = useRef(onEscape);
  escape.current = onEscape;
  useEffect(() => {
    const panel = dialog.current;
    if (!panel || suspended) return;
    const previous = document.activeElement;
    const controls = () =>
      Array.from(
        panel.querySelectorAll<HTMLElement>(
          "button, a[href], input, textarea, select, summary, [tabindex]",
        ),
      ).filter(
        (node) =>
          node.tabIndex >= 0 &&
          !node.matches(":disabled") &&
          node.getClientRects().length &&
          getComputedStyle(node).visibility !== "hidden",
      );
    (panel.querySelector<HTMLElement>("[data-dialog-focus]") ?? controls()[0] ?? panel).focus({
      preventScroll: true,
    });
    const keydown = (event: KeyboardEvent) => {
      if (event.defaultPrevented || event.isComposing) return;
      if (event.key === "Escape") {
        event.preventDefault();
        escape.current();
      }
      if (event.key !== "Tab") return;
      const nodes = controls();
      const index = nodes.indexOf(document.activeElement as HTMLElement);
      if (index < 0 || (event.shiftKey ? index === 0 : index === nodes.length - 1)) {
        event.preventDefault();
        (event.shiftKey ? nodes.at(-1) : nodes[0])?.focus();
      }
    };
    document.addEventListener("keydown", keydown);
    return () => {
      document.removeEventListener("keydown", keydown);
      if (previous instanceof HTMLElement && previous.isConnected)
        previous.focus({ preventScroll: true });
    };
  }, [dialog, suspended]);
}
