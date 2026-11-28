// Shared wire shapes, named after what the servlets actually write
// (InstanceRuntime.toJson, TaskService, BrandApiServlet, …).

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
  | "FAILED";

export interface DshInstance {
  id: string;
  name: string;
  version: string;
  nodeRuntime: string | null;
  nodeResolved?: NodeResolution;
  homeMode: "global" | "isolated" | "version_shared" | "custom";
  port: number | null;
  portMode: "auto" | "fixed" | "global";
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
}

export interface BrandInstance {
  id: string;
  name?: string;
  version: string;
  state: string;
  port?: number | null;
  url?: string | null;
  error?: string | null;
  [key: string]: unknown;
}

export interface BrandVersions {
  versions: string[];
  latest: string | null;
  releases: string[];
  default: string | null;
}

export interface Account {
  name: string;
  vendorId?: string;
  label?: string | null;
  maskedKey?: string | null;
  model?: string | null;
  kind?: string | null;
  protocol?: string | null;
  verified?: boolean;
  verifyError?: string | null;
  [key: string]: unknown;
}

export interface Vendor {
  id: string;
  name: string;
  [key: string]: unknown;
}

export interface SystemInfo {
  version?: string;
  java?: string;
  bindHost?: string;
  port?: number;
  basePath?: string;
  https?: boolean;
  dataDir?: string;
  publicBaseUrl?: string;
  startedAt?: string;
  security?: Record<string, unknown>;
  [key: string]: unknown;
}

/// Mirrors org.jackhuang.hmcl.web.system.SystemSnapshot (Gson-serialised).
export interface SystemSnapshot {
  at: string;
  intervalMs: number;
  host: { os: string; environment: string };
  capabilities: { perCore: boolean; diskIo: boolean; network: boolean; gpu: boolean };
  cpu: { load: number; count: number; quotaCores: number; cores: number[]; loadAverage: number[] };
  memory: {
    totalBytes: number;
    usedBytes: number;
    availableBytes: number;
    [key: string]: unknown;
  };
  disks: { name: string; readBytesPerSec: number; writeBytesPerSec: number }[];
  mounts: { path: string; totalBytes: number; usedBytes: number }[];
  networks: { name: string; rxBytesPerSec: number; txBytesPerSec: number }[];
  gpus: {
    index: number; name: string; vendor: string; backend: string;
    utilization: number; encoderUtilization: number; decoderUtilization: number;
    memoryUsedBytes: number; memoryTotalBytes: number;
    temperatureC: number; powerW: number;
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
  [key: string]: unknown;
}

export interface ChatSessionSummary {
  id: string;
  title?: string | null;
  assistant?: string | null;
  model?: string | null;
  updatedAt?: string | null;
  [key: string]: unknown;
}

export interface ExportArtifact {
  filename: string;
  sizeBytes: number;
  createdAt: string;
}
