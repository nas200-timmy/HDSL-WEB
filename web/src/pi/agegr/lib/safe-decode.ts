// @ts-nocheck -- vendored agegr/pi-web React 19 sources compiled by Vite under panel React 18.
/** `decodeURIComponent()`, or the text unchanged when it is not valid percent-encoding. */
export function safeDecode(value: string): string {
  try {
    return decodeURIComponent(value);
  } catch {
    return value;
  }
}
