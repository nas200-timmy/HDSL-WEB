// 应急工作台侧边栏转码队列的纯类型与纯函数（可 node --test 单测）。

export interface TranscodeQueueJob {
  id: string;
  input: string;
  output: string;
  presetName?: string;
  tool?: string;
  state: string;
  fraction?: number;
  speed?: number;
  fps?: number;
  message?: string;
  error?: string | null;
  caps?: { start?: boolean; pause?: boolean; resume?: boolean; stop?: boolean; remove?: boolean };
}

export interface TranscodeQueueSnapshot {
  runState?: string;
  jobs: TranscodeQueueJob[];
  runtime?: { version?: string; available?: boolean; kind?: string };
}

export function runningTranscodeCount(queue: TranscodeQueueSnapshot | null): number {
  if (!queue || !Array.isArray(queue.jobs)) return 0;
  return queue.jobs.filter((job) => String(job.state).toLowerCase() === "running").length;
}

/** 进度百分比（0~100 整数）；fraction 缺失或为负数时返回 null。 */
export function transcodeProgressPercent(job: TranscodeQueueJob): number | null {
  if (job.fraction == null || job.fraction < 0 || !Number.isFinite(job.fraction)) return null;
  return Math.min(100, Math.round(job.fraction * 100));
}

export function transcodePresetLabel(job: TranscodeQueueJob): string {
  return job.presetName || job.tool || "—";
}

export function transcodeFileName(path: string, fallback: string): string {
  return (path || fallback).split("/").pop() || fallback;
}
