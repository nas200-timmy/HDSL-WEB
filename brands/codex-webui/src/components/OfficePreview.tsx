import { useState, useRef, useEffect, useLayoutEffect } from "react";
import { ChevronLeft, ChevronRight, FileText, Sheet, Presentation } from "lucide-react";
import { columnName, type OfficeModel, type Sheet as SheetData, type Slide } from "../office/model";
import "../office/viewer.css";

// Locations live only as long as the parsed document and its sheets.
const positions = new WeakMap<OfficeModel | SheetData, number>();
function usePosition(item: OfficeModel | SheetData) {
  const [position, setPosition] = useState(() => positions.get(item) ?? 0);
  return [
    position,
    (value: number) => {
      positions.set(item, value);
      setPosition(value);
    },
  ] as const;
}

const offsets = new WeakMap<OfficeModel | SheetData, { page: number; top: number; left: number }>();
function useScrollPosition(item: OfficeModel | SheetData, page = 0) {
  const ref = useRef<HTMLDivElement>(null);
  useLayoutEffect(() => {
    const element = ref.current;
    if (!element) return;
    const offset = offsets.get(item);
    if (offset?.page === page) element.scrollTo(offset.left, offset.top);
    return () => {
      offsets.set(item, { page, top: element.scrollTop, left: element.scrollLeft });
    };
  }, [item, page]);
  return ref;
}

function Picture({ file }: { file: Blob }) {
  const ref = useRef<HTMLImageElement>(null);
  useEffect(() => {
    const url = URL.createObjectURL(file);
    if (ref.current) ref.current.src = url;
    return () => URL.revokeObjectURL(url);
  }, [file]);
  return <img ref={ref} alt="内嵌图片" loading="lazy" />;
}

function Worksheet({ sheet }: { sheet: SheetData }) {
  const [page, setPage] = usePosition(sheet);
  const grid = useScrollPosition(sheet, page);
  const rows = sheet.rows.slice(page * 50, page * 50 + 50);
  const columns = Array.from({ length: sheet.cols }, (_, i) => i);
  if (!rows.length) return <p className="sheet-empty">此工作表为空。</p>;
  return (
    <>
      <div ref={grid} className="sheet-grid" key={page} tabIndex={0}>
        <table aria-label={sheet.name}>
          <thead>
            <tr>
              <th />
              {columns.map((i) => (
                <th scope="col" key={i}>
                  {columnName(i)}
                </th>
              ))}
            </tr>
          </thead>
          <tbody>
            {rows.map((row, i) => (
              <tr key={i}>
                <th scope="row">{row.number}</th>
                {columns.map((col) => (
                  <td title={row.cells[col]} key={col}>
                    {row.cells[col]}
                  </td>
                ))}
              </tr>
            ))}
          </tbody>
        </table>
      </div>
      {sheet.rows.length > 50 && (
        <div className="office-pager">
          <button aria-label="上一页行" disabled={!page} onClick={() => setPage(page - 1)}>
            <ChevronLeft />
          </button>
          <span>
            {page * 50 + 1}–{page * 50 + rows.length} / 共 {sheet.rows.length} 行
          </span>
          <button
            aria-label="下一页行"
            disabled={page * 50 + 50 >= sheet.rows.length}
            onClick={() => setPage(page + 1)}
          >
            <ChevronRight />
          </button>
        </div>
      )}
    </>
  );
}

function SlidePage({ slide, ratio }: { slide: Slide; ratio: number }) {
  return (
    <div className="slide-stage">
      <div className="slide-view" style={{ aspectRatio: ratio, backgroundColor: slide.background }}>
        {slide.shapes.map((shape, i) => (
          <div
            key={i}
            className="slide-shape"
            style={{
              left: shape.x * 100 + "%",
              top: shape.y * 100 + "%",
              width: shape.w * 100 + "%",
              height: shape.h * 100 + "%",
              backgroundColor: shape.fill,
            }}
          >
            {shape.image && <Picture file={shape.image} />}
            {shape.paragraphs.map((p, j) => (
              <p
                key={j}
                style={{
                  fontSize: p.size * 100 + "cqw",
                  fontWeight: p.bold ? 700 : 400,
                  color: p.color,
                  textAlign: p.align === "ctr" ? "center" : p.align === "r" ? "right" : "left",
                }}
              >
                {p.text}
              </p>
            ))}
          </div>
        ))}
        {!slide.shapes.length && <span>幻灯片内容不可用</span>}
      </div>
    </div>
  );
}

function slideTitle(slide: Slide) {
  return slide.shapes
    .flatMap((s) => s.paragraphs)
    .reduce((largest, current) => (current.size > largest.size ? current : largest), {
      size: 0,
      text: "",
    }).text;
}

export default function OfficePreview({ model }: { model: OfficeModel }) {
  const [index, setIndex] = usePosition(model);
  const documentView = useScrollPosition(model);
  const slides = model.type === "pptx" ? model.slides : [];
  const Icon = model.type === "xlsx" ? Sheet : model.type === "pptx" ? Presentation : FileText;
  return (
    <section
      className={"office-view " + model.type}
      aria-label={model.type.toUpperCase() + " preview"}
    >
      <div className="office-bar">
        <Icon />
        <strong>
          {model.type === "xlsx" ? "Workbook" : model.type === "pptx" ? "Slides" : "Document"}
        </strong>
        <span>只读</span>
        {model.type === "pptx" && (
          <div className="office-pager">
            <button
              aria-label="上一张幻灯片"
              disabled={!index}
              onClick={() => setIndex(index - 1)}
            >
              <ChevronLeft />
            </button>
            <span aria-live="polite">
              {index + 1} / {slides.length}
            </span>
            <button
              aria-label="下一张幻灯片"
              disabled={index + 1 >= slides.length}
              onClick={() => setIndex(index + 1)}
            >
              <ChevronRight />
            </button>
          </div>
        )}
      </div>
      {model.type === "docx" && (
        <div ref={documentView} className="word-scroll" tabIndex={0}>
          <article className="word-page">
            {model.blocks.map((block, i) => {
              if (block.kind === "picture") return <Picture key={i} file={block.image} />;
              if (block.kind === "table")
                return (
                  <div className="word-table" key={i}>
                    <table>
                      <tbody>
                        {block.rows.map((row, j) => (
                          <tr key={j}>
                            {row.map((cell, k) => (
                              <td key={k}>{cell}</td>
                            ))}
                          </tr>
                        ))}
                      </tbody>
                    </table>
                  </div>
                );
              return (
                <p
                  key={i}
                  data-level={block.level}
                  style={{ textAlign: block.center ? "center" : "left" }}
                >
                  {block.bullet && "• "}
                  {block.runs.map((r, j) => (
                    <span
                      key={j}
                      style={{
                        color: r.color,
                        fontStyle: r.italic ? "italic" : undefined,
                        fontWeight: r.bold ? 700 : undefined,
                      }}
                    >
                      {r.text}
                    </span>
                  ))}
                </p>
              );
            })}
          </article>
        </div>
      )}
      {model.type === "xlsx" && (
        <>
          <Worksheet key={index} sheet={model.sheets[index]} />
          <div className="sheet-tabs" role="group" aria-label="工作表">
            {model.sheets.map((sheet, i) => (
              <button key={i} aria-pressed={i === index} onClick={() => setIndex(i)}>
                {sheet.name}
              </button>
            ))}
          </div>
        </>
      )}
      {model.type === "pptx" && (
        <>
          <SlidePage key={index} slide={slides[index]} ratio={model.ratio} />
          <div key={"text-" + index} className="slide-text" tabIndex={0}>
            <b>幻灯片文本</b>
            {slides[index].shapes
              .flatMap((shape) => shape.paragraphs)
              .map((p, i) => (
                <p key={i}>{p.text}</p>
              ))}
          </div>
          <div className="slide-strip" role="group" aria-label="幻灯片选择">
            {slides.map((slide, i) => (
              <button
                key={i}
                aria-label={"Slide " + (i + 1)}
                aria-pressed={i === index}
                onClick={() => setIndex(i)}
              >
                {i + 1}
                <span>{slideTitle(slide) || "Slide " + (i + 1)}</span>
              </button>
            ))}
          </div>
        </>
      )}
      <footer>
        {model.limited
          ? "部分内容预览已省略，下载可查看完整文件。"
          : "简化预览 · 下载原文件可查看完整排版。"}
      </footer>
    </section>
  );
}
