// Shared wire shapes, named after what the servlets actually write.

export interface NodeResolution {
  version: string | null;
  source: string;
  compatible: boolean;
  reason: string | null;
}

export type InstanceState =
  | "STOPPED"
  | "STARTING"
  | "RUNNING"
  | "STOPPING"
  | "INSTALLING"
  | "FAILED"
  | "NOT_INSTALLED";

export interface DshInstance {
  id: string;
  name: string;
  version: string;
  nodeRuntime: string | null;
  nodeResolved?: NodeResolution;
  homeMode: string;
  port: number | null;
  portMode: string;
  state: InstanceState | string;
  error?: string | null;
  url?: string;
  uptimeSec?: number;
  icon: string;
  account: string | null;
  installProgress?: TaskInfo | null;
}

export interface TaskApproval {
  kind: string;
  keys?: string[];
  [key: string]: unknown;
}

export interface TaskInfo {
  id: string;
  kind: string;
  state: string;
  message: string | null;
  fraction: number;
  stage?: string | null;
  stageKey?: string | null;
  stageFraction?: number;
  error?: string | null;
  instance?: string | null;
  approval?: TaskApproval | null;
}

export interface TerminalOpenResult {
  mode: string;
  protocol: number;
  instance: string;
  brand: string;
  ticket: string;
  ws: string;
  hint?: string;
}

export interface BrandInstance {
  id: string;
  brand: string;
  name: string;
  version: string;
  kind: string;
  state: string;
  webEnabled?: boolean;
  port?: number | null;
  lastPort?: number | null;
  url?: string | null;
  error?: string | null;
  terminalOpen?: boolean;
  disabled?: boolean;
  nodeResolved?: NodeResolution;
  createdAt?: string;
  versionLocked?: boolean;
  pairedSdk?: string;
  releaseWebAvailable?: boolean;
  releasePtyAvailable?: boolean;
  [key: string]: unknown;
}

export interface BrandCapability {
  id: string;
  kind: string;
  web: boolean;
  terminal: boolean;
  installable: boolean;
  reason?: string;
}

export interface Account {
  name: string;
  vendor?: string;
  vendorId?: string;
  kind?: string | null;
  label?: string | null;
  model?: string | null;
  endpoint?: string | null;
  maskedKey?: string | null;
  verified?: boolean;
  verifyError?: string | null;
  [key: string]: unknown;
}

export interface SystemSnapshot {
  at: string;
  intervalMs: number;
  host: { os: string; environment: string };
  capabilities: { perCore: boolean; diskIo: boolean; network: boolean; gpu: boolean };
  cpu: { load: number; count: number; quotaCores: number; cores: number[]; loadAverage: number[] };
  memory: { totalBytes: number; usedBytes: number; availableBytes: number; [key: string]: unknown };
  disks: { name: string; readBytesPerSec: number; writeBytesPerSec: number }[];
  mounts: { path: string; totalBytes: number; usedBytes: number }[];
  networks: { name: string; rxBytesPerSec: number; txBytesPerSec: number }[];
  gpus: {
    index: number;
    name: string;
    vendor: string;
    backend: string;
    utilization: number;
    encoderUtilization: number;
    decoderUtilization: number;
    memoryUsedBytes: number;
    memoryTotalBytes: number;
    temperatureC: number;
    powerW: number;
  }[];
  panel: { cpuLoad: number; rssBytes: number; threads: number; uptimeSec: number };
}

export interface HealthInfo {
  status: string;
  version: string;
  java: string;
  uptimeSec: number;
  instance: string;
}

export interface DeveloperStatus {
  elevated: boolean;
  expiresAt?: string | null;
  devPasswordSet: boolean;
  webShellEnabled: boolean;
  guardScope?: string;
  https?: boolean;
  emergency?: Record<string, unknown>;
  [key: string]: unknown;
}

export interface ChatSessionSummary {
  id: string;
  assistantId?: string;
  title?: string | null;
  model?: string | null;
  account?: string | null;
  updatedAt?: string | null;
  createdAt?: string | null;
  messageCount?: number;
  lastMessage?: string | null;
}

export interface ChatMessage {
  id: string;
  nodeId: string;
  variantIndex: number;
  content: string;
  reasoning?: string;
  status?: string;
  createdAt?: string;
  [key: string]: unknown;
}

export interface ChatNode {
  id: string;
  ordinal: number;
  role: string;
  activeVariantId?: string | null;
  createdAt?: string;
  variants: ChatMessage[];
}

export interface ChatSession extends ChatSessionSummary {
  streaming?: boolean;
  nodes?: ChatNode[];
}
