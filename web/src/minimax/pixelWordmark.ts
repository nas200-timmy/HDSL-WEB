export interface WordmarkCell {
  readonly x: number;
  readonly y: number;
}

export interface WordmarkGrid {
  readonly text: string;
  readonly columns: number;
  readonly rows: number;
  readonly cells: readonly WordmarkCell[];
}

export interface WordmarkPixel {
  readonly x: number;
  readonly y: number;
  readonly reveal: number;
  readonly dissolve: number;
  readonly color: string;
  readonly alpha: number;
}

const GLYPHS: Record<string, readonly string[]> = {
  M: ["10001", "11011", "10101", "10101", "10001", "10001", "10001"],
  I: ["11111", "00100", "00100", "00100", "00100", "00100", "11111"],
  N: ["10001", "11001", "10101", "10011", "10001", "10001", "10001"],
  A: ["01110", "10001", "10001", "11111", "10001", "10001", "10001"],
  X: ["10001", "10001", "01010", "00100", "01010", "10001", "10001"],
  C: ["01111", "10000", "10000", "10000", "10000", "10000", "01111"],
  O: ["01110", "10001", "10001", "10001", "10001", "10001", "01110"],
  D: ["11110", "10001", "10001", "10001", "10001", "10001", "11110"],
  E: ["11111", "10000", "10000", "11110", "10000", "10000", "11111"],
  " ": ["00000", "00000", "00000", "00000", "00000", "00000", "00000"],
};

const BRAND_FROM = [0x00, 0x94, 0xfc] as const;
const BRAND_TO = [0xb0, 0x6a, 0xdd] as const;

export const WORDMARK_SPREAD_SECONDS = 6;
export const WORDMARK_HOLD_SECONDS = 2;
export const WORDMARK_DISSOLVE_SECONDS = 3;
export const WORDMARK_REST_SECONDS = 1;
export const WORDMARK_CYCLE_SECONDS =
  WORDMARK_SPREAD_SECONDS + WORDMARK_HOLD_SECONDS + WORDMARK_DISSOLVE_SECONDS + WORDMARK_REST_SECONDS;

function clamp01(v: number): number {
  return v < 0 ? 0 : v > 1 ? 1 : v;
}

function hash(x: number, y: number): number {
  let h = Math.imul(x | 0, 374761393) ^ Math.imul(y | 0, 668265263);
  h = Math.imul(h ^ (h >>> 13), 1274126177);
  return ((h ^ (h >>> 16)) >>> 0) / 4294967296;
}

/** 5x7 像素点阵字标，空格宽 4 列（含列间距），其余字母宽 6 列（含 1 列间距）。 */
export function buildPixelWordmark(text: string): WordmarkGrid {
  const upper = text.trim().toUpperCase() || "MINIMAX";
  const cells: WordmarkCell[] = [];
  let cursor = 0;
  for (const ch of upper) {
    const glyph = GLYPHS[ch] || GLYPHS[" "];
    const advance = ch === " " ? 4 : 6;
    for (let y = 0; y < glyph.length; y++) {
      const row = glyph[y];
      for (let x = 0; x < row.length; x++) {
        if (row[x] === "1") cells.push({ x: cursor + x, y });
      }
    }
    cursor += advance;
  }
  const columns = Math.max(1, cursor - 1);
  return { text: upper, columns, rows: 7, cells };
}

/** 品牌像素从字标中心向两侧扩散成形，保持片刻后随机消散。 */
export function createWordmarkPixels(wordmark: WordmarkGrid, cycle: number): readonly WordmarkPixel[] {
  const { columns, rows } = wordmark;
  const arrival = new Float64Array(columns * rows).fill(Infinity);
  const start = Math.floor(rows / 2) * columns + Math.floor(columns / 2);
  const frontier: Array<{ index: number; time: number }> = [{ index: start, time: 0 }];
  arrival[start] = 0;

  while (frontier.length > 0) {
    let first = 0;
    for (let i = 1; i < frontier.length; i += 1) {
      if (frontier[i].time < frontier[first].time) first = i;
    }
    const current = frontier[first];
    frontier[first] = frontier[frontier.length - 1];
    frontier.pop();
    if (current.time !== arrival[current.index]) continue;
    const x = current.index % columns;
    const y = Math.floor(current.index / columns);
    for (const [dx, dy] of [[-1, 0], [1, 0], [0, -1], [0, 1]]) {
      const nx = x + dx;
      const ny = y + dy;
      if (nx < 0 || nx >= columns || ny < 0 || ny >= rows) continue;
      const next = ny * columns + nx;
      const time = current.time + 0.45 + hash(Math.floor(nx / 3) + cycle * 17, ny + 89) * 1.4;
      if (time >= arrival[next]) continue;
      arrival[next] = time;
      frontier.push({ index: next, time });
    }
  }

  const arrivals = wordmark.cells.map(({ x, y }) => arrival[y * columns + x]);
  const firstArrival = Math.min(...arrivals);
  const duration = Math.max(1, Math.max(...arrivals) - firstArrival);
  const dissolveOrder = wordmark.cells.map((_, index) => index)
    .sort((a, b) => hash(a, cycle + 101) - hash(b, cycle + 101));
  const dissolveRank = new Float64Array(wordmark.cells.length);
  dissolveOrder.forEach((index, rank) => {
    dissolveRank[index] = (rank + 1) / wordmark.cells.length;
  });

  return wordmark.cells.map(({ x, y }, index) => {
    const t = columns > 1 ? x / (columns - 1) : 0;
    const rgb = BRAND_FROM.map((from, i) => Math.round(from + (BRAND_TO[i] - from) * t));
    return {
      x,
      y,
      reveal: (arrivals[index] - firstArrival) / duration,
      dissolve: dissolveRank[index],
      color: `rgb(${rgb.join(",")})`,
      alpha: 0.10 + hash(x + 43, y + 53) * 0.04,
    };
  });
}

export interface WordmarkPhase {
  readonly cycle: number;
  readonly spread: number;
  readonly dissolve: number;
}

export function wordmarkPhase(elapsedSeconds: number): WordmarkPhase {
  const elapsed = Math.max(0, elapsedSeconds);
  const cycle = Math.floor(elapsed / WORDMARK_CYCLE_SECONDS);
  const phase = elapsed % WORDMARK_CYCLE_SECONDS;
  return {
    cycle,
    spread: clamp01(phase / WORDMARK_SPREAD_SECONDS),
    dissolve: clamp01((phase - WORDMARK_SPREAD_SECONDS - WORDMARK_HOLD_SECONDS) / WORDMARK_DISSOLVE_SECONDS),
  };
}

export function isPixelVisible(pixel: WordmarkPixel, phase: WordmarkPhase): boolean {
  return pixel.reveal <= phase.spread && pixel.dissolve > phase.dissolve;
}
