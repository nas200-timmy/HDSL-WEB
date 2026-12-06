// 面板聊天的交错渲染：正文按轮次插回原来的位置。
//
// 步骤（思考 / 检索）直接交给原有的 Timeline 组件，用同一套 .chat-timeline-* 样式
// ——容器一条竖线、标题前的 ▸ 三角、正文无额外边框。这里不另造视觉，只负责把
// 正文从「整段答案」拆回它原本所在的轮次之间。

import { Markdown } from "./Markdown";
import { Timeline } from "./Timeline";
import type { InterleavedBlock } from "./interleaved";
import type { ChatSearchHit } from "../../types";

export function InterleavedTimeline({
  blocks, tail, citations, sources, streaming,
}: {
  blocks: InterleavedBlock[];
  /** content 里没被 parts 覆盖的尾巴（最终答案）。 */
  tail: string;
  citations: Record<string, string>;
  sources: ChatSearchHit[];
  streaming: boolean;
}) {
  const all: InterleavedBlock[] = tail.trim()
    ? [...blocks, { kind: "text", text: tail }]
    : blocks;

  return (
    <>
      {all.map((block, index) => {
        if (block.kind === "text") {
          return (
            <div className="chat-bubble" key={`t${index}`}>
              <Markdown content={block.text} citations={citations} sources={sources} />
              {streaming && index === all.length - 1 && <span className="chat-cursor" />}
            </div>
          );
        }
        return (
          <Timeline
            key={`s${index}`}
            steps={block.steps}
            live={streaming && index === all.length - 1}
          />
        );
      })}
    </>
  );
}
