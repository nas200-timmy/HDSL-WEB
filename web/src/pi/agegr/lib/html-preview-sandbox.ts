// @ts-nocheck -- vendored agegr/pi-web React 19 sources compiled by Vite under panel React 18.
// The HTML preview's sandbox, shared by the viewer's iframe and the preview
// route's `Content-Security-Policy: sandbox`. Never `allow-same-origin`: the
// page must not run in Pi Web's origin, where it could call every /api route.
// The rest lets a page do what it does opened from disk: dialogs, forms,
// links in a new tab and downloads it builds itself. Popups carry
// `allow-popups-to-escape-sandbox` so they leave the iframe's sandbox flags,
// which makes the route's `CSP: sandbox` response header load-bearing: both
// the Node host and the Java panel proxy MUST forward that header untouched,
// or an escaped popup to a preview URL would run in the panel's own origin.
// No `allow-top-navigation`: a page must not navigate Pi Web away.
export const HTML_PREVIEW_SANDBOX = [
  "allow-scripts",
  "allow-forms",
  "allow-modals",
  "allow-popups",
  "allow-popups-to-escape-sandbox",
  "allow-downloads",
].join(" ");

/** Where the preview route serves a token's folder: `<prefix><token>/<path>`. */
export const HTML_PREVIEW_PATH_PREFIX = "/api/html-preview/";
