import { useLayoutEffect, useRef } from "react";

// Only adjust the conversation when the reader expands a section, never on a streaming delta.
export function useRevealWork<T extends HTMLElement>(open: boolean) {
  const ref = useRef<T>(null);
  useLayoutEffect(() => {
    const node = ref.current;
    const scroll = node?.closest<HTMLElement>(".conversation");
    if (!open || !node || !scroll) return;
    const viewport = scroll.getBoundingClientRect();
    const composer = scroll.parentElement?.querySelector(".composer-wrap")?.getBoundingClientRect();
    const bottom = Math.min(viewport.bottom, composer?.top ?? Infinity) - 14;
    const content = node.getBoundingClientRect();
    const delta = Math.min(content.bottom - bottom, content.top - viewport.top - 12);
    if (delta > 0) scroll.scrollTop += delta;
  }, [open]);
  return ref;
}
