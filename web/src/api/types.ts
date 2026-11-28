// Shared shapes for the panel REST surface. Fields are optional where the
// server marks them as such (older panels omit newer keys); the UI treats
// absence as "not reported".

export interface Health {
  status: string;
  version: string;
  java: string;
  uptimeSec: number;
  instance: string;
}

export interface AuthStatus {
  setupRequired: boolean;
}

export interface WhoAmI {
  username: string;
}

export interface TaskInfo {
  id: string;
  kind: string;
  state: string; // running | success | failed | cancelled | ...
  message: string;
  fraction: number; // -1 = indeterminate
  error?: string | null;
}

export interface NodeInfo {
  version: string;
  source: string;
  compatible: boolean;
  reason?: string;
}

export interface InstallProgress {
  state: string; // installing | none | ...
  message: string;
  fraction: number;
}

export type InstanceState =
  | "created"
  | "starting"
  | "running"
  | "stopping"
  | "stopped"
  | "error"
  | "installing"
  | string;

export interface DshInstance {
  id: string;
  name: string;
  version: string;
  nodeRuntime?: string;
  node?: NodeInfo;
  homeMode?: string;
  port?: number | null;
  portMode?: string;
  state: InstanceState;
  url?: string;
  uptimeSec?: number;
  icon?: string;
  account?: string | null;
  install?: InstallProgress;
  error?: string;
}

export interface BrandInstance {
  id: string;
  name: string;
  version?: string;
  state: InstanceState;
  url?: string;
  lastPort?: number;
  uptimeSec?: number;
  error?: string;
  terminalOpen?: boolean;
  disabled?: boolean;
}

export interface VersionEntry {
  version: string;
  date?: string;
}

export interface VersionsResponse {
  versions: VersionEntry[] | string[];
  latest?: string;
}

export interface SystemStats {
  cpu?: number; // 0..1
  memory?: { total: number; used: number };
  swap?: { total: number; used: number };
  loadAverage?: number[];
  disk?: { total: number; used: number; path?: string };
  [key: string]: unknown;
}

export interface SystemInfo {
  bind?: string;
  port?: number;
  basePath?: string;
  dataDir?: string;
  version?: string;
  [key: string]: unknown;
}

export interface DeveloperStatus {
  devPasswordSet: boolean;
  elevated: boolean;
  expiresAt?: string;
  webShellEnabled: boolean;
  https: boolean;
}

export interface TerminalTicket {
  mode: "pty" | "desktop" | string;
  protocol?: number;
  instance?: string;
  brand?: string;
  ticket?: string;
  ws?: string;
  hint?: string;
}

export interface WsEvent {
  type: string;
  instance?: string;
  state?: string;
  message?: string;
  fraction?: number;
  taskId?: string;
  [key: string]: unknown;
}
