// 任务产物的归组逻辑（纯函数，方便单独做回归测试）。
//
// 一条助手消息可能对应多个任务（分镜/批量审批）。每个任务的产物在 DONE 后整组
// 替换到 jobMedia[jobId]，渲染时按消息里的 jobIds 顺序拼起来；不能把上一轮任务
// 的 URL 留在 images/videos 里，否则素材页已经是新图，会话还显示旧图。

export interface JobMedia {
  images: string[];
  videos: string[];
}

export interface MediaLikeAsset {
  id: string;
  kind: string;
  jobId?: string | null;
  source?: string | null;
  /** 任务内生成顺序（毫秒）；同毫秒时按调用方给的原顺序兜底。 */
  createdAt?: number | null;
}

export interface MessageMediaSource {
  images?: string[];
  videos?: string[];
  jobIds?: string[];
  jobMedia?: Record<string, JobMedia>;
}

/** 上传的参考图、文本附件不是任务产物；jobId 明确不匹配的也排除。 */
export function isJobArtifact(asset: MediaLikeAsset, jobId?: string): boolean {
  if (asset.source === "uploaded") return false;
  if (asset.kind === "text") return false;
  if (jobId && asset.jobId && asset.jobId !== jobId) return false;
  return true;
}

function pushUnique(target: string[], url: string): void {
  if (!target.includes(url)) target.push(url);
}

/** 任务产物 → 图片/视频 URL；按生成时间升序，保证 n=4 的展示顺序稳定。 */
export function mediaFromAssets<T extends MediaLikeAsset>(
  assets: T[],
  urlOf: (asset: T) => string,
  jobId?: string
): JobMedia {
  const ordered = assets
    .map((asset, index) => ({ asset, index }))
    .sort((a, b) => {
      const at = a.asset.createdAt ?? 0;
      const bt = b.asset.createdAt ?? 0;
      return at === bt ? a.index - b.index : at - bt;
    });
  const images: string[] = [];
  const videos: string[] = [];
  for (const { asset } of ordered) {
    if (!isJobArtifact(asset, jobId)) continue;
    const url = urlOf(asset);
    if (asset.kind === "video") pushUnique(videos, url);
    else if (asset.kind === "image") pushUnique(images, url);
  }
  return { images, videos };
}

/** 把多个任务的产物按任务顺序合并，去重。 */
export function aggregateJobMedia(
  jobMedia: Record<string, JobMedia> | undefined,
  jobIds?: string[]
): JobMedia {
  const images: string[] = [];
  const videos: string[] = [];
  if (!jobMedia) return { images, videos };
  const ordered = (jobIds ?? []).filter((id) => jobMedia[id] != null);
  for (const id of Object.keys(jobMedia)) {
    if (!ordered.includes(id)) ordered.push(id);
  }
  for (const id of ordered) {
    const media = jobMedia[id];
    if (!media) continue;
    for (const url of media.images) pushUnique(images, url);
    for (const url of media.videos) pushUnique(videos, url);
  }
  return { images, videos };
}


export interface JobMediaGroup {
  jobId: string;
  /** 这条消息里第几次生成（1 起，按 jobIds 顺序）。 */
  order: number;
  media: JobMedia;
}

/** 按任务分组：不同 job 的产物绝不合并，保持各自内部的图片/视频顺序。 */
export function jobMediaGroups(source: MessageMediaSource): JobMediaGroup[] {
  const jobMedia = source.jobMedia;
  if (!jobMedia) return [];
  const ids = source.jobIds ?? [];
  const ordered = ids.filter((id) => jobMedia[id] != null);
  for (const id of Object.keys(jobMedia)) {
    if (!ordered.includes(id)) ordered.push(id);
  }
  return ordered
    .map((jobId) => {
      const index = ids.indexOf(jobId);
      return {
        jobId,
        order: index >= 0 ? index + 1 : ordered.indexOf(jobId) + 1,
        media: jobMedia[jobId],
      };
    })
    .filter((group) => group.media.images.length > 0 || group.media.videos.length > 0);
}

/**
 * 渲染用媒体：有任务产物时只认 jobMedia（按 jobIds 排序），否则退回消息里
 * 直接带的 images/videos（旧数据、直出标记的兜底）。
 */
export function messageMedia(msg: MessageMediaSource): JobMedia {
  const jobMedia = msg.jobMedia;
  if (jobMedia && Object.keys(jobMedia).length > 0) {
    return aggregateJobMedia(jobMedia, msg.jobIds);
  }
  return { images: msg.images ?? [], videos: msg.videos ?? [] };
}
