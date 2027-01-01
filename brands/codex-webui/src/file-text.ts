// HTML textareas normalize line endings to LF. Keep the disk format at the boundary.
export function lineEnding(text: string) {
  if (!text.includes("\r")) return "\n";
  const first = text.match(/\r\n?|\n/)![0];
  if (first === "\r\n") return /\r(?!\n)|(?<!\r)\n/.test(text) ? null : first;
  return text.includes("\n") ? null : "\r";
}

export function editorText(text: string) {
  return text.replace(/\r\n?/g, "\n");
}

export function diskText(draft: string, ending: string | null) {
  if (ending === null) throw new Error("Mixed line endings. Download to edit without conversion.");
  return ending === "\n" ? draft : draft.replaceAll("\n", ending);
}

// Native text selection and find-in-page still work across blocks. Cap the
// number of gutters even for files consisting almost entirely of newlines.
export function previewBlocks(text: string, bytes: number) {
  if (bytes > 1024 * 1024) return null;
  const blocks: { first: number; lines: number; numbers: string; text: string }[] = [];
  let start = 0;
  let offset = -1;
  let first = 1;
  const numbers: number[] = [];
  while (true) {
    numbers.push(first + numbers.length);
    offset = text.indexOf("\n", offset + 1);
    if (numbers.length === 100 || offset === -1) {
      if (blocks.length >= 800) return null;
      blocks.push({
        first,
        lines: numbers.length,
        numbers: numbers.join("\n"),
        text: text.slice(start, offset < 0 ? undefined : offset),
      });
      if (offset < 0) return blocks;
      first += numbers.length;
      numbers.length = 0;
      start = offset + 1;
    }
  }
}
