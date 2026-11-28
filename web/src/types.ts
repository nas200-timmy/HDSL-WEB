// ---------------------------------------------------------------------------
// REST contract types, mirrored from the backend servlets. Optional fields
// follow the backend's "old panels may lack the field" convention.
// ---------------------------------------------------------------------------

export interface AuthStatus {
  setupRequired: boolean;
}

export interface WhoAmI {
  username: string;
  authenticated: boolean;
}

export type DshState = "RUNNING" | "STARTING" | "STOPPED" | "FAILED" | "INSTALLING" | string;

export interface NodeResolution {
  version: string;
  source: string;
  compatible: boolean;
  reason: string;
}

export interface DshInstance {
  id: string;
  name: string;
  version: string;
  nodeRuntime: string | null;
  nodeResolved?: NodeResolution;
  homeMode: string;
  port: number;
  portMode: string;
  state: DshState;
  error?: string | null;
  url?: string;
  uptimeSec?: number;
  icon?: string;
  account?: string | null;
  selectedGameDirectoryId?: string;
  terminalOpen?: boolean;
}

export interface DshVersion {
  version: string;
  time?: string;
  channel: string;
  installable?: boolean;
}

export interface BrandCapability {
  id: string;
  kind: "web" | "tui" | string;
  web: boolean;
  terminal: boolean;
  installable: boolean;
  reason?: string;
}

export interface BrandInstance {
  id: string;
  brand: string;
  name: string;
  version: string;
  kind: string;
  webEnabled?: boolean;
  nodeRuntime?: string | null;
  nodeResolved?: NodeResolution;
  baseUrl?: string;
  lastPort?: number;
  createdAt?: string;
  state: "created" | "starting" | "running" | "stopped" | "error" | string;
  disabled?: boolean;
  terminalOpen?: boolean;
  error?: string;
  url?: string;
  versionLocked?: boolean;
  pairedSdk?: string;
  releaseWebAvailable?: boolean;
  releasePtyAvailable?: boolean;
}

export interface BrandVersionEntry {
  version: string;
  label?: string;
  installed?: boolean;
  recommended?: boolean;
}

export interface BrandVersions {
  versions: BrandVersionEntry[];
  installed?: string[];
  recommended?: string;
  supported?: boolean;
  reason?: string;
  catalog?: Record<string, unknown>;
}

export interface BrandReleases {
  releases: string[];
}

export interface BrandInstallStatus {
  running: boolean;
  taskId?: string;
  state?: string;
  message?: string;
  fraction?: number;
  stage?: string;
  stageKey?: string;
  stageFraction?: number;
  error?: string;
  version?: string;
}

export interface TaskInfo {
  id: string;
  kind?: string;
  instance?: string | null;
  title?: string;
  message?: string;
  fraction?: number;
  stage?: string | null;
  stageKey?: string | null;
  stageFraction?: number;
  state: "running" | "success" | "failed" | "cancelled" | "parked" | string;
  error?: string | null;
}

export interface TaskList {
  tasks: TaskInfo[];
}

export interface Account {
  name: string;
  vendor: string;
  kind: "official" | "third-party" | "offline" | string;
  label: string | null;
  model: string | null;
  endpoint: string | null;
  maskedKey: string | null;
  skinSet?: boolean;
  verified?: boolean;
  verifyError?: string | null;
}

export interface ProviderEntry {
  id: string;
  name: string;
  endpoint?: string | null;
  protocol?: string | null;
  protocolSource?: string;
  envKey?: string | null;
  models?: number;
  modelsCount?: number;
  fromCatalog?: boolean;
  docs?: string | null;
}

export interface ProviderList {
  providers: ProviderEntry[];
  source?: string;
  fetchedAt?: string;
}

export interface ProviderModels {
  models: { id: string; name?: string; context?: number; input?: number; output?: number }[];
}

export interface RegistryPreset {
  id: string;
  label: string;
  url?: string;
  note?: string;
}

export interface RegistrySettings {
  registry: string | null;
  effective: string;
  source: string;
  presets: RegistryPreset[];
}

export interface TlsSettings {
  enabled: boolean;
  https?: boolean;
  certFile?: string | null;
  pkcs12Configured?: boolean;
  selfSignedAvailable?: boolean;
  active?: string | null;
  domains?: { id: string; active?: boolean; expiresAt?: string | null }[];
}

export interface DeveloperStatus {
  devPasswordSet: boolean;
  elevated: boolean;
  expiresAt?: string;
  webShellEnabled: boolean;
  https: boolean;
  guard?: string;
  estop?: { engaged: boolean; remainingSeconds?: number };
}

export interface AgentGrant {
  id: string;
  label: string;
  scopes: string[];
  instanceId?: string | null;
  expiresAt: string;
  createdAt?: string;
}

export interface HealthInfo {
  status: string;
  version: string;
  java?: string;
  uptimeSec: number;
  instance?: string;
}

export interface SystemStats {
  cpu?: { load?: number; cores?: number };
  memory?: { total?: number; used?: number; free?: number };
  disk?: { total?: number; used?: number; free?: number };
  gpus?: { name: string; utilization?: number; memoryUsed?: number; memoryTotal?: number }[];
  network?: { rx?: number; tx?: number };
  [key: string]: unknown;
}

// --------------------------------------------------------------- terminal --

export interface TerminalTicket {
  mode: "pty" | "desktop" | "pipe" | string;
  protocol?: number;
  instance?: string;
  brand?: string;
  ticket?: string;
  ws?: string;
  hint?: string;
}

// ------------------------------------------------------------------- chat --

export interface ChatAssistant {
  id: string;
  name: string;
  avatar?: string;
  description?: string;
  systemPrompt?: string;
  openingMessage?: string;
  account?: string | null;
  model?: string | null;
  temperature?: number | null;
  maxTokens?: number | null;
  reasoningLevel?: string | null;
  builtin?: boolean;
  preset?: string | null;
  createdAt?: string;
  updatedAt?: string;
}

export interface ChatSessionSummary {
  id: string;
  assistantId: string;
  title: string;
  model?: string | null;
  account?: string | null;
  createdAt: string;
  updatedAt: string;
  messageCount: number;
  lastMessage?: string | null;
}

export interface ChatAttachment {
  id: string;
  name: string;
  mime: string;
  kind: string;
  size: number;
  extractStatus?: string;
  url?: string;
  preview?: string;
}

export interface ChatUsage {
  input?: number;
  output?: number;
  [key: string]: unknown;
}

export interface ChatSource {
  id?: string;
  index?: number;
  title?: string;
  url?: string;
  site?: string;
  publishedDate?: string;
  text?: string;
}

export interface ChatMessage {
  id: string | null;
  nodeId: string;
  variantIndex: number;
  content: string;
  reasoning: string;
  blocks?: unknown[];
  parts?: unknown[];
  status: "streaming" | "done" | "stopped" | "error" | "interrupted" | string;
  model?: string | null;
  createdAt?: string;
  editedAt?: string | null;
  sources?: ChatSource[];
  searchQuery?: string;
  tools?: unknown[];
  usage?: ChatUsage;
  attachments?: ChatAttachment[];
}

export interface ChatNode {
  id: string;
  ordinal: number;
  role: "user" | "assistant" | string;
  activeVariantId: string | null;
  createdAt?: string;
  variants: ChatMessage[];
}

export interface ChatSession {
  id: string;
  assistantId: string;
  title: string;
  model?: string | null;
  account?: string | null;
  reasoningLevel?: string | null;
  createdAt: string;
  updatedAt: string;
  streaming: boolean;
  nodes: ChatNode[];
}

export interface ChatOutcome {
  turnId: string;
  userMessage?: ChatMessage;
  assistantMessage?: ChatMessage;
}

export interface ChatAccountInfo {
  name: string;
  vendor?: string;
  label?: string;
  endpoint?: string | null;
  protocol?: string;
  configured?: boolean;
  error?: string;
  [key: string]: unknown;
}

export interface ChatModelEntry {
  id: string;
  name?: string;
  capabilities?: { vision?: boolean; files?: boolean; reasoning?: boolean; tools?: boolean };
  source?: string;
  [key: string]: unknown;
}

export interface TuiPluginEntry {
  packageName: string;
  label?: string;
  profile: string;
  kind: string;
  installed: boolean;
  filesPresent: boolean;
  bundled: boolean;
  fitsHost?: boolean;
  requiresDsh?: string;
  installedVersion?: string;
  outdated?: boolean;
  active?: boolean;
  description?: string;
  license?: string;
  repository?: string;
}

export interface TuiPluginList {
  plugins: TuiPluginEntry[];
}

export interface InstanceSession {
  id: string;
  title?: string | null;
  workspaceSlug?: string;
  updatedAt?: string;
  sizeBytes?: number;
  locked?: boolean;
}
