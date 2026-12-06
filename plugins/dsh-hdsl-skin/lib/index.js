/**
 * Host half of the HDSL-web skin.
 *
 * The browser half does all the work (`lib/client.js`). This exists because a
 * cordis row needs something to load in the harness process, and because the
 * client module system only serves a bundle for a package whose entry is
 * enabled. Applying nothing is the point: the skin must not touch the agent,
 * its tools or its configuration.
 */

/** Row name, matching the `id` in `cordis.patch.yml`. */
export const name = "hdsl-skin";

/** Nothing to provide; the plugin has no host-side services. */
export const inject = [];

/** Inert by design. */
export function apply() {}
