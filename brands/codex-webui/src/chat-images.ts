import { startTask, pageId, type TaskHandle } from "./background";
// Keep a small, tab-local pool of original image bytes. All reads still
// revalidate permissions and the file version, including after a session switch.
type Entry = { blob: Blob; tag: string };
const cache = new Map<string, Entry>();
const budget = 12 * 1024 * 1024;
let bytes = 0;

function keyFor(url: string) {
  // A preview and an inline view of the same scoped file share a validator.
  return url.replace("/api/files/preview?", "/api/files/raw?");
}

export function cachedImage(url: string) {
  return cache.get(keyFor(url));
}

export function storeImage(url: string, blob: Blob, tag?: string) {
  const key = keyFor(url);
  bytes -= cache.get(key)?.blob.size ?? 0;
  cache.delete(key);
  if (!tag || blob.size > budget) return;
  cache.set(key, { blob, tag });
  bytes += blob.size;
  for (const [old, entry] of cache) {
    if (bytes <= budget && cache.size <= 24) break;
    bytes -= entry.blob.size;
    cache.delete(old);
  }
}

function nameFor(url: string) {
  const params = new URLSearchParams(url.split("?")[1] ?? "");
  return params.get("path")?.split("/").pop() || "Image";
}

type Job = {
  listeners: Set<Listener>;
  controller?: AbortController;
  task: TaskHandle;
  receiving?: boolean;
};
type Listener = (blob: Blob | null, thumbnail: boolean) => void;
const jobs = new Map<string, Job>();
let running = 0;

export function thumbnailStage(id: number, phase: string) {
  for (const job of jobs.values()) {
    if (job.task.id !== id || job.receiving) continue;
    if (phase === "queued") job.task.update({ stage: "Waiting for thumbnail", queued: true });
    if (phase === "generating") job.task.update({ stage: "Generating thumbnail", queued: false });
  }
}

async function loadImage(url: string, signal: AbortSignal, job: Job, original = false) {
  const { task } = job;
  const variant = "thumbnail:" + url;
  const thumb = !original && cachedImage(variant);
  const cached = thumb || cachedImage(url);
  const response = await fetch(url, {
    signal,
    priority: original ? "high" : "low",
    cache: "no-store",
    headers: {
      ...(!original ? { "X-Web-Thumbnail": "1", "X-Web-Activity": pageId + "." + task.id } : {}),
      ...(cached ? { "If-None-Match": cached.tag } : {}),
    },
  });
  job.receiving = true;
  signal.throwIfAborted();
  if (response.status === 304 && cached) {
    storeImage(thumb ? variant : url, cached.blob, cached.tag);
    task.finish("done", thumb ? "Thumbnail · browser cache" : "Original · browser cache");
    return { blob: cached.blob, thumbnail: !!thumb };
  }
  if (!response.ok || !response.headers.get("content-type")?.startsWith("image/")) {
    await response.body?.cancel();
    throw new Error("Image unavailable");
  }
  const status = response.headers.get("X-Thumbnail");
  const thumbnail = !!status;
  const stage =
    status === "hit"
      ? "Thumbnail · server cache"
      : thumbnail
        ? "Thumbnail · generated"
        : "Original image";
  const total = Number(response.headers.get("content-length")) || undefined;
  task.update({ stage, queued: false, loaded: 0, total });
  const reader = response.body?.getReader();
  if (!reader) throw new Error("Empty response");
  const chunks: Uint8Array<ArrayBuffer>[] = [];
  let loaded = 0,
    last = 0;
  while (true) {
    const { done, value } = await reader.read();
    if (done) break;
    chunks.push(value);
    loaded += value.byteLength;
    if (performance.now() - last > 120) {
      task.update({ loaded });
      last = performance.now();
    }
  }
  signal.throwIfAborted();
  const blob = new Blob(chunks, { type: response.headers.get("content-type")! });
  storeImage(thumbnail ? variant : url, blob, response.headers.get("ETag") ?? undefined);
  task.update({ loaded });
  task.finish();
  return { blob, thumbnail };
}

// Reserve connections for session actions, live events and explicit file opens.
function pump() {
  for (const [url, job] of jobs) {
    if (running >= 2) break;
    if (job.controller) continue;
    const controller = new AbortController();
    job.controller = controller;
    job.task.update({ stage: "Requesting image", queued: false });
    running++;
    const timeout = globalThis.setTimeout(() => controller.abort(), 90000);
    void loadImage(url, controller.signal, job)
      .catch(() => {
        job.task.finish("failed");
        return null;
      })
      .then((result) => {
        clearTimeout(timeout);
        running--;
        if (jobs.get(url) === job) {
          jobs.delete(url);
          for (const notify of job.listeners)
            notify(result?.blob ?? null, result?.thumbnail ?? false);
        }
        pump();
      });
  }
}

export function requestImage(url: string, listener: Listener, name?: string) {
  let job = jobs.get(url);
  if (!job) {
    const cancel = () => {
      if (jobs.get(url) !== job) return;
      jobs.delete(url);
      job!.task.finish("cancelled");
      job!.controller?.abort();
      for (const notify of job!.listeners) notify(null, false);
    };
    const task = startTask({
      kind: "image",
      name: name || nameFor(url),
      stage: "Waiting for a slot",
      queued: true,
      cancel,
    });
    job = { listeners: new Set(), task };
    jobs.set(url, job);
  }
  const subscription: Listener = (blob, thumb) => listener(blob, thumb);
  job.listeners.add(subscription);
  pump();
  return () => {
    job.listeners.delete(subscription);
    if (!job.listeners.size && jobs.get(url) === job) {
      jobs.delete(url);
      job.task.finish("cancelled");
      job.controller?.abort();
    }
  };
}

export function fullImage(url: string, done: (blob: Blob | null) => void, close: () => void) {
  const controller = new AbortController();
  const task = startTask({
    kind: "image",
    name: nameFor(url),
    stage: "Opening original",
    cancel: close,
  });
  const timer = setTimeout(() => controller.abort(), 90000);
  void loadImage(url, controller.signal, { task, listeners: new Set() }, true)
    .then(({ blob }) => done(blob))
    .catch(() => {
      task.finish("failed");
      done(null);
    })
    .finally(() => clearTimeout(timer));
  return () => {
    task.finish("cancelled");
    controller.abort();
    clearTimeout(timer);
  };
}
