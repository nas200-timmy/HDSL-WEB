/// The few platform APIs the panel's dependencies call that its floor does not have.
///
/// `react-markdown` (and `lowlight` under it) call `Object.hasOwn`, which arrived in
/// Chrome/Edge 93 and Firefox 92. The panel's floor includes Edge 88 on Windows 8.1 — the
/// last Chromium Edge for that OS — where that call throws and every page that renders
/// markdown dies with “Object.hasOwn is not a function”. The Studio page is exactly such a
/// page: its timeline renders markdown, so an instance looked broken on that machine while
/// the rest of the panel worked.
///
/// Imported first in every entry so the definition exists before any component runs; the
/// build's compatibility gate checks that the definition still ships.
const objectWithHasOwn = Object as unknown as {
  hasOwn?: (target: object, key: PropertyKey) => boolean;
};

if (typeof objectWithHasOwn.hasOwn !== "function") {
  Object.defineProperty(Object, "hasOwn", {
    value: (target: object, key: PropertyKey) => Object.prototype.hasOwnProperty.call(target, key),
    writable: true,
    configurable: true,
  });
}

export {};
