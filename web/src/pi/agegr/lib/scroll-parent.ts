// @ts-nocheck -- vendored agegr/pi-web React 19 sources compiled by Vite under panel React 18.
/** The nearest ancestor that scrolls `element` vertically. */
export function scrollParent(element: HTMLElement): HTMLElement | null {
  for (let parent = element.parentElement; parent; parent = parent.parentElement) {
    const { overflowY } = getComputedStyle(parent);
    if (overflowY === "auto" || overflowY === "scroll") return parent;
  }
  return null;
}
