// @ts-nocheck -- vendored agegr/pi-web React 19 sources compiled by Vite under panel React 18.
/** A plain object: not null, not an array. */
export function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === "object" && value !== null && !Array.isArray(value);
}
