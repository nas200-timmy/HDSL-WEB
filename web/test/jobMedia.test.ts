import test from "node:test";
import assert from "node:assert/strict";
import {
  aggregateJobMedia,
  isJobArtifact,
  mediaFromAssets,
  messageMedia,
  type MediaLikeAsset,
} from "../src/studio/jobMedia.ts";

const urlOf = (asset: MediaLikeAsset) => `/api/assets/${asset.id}/file`;

function image(id: string, jobId: string, createdAt: number): MediaLikeAsset {
  return { id, kind: "image", jobId, source: "generated", createdAt };
}

test("DONE 后整组替换：消息里不再保留上一轮的旧图 URL", () => {
  // 旧消息里已经有一张上一轮任务留下的图（或工具预览图）。
  const stale = { images: ["/api/assets/old-job/file"], videos: [] as string[] };
  // 新任务 DONE，轮询拿到新产物，按 jobId 归组。
  const fresh = mediaFromAssets([image("new-1", "job-new", 10)], urlOf);
  const rendered = messageMedia({
    ...stale,
    jobIds: ["job-new"],
    jobMedia: { "job-new": fresh },
  });
  assert.deepEqual(rendered.images, ["/api/assets/new-1/file"]);
  assert.equal(rendered.images.includes("/api/assets/old-job/file"), false);
});

test("n=4 的产物全部取回，并按生成时间顺序渲染", () => {
  const assets = [
    image("shot-3", "job-n4", 30),
    image("shot-1", "job-n4", 10),
    image("shot-4", "job-n4", 40),
    image("shot-2", "job-n4", 20),
  ];
  const media = mediaFromAssets(assets, urlOf);
  assert.equal(media.images.length, 4);
  assert.deepEqual(media.images, [
    "/api/assets/shot-1/file",
    "/api/assets/shot-2/file",
    "/api/assets/shot-3/file",
    "/api/assets/shot-4/file",
  ]);
});

test("上传的参考图和 jobId 不匹配的资产不算任务产物", () => {
  const assets: MediaLikeAsset[] = [
    image("generated-1", "job-a", 1),
    { id: "upload-1", kind: "image", jobId: "job-a", source: "uploaded", createdAt: 2 },
    image("other-job", "job-b", 3),
  ];
  assert.equal(isJobArtifact(assets[1], "job-a"), false);
  assert.equal(isJobArtifact(assets[2], "job-a"), false);
  const media = mediaFromAssets(assets, urlOf, "job-a");
  assert.deepEqual(media.images, ["/api/assets/generated-1/file"]);
});

test("一条消息里多个任务按 jobIds 顺序合并产物，不遗漏任何一组", () => {
  const media = aggregateJobMedia(
    {
      "job-a": mediaFromAssets([image("a-1", "job-a", 1), image("a-2", "job-a", 2)], urlOf),
      "job-b": mediaFromAssets([image("b-1", "job-b", 3)], urlOf),
    },
    ["job-b", "job-a"]
  );
  assert.deepEqual(media.images, [
    "/api/assets/b-1/file",
    "/api/assets/a-1/file",
    "/api/assets/a-2/file",
  ]);
});

test("没有 jobMedia 时退回消息自带的 images/videos（旧数据兜底）", () => {
  const rendered = messageMedia({
    images: ["/api/assets/legacy/file"],
    videos: ["/api/assets/legacy-video/file"],
  });
  assert.deepEqual(rendered.images, ["/api/assets/legacy/file"]);
  assert.deepEqual(rendered.videos, ["/api/assets/legacy-video/file"]);
});
