export type Span = { text: string; bold?: boolean; italic?: boolean; color?: string };
export type Block =
  | { kind: "paragraph"; runs: Span[]; level: number; center: boolean; bullet: boolean }
  | { kind: "table"; rows: string[][] }
  | { kind: "picture"; image: Blob };
export type Sheet = { name: string; cols: number; rows: { number: number; cells: string[] }[] };
export type Shape = {
  x: number;
  y: number;
  w: number;
  h: number;
  fill?: string;
  image?: Blob;
  paragraphs: { text: string; size: number; bold: boolean; color?: string; align: string }[];
};
export type Slide = { background?: string; shapes: Shape[] };
export type OfficeModel = (
  | { type: "docx"; blocks: Block[] }
  | { type: "xlsx"; sheets: Sheet[] }
  | { type: "pptx"; slides: Slide[]; ratio: number }
) & { limited: boolean };

export function columnName(n: number) {
  let label = "";
  for (n++; n > 0; n = Math.floor((n - 1) / 26))
    label = String.fromCharCode(65 + ((n - 1) % 26)) + label;
  return label;
}
