export const OFFICE_BYTES = 5 * 1024 * 1024;
export const TEXT_BYTES = 10 * 1024 * 1024;
export const IMAGE_BYTES = 10 * 1024 * 1024;
export type OfficeFormat = "docx" | "xlsx" | "pptx";
export function officeFormat(path: string): OfficeFormat | undefined {
  const ext = /\.(docx|xlsx|pptx)$/i.exec(path)?.[1].toLowerCase();
  if (ext === "docx" || ext === "xlsx" || ext === "pptx") return ext;
}

export function previewPolicy(file: string, size: number, isText: boolean, image: boolean) {
  const office = officeFormat(file);
  const kind = office ? "office" : image ? "image" : isText ? "text" : "binary";
  const limit = office ? OFFICE_BYTES : image ? IMAGE_BYTES : TEXT_BYTES;
  if (kind === "binary")
    return {
      kind,
      size,
      previewable: false,
      reason: /\.(doc|ppt|xls|docm|xlsm|pptm)$/i.test(file)
        ? "Office preview supports DOCX, XLSX and PPTX. Download the original to open this format."
        : "Preview is available for common text, code, images and modern Office files.",
    };
  if (size > limit)
    return {
      kind,
      size,
      previewable: false,
      reason:
        (office ? "Office" : image ? "Image" : "Text") +
        " file exceeds the " +
        limit / 1048576 +
        " MiB preview limit.",
    };
  return { kind, size, previewable: true };
}
