#!/usr/bin/env python3
"""从 models.dev 归档 + 人工维护的媒体家族生成内置分类表。

用法：
  curl -sL -o /tmp/models-dev.zip \
    https://codeload.github.com/anomalyco/models.dev/zip/refs/heads/dev
  unzip -q /tmp/models-dev.zip -d /tmp
  python3 tools/gen-model-kinds.py /tmp/models.dev-dev/models.json \
    src/main/resources/model-kinds.json

models.dev 以语言模型为主（364 条里只有 7 个图片、5 个音频、没有视频），
所以视频/图片家族要靠下面的 curated 列表补；表里没有的 id 由
ModelKinds 的正则规则兜底。
"""

import json
import sys
from collections import Counter

CURATED = {
    "image": [
        "dall-e-3", "gpt-image-1", "gpt-image-1-mini", "imagen-3.0-generate-002",
        "imagen-4.0-generate-001", "imagen-4.0-ultra-generate-001",
        "qwen-image-3.0-pro", "qwen-image-3.0", "qwen-image-max",
        "wan2.7-image", "wan2.7-image-pro", "wan2.6-image",
        "wanx2.1-t2i-turbo", "wanx2.1-t2i-plus", "wanx2.0-t2i-turbo",
        "Kwai-Kolors/Kolors", "black-forest-labs/FLUX.1-schnell",
        "black-forest-labs/FLUX.1-dev", "fal-ai/flux/schnell", "fal-ai/flux/dev",
        "comfyui-txt2img", "placeholder-1", "seedream-3.0", "seedream-4.0",
        "stable-diffusion-xl", "sd3.5-large", "midjourney-v7",
    ],
    "video": [
        "wan3.0-video", "wan2.7-t2v", "wan2.6-t2v", "wan2.5-t2v-preview",
        "wan2.7-i2v", "wan2.6-i2v", "wan2.6-i2v-flash", "wan2.5-i2v-preview",
        "wan2.2-i2v-plus", "wan2.2-t2v-plus", "wanx2.1-t2v-turbo",
        "fal-ai/kling-video/v2.1/master/text-to-video",
        "fal-ai/kling-video/v2.1/master/image-to-video",
        "kling-v2", "kling-v2.1", "hailuo-02", "minimax-hailuo-02",
        "seedance-1.0-pro", "seedance-1.0-lite", "veo-3.0", "veo-3.1",
        "sora-2", "sora-2-pro", "pixverse-v4", "vidu-q1", "runway-gen4",
        "luma-ray-2", "placeholder-video", "placeholder-flf",
    ],
    "audio": [
        "qwen-audio-3.0-tts-plus", "qwen-audio-3.0-realtime-plus",
        "qwen-audio-3.0-asr-flash", "cosyvoice-v2", "whisper-1",
        "tts-1", "tts-1-hd", "musicgen-large", "placeholder-tts",
        "lyria-3-pro-preview", "lyria-3-clip-preview",
        "gpt-audio", "gpt-audio-mini", "gpt-4o-audio-preview",
    ],
}


def main() -> None:
    source, out = sys.argv[1], sys.argv[2]
    kinds = {}
    for model in json.load(open(source))["data"]:
        leaf = (model.get("id") or "").split("/")[-1]
        if not leaf:
            continue
        outs = (model.get("architecture") or {}).get("output_modalities") or []
        kinds[leaf] = ("video" if "video" in outs
                       else "image" if "image" in outs
                       else "audio" if "audio" in outs else "text")

    # models.dev 里少数条目的输出模态不代表用途（auto 是路由）
    for name in ("auto", "decision-model", "decision-model-preview"):
        kinds[name] = "text"
    for kind, names in CURATED.items():
        for name in names:
            kinds[name] = kind

    json.dump({
        "source": "models.dev (anomalyco/models.dev, dev branch) + curated media families",
        "generatedAt": "2026-12-02",
        "note": "leaf model id -> kind; unknown ids fall back to pattern rules in ModelKinds",
        "kinds": dict(sorted(kinds.items())),
    }, open(out, "w"), ensure_ascii=False, indent=1)
    open(out, "a").write("\n")
    print("wrote", out, "entries", len(kinds), dict(Counter(kinds.values())))


if __name__ == "__main__":
    main()
