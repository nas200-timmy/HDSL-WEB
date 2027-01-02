// Ported from mcode-webui/minimax-code (MIT) — see ../UPSTREAM.md for the source commit and the
// adaptations made for this repository. Class names and behaviour are kept as upstream wrote them.

import type { ReactElement } from "react";
import { MmLogoIcon } from "../../MinimaxIcons.tsx";

/**
 * Upstream renders the brand as an `<img>` of a bundled asset. This repository
 * has no such asset, so the mark is the workbench's own logo glyph — the
 * catalogue only needs a mark that inherits `currentColor`.
 */
export function WebuiIconBrand({ className }: { readonly className?: string }): ReactElement {
  return <MmLogoIcon size={20} className={className} />;
}
