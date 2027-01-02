// Ported from mcode-webui/minimax-code (MIT) — see ../UPSTREAM.md for the source commit and the
// adaptations made for this repository. Class names and behaviour are kept as upstream wrote them.

// Browser-local model picker view types.
//
// The model catalogue now uses the panel's own tree (pages/chat/ModelPicker); what remains of the
// upstream picker is the thinking-level control, so this file keeps only the entry and draft
// contracts that control reads.

export interface WebuiModelPickerEntry {
  readonly providerId: string;
  /** Human-facing provider label; the picker groups rows by it. */
  readonly providerName?: string;
  readonly modelId: string;
  readonly displayName?: string;
  readonly variant?: string;
  readonly supportedVariants?: readonly string[];
  readonly effortOptions?: readonly string[];
  readonly defaultEffort?: string;
  readonly contextWindowOptions?: readonly number[];
  readonly contextWindowOptionHints?: Readonly<Record<string, string>>;
  readonly contextLimit?: number;
  /**
   * The runtime's thinking contract for this model.
   *
   * `default_value` is the runtime's own statement that a `switchable` model
   * has an on/off thinking switch, and it arrives here whether or not the
   * variant list does. `resolveEffortOptions` reads it so the panel's control
   * does not depend on a second field surviving the trip.
   */
  readonly thinkingConfig?: {
    readonly mode?: string;
    readonly default_value?: "true" | "false";
  };
  readonly thinking?: { readonly effort?: string };
  readonly [key: string]: unknown;
}

export interface WebuiModelPickerDraft {
  readonly variant?: string;
  readonly contextLimit?: number;
  /** null resets to the model's configured default effort. */
  readonly thinkingEffort?: string | null;
}
