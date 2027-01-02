// Ported from mcode-webui/minimax-code (MIT) — see ../UPSTREAM.md for the source commit and the
// adaptations made for this repository. Class names and behaviour are kept as upstream wrote them.

/** Where a catalogue row is paid for. */
export type WebuiModelSource =
  | { readonly kind: "follow-active" }
  | { readonly kind: "pinned"; readonly accountRef: string }
  | { readonly kind: "provider-owned" };

/** One complete model selection on the wire. */
export interface WebuiModelSelection {
  readonly providerId: string;
  readonly modelId: string;
  readonly variant?: string;
  readonly reasoning?: boolean;
  readonly contextLimit?: number;
  readonly thinking?: { readonly effort?: string } | null;
  readonly modelSource?: WebuiModelSource;
  readonly expectedAccountRevision?: number;
}

/** One catalogue row as the runtime sends it. */
export interface WebuiModelEntry {
  readonly providerId: string;
  readonly modelId: string;
  readonly providerSource?: "provider" | "minimax_api" | "custom_provider";
  readonly modelSource?: WebuiModelSource;
  readonly accountLabel?: string;
  readonly resolvedAccountRef?: string;
  readonly available?: boolean;
  readonly displayName?: string;
  readonly selected?: boolean;
  readonly enabled?: boolean;
  readonly variant?: string;
  readonly supportedVariants?: readonly string[];
  readonly effortOptions?: readonly string[];
  readonly defaultEffort?: string;
  readonly contextWindowOptions?: readonly number[];
  readonly contextWindowOptionHints?: Readonly<Record<string, string>>;
  readonly contextLimit?: number;
  readonly thinkingConfig?: {
    readonly mode?: string;
    readonly default_value?: "true" | "false";
  };
  readonly thinking?: { readonly effort?: string };
  readonly [key: string]: unknown;
}
