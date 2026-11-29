/// The subset of Pi's RPC contract this page consumes.
///
/// The protocol is documented in Pi's `rpc-commands.md`, `json.md` and
/// `message-types.md`; these types name only the fields the UI reads, so a new
/// provider field cannot break the page.

export interface PiInstanceInfo {
  id: string;
  name: string;
  version: string;
  brand: string;
}

export interface PiAccountInfo {
  vendor: string;
  label: string;
  model: string;
  protocol?: string;
}

export interface PiModel {
  id: string;
  name?: string;
  provider: string;
  api?: string;
  reasoning?: boolean;
  contextWindow?: number;
  maxTokens?: number;
}

export interface PiState {
  model?: PiModel;
  thinkingLevel?: string;
  isStreaming?: boolean;
  isCompacting?: boolean;
  steeringMode?: string;
  followUpMode?: string;
  sessionFile?: string;
  sessionId?: string;
  sessionName?: string;
  autoCompactionEnabled?: boolean;
  messageCount?: number;
  pendingMessageCount?: number;
}

export interface PiSession {
  path: string;
  id: string;
  name: string;
  cwd: string;
  updatedAt: number;
}

export interface PiContentBlock {
  type: string;
  text?: string;
  thinking?: string;
  id?: string;
  name?: string;
  arguments?: Record<string, unknown>;
  data?: string;
  mimeType?: string;
}

export interface PiMessage {
  role: string;
  content?: string | PiContentBlock[];
  timestamp?: number;
  toolCallId?: string;
  toolName?: string;
  isError?: boolean;
  command?: string;
  output?: string;
  exitCode?: number;
  customType?: string;
  display?: boolean;
}

export interface PiUsage {
  input: number;
  output: number;
  cacheRead: number;
  cacheWrite: number;
  totalTokens: number;
  cost: { total: number };
}

export interface PiStats {
  tokens?: { input: number; output: number; total: number };
  cost?: number;
  contextUsage?: {
    tokens: number | null;
    contextWindow: number;
    percent: number | null;
  };
}

export interface PiCommandInfo {
  name: string;
  description?: string;
  source?: string;
}

export interface PiProviderInfo {
  id: string;
  label: string;
  env?: string;
  configured?: boolean;
  source?: "auth.json" | "env" | "models.json";
  type?: string;
  masked?: string;
  baseUrl?: string;
  api?: string;
  models?: number;
}

export interface PiBootstrap {
  instance: PiInstanceInfo;
  workspace: string;
  sdkVersion: string;
  account: PiAccountInfo | null;
  state: PiState | null;
  messages: { messages?: PiMessage[] } | null;
  models: { models?: PiModel[] } | null;
  thinkingLevels: { levels?: string[] } | null;
  commands: { commands?: PiCommandInfo[] } | null;
  stats: PiStats | null;
  sessions: PiSession[];
  default: { provider?: string; model?: string };
  workspaceRoot?: string;
  workspaceRelative?: string;
  providers?: { providers: PiProviderInfo[] };
}

export interface PiCommandResponse<T = unknown> {
  type?: string;
  command?: string;
  success: boolean;
  data?: T;
  error?: string;
}

export interface PiImage {
  data: string;
  mimeType: string;
}

export interface PiToolRun {
  id: string;
  name: string;
  args: Record<string, unknown>;
  status: "running" | "ok" | "error";
  output: string;
  done: boolean;
}

export interface PiQueueState {
  steering: unknown[];
  followUp: unknown[];
}

export interface PiExtensionRequest {
  type: "extension_ui_request";
  id: string;
  method: string;
  title?: string;
  message?: string;
  options?: string[];
  placeholder?: string;
  prefill?: string;
  notifyType?: string;
  statusKey?: string;
  statusText?: string;
  timeout?: number;
}

export interface PiEvent {
  type: string;
  [key: string]: unknown;
}
