// Ported from mcode-webui/minimax-code (MIT) — see ../UPSTREAM.md for the source commit and the
// adaptations made for this repository. Class names and behaviour are kept as upstream wrote them.

// The model's thinking scale, drawn as the composer's effort rail.
//
// The scale is the model's own (`effortScaleFor`); this control only draws and
// moves it. Pointer drag previews locally and commits once when the gesture
// ends, while the native range input underneath carries keyboard and assistive
// technology semantics. The visual treatment for the top depth stop comes from
// the shared range motion contract — no feature-local animation timing lives
// here.

import {
  useCallback,
  useEffect,
  useRef,
  useState,
  type ChangeEvent,
  type PointerEvent as ReactPointerEvent,
  type ReactElement,
} from "react";

import {
  effortStopIndex,
  effortStopRatio,
  isUltraEffort,
  type WebuiEffortScale,
} from "../projection/effort-scale.ts";

export interface WebuiModelEffortSliderProps {
  readonly scale: WebuiEffortScale;
  /** The level the model is on now. */
  readonly value: string;
  /** A switch has only its two end states, so it uses a shorter rail. */
  readonly binary: boolean;
  /** Called once, when the drag ends on a level. */
  readonly onCommit: (value: string) => void;
  /** The level under the pointer, for live labels while dragging. */
  readonly onPreviewChange?: (value: string | undefined) => void;
}

/**
 * The travel of the thumb, as a CSS length expression.
 *
 * The stops sit inside the track by the thumb's radius on each side, so the
 * thumb is always whole on the track — a circle at the very end of a bar
 * hangs off it, and a scale whose end stop is half off the rail reads as a
 * control that was cut short.
 */
const THUMB_RADIUS = 19;
const TRAVEL = `calc(${THUMB_RADIUS}px + (100% - ${THUMB_RADIUS * 2}px) *`;

// Fixed star field inside the Ultra gradient. Positions are percentages so the
// constellation scales with the rail instead of depending on its pixel width.
const ULTRA_STARS: readonly { readonly left: number; readonly top: number; readonly size: number }[] = [
  { left: 7, top: 60, size: 2 },
  { left: 8, top: 34, size: 2 },
  { left: 12, top: 38, size: 3 },
  { left: 17, top: 52, size: 2 },
  { left: 28, top: 55, size: 2 },
  { left: 34, top: 28, size: 1.5 },
  { left: 41, top: 50, size: 3.2 },
  { left: 46, top: 31, size: 3 },
  { left: 48, top: 53, size: 2 },
  { left: 49, top: 26, size: 1.6 },
  { left: 51, top: 42, size: 2 },
  { left: 56, top: 63, size: 2.6 },
  { left: 59, top: 41, size: 2.3 },
  { left: 64, top: 70, size: 2 },
  { left: 71, top: 60, size: 4 },
  { left: 78, top: 30, size: 1.5 },
  { left: 83, top: 50, size: 2.8 },
  { left: 88, top: 39, size: 2.7 },
  { left: 94, top: 51, size: 2 },
];

export function WebuiModelEffortSlider({
  scale,
  value,
  binary,
  onCommit,
  onPreviewChange,
}: WebuiModelEffortSliderProps): ReactElement {
  const railRef = useRef<HTMLDivElement | null>(null);
  const inputRef = useRef<HTMLInputElement | null>(null);
  const draggingRef = useRef(false);
  const [preview, setPreview] = useState<string | undefined>(undefined);

  useEffect(() => {
    if (draggingRef.current || preview === undefined || preview !== value) return;
    setPreview(undefined);
    onPreviewChange?.(undefined);
  }, [onPreviewChange, preview, value]);

  const total = scale.stops.length;
  const activeValue = preview ?? value;
  const index = effortStopIndex(scale, activeValue);
  const ratio = effortStopRatio(Math.max(index, 0), total);
  const ultra = isUltraEffort(scale, activeValue, binary);
  const position = `${TRAVEL} ${ratio})`;
  const ariaValueText = scale.disabled
    ? "不支持思考"
    : ultra
      ? `${scale.stops[index]?.label ?? activeValue}，使用额度消耗更快`
      : scale.stops[index]?.label ?? activeValue;

  /** The stop under a pointer, as the nearest one. */
  const stopAt = useCallback(
    (clientX: number): string | undefined => {
      const rail = railRef.current;
      if (!rail || total === 0) return undefined;
      const rect = rail.getBoundingClientRect();
      if (rect.width <= 0) return undefined;
      // The travel is inset, so the pointer is measured against the inset
      // range rather than against the whole rail.
      const inset = THUMB_RADIUS;
      const travel = rect.width - inset * 2;
      if (travel <= 0) return undefined;
      const pointerRatio = (clientX - rect.left - inset) / travel;
      const last = total - 1;
      const at = Math.min(last, Math.max(0, Math.round(pointerRatio * last)));
      return scale.stops[at]?.value;
    },
    [scale, total],
  );

  const handlePointerDown = (event: ReactPointerEvent<HTMLDivElement>): void => {
    if (scale.disabled || !event.isPrimary || event.button !== 0) return;
    // A quick second drag over the gradient can start native drag-and-drop
    // and cancel pointer capture. The rail focuses its range explicitly.
    event.preventDefault();
    draggingRef.current = true;
    event.currentTarget.setPointerCapture(event.pointerId);
    inputRef.current?.focus({ preventScroll: true });
    const stop = stopAt(event.clientX);
    if (stop !== undefined) {
      setPreview(stop);
      onPreviewChange?.(stop);
    }
  };

  const handlePointerMove = (event: ReactPointerEvent<HTMLDivElement>): void => {
    if (!draggingRef.current) return;
    const stop = stopAt(event.clientX);
    if (stop !== undefined) {
      setPreview(stop);
      onPreviewChange?.(stop);
    }
  };

  const handlePointerUp = (event: ReactPointerEvent<HTMLDivElement>): void => {
    if (!draggingRef.current) return;
    draggingRef.current = false;
    if (event.currentTarget.hasPointerCapture(event.pointerId)) {
      event.currentTarget.releasePointerCapture(event.pointerId);
    }
    const stop = stopAt(event.clientX);
    if (stop !== undefined && stop !== value) {
      // Keep the chosen stop visible while the owner commits it. The owner
      // updates `value` on success; the effect above then releases this preview.
      setPreview(stop);
      onPreviewChange?.(stop);
      onCommit(stop);
    } else {
      setPreview(undefined);
      onPreviewChange?.(undefined);
    }
  };

  /**
   * A cancelled gesture is not a choice.
   *
   * The browser took the pointer away — a scroll, a system gesture — so the
   * drag ends without committing: the thumb goes back to where the model
   * actually is.
   */
  const handlePointerCancel = (): void => {
    if (!draggingRef.current) return;
    draggingRef.current = false;
    setPreview(undefined);
    onPreviewChange?.(undefined);
  };

  const handleRangeChange = (event: ChangeEvent<HTMLInputElement>): void => {
    if (scale.disabled) return;
    const at = Number(event.currentTarget.value);
    const stop = scale.stops[at];
    if (!stop || stop.value === value) return;
    setPreview(stop.value);
    onPreviewChange?.(stop.value);
    onCommit(stop.value);
  };

  return (
    <div
      className="webui-model-effort-slider"
      data-webui-model-effort-slider="true"
      data-ultra={ultra ? "true" : "false"}
      data-disabled={scale.disabled ? "true" : "false"}
      data-binary={binary ? "true" : "false"}
    >
      <div
        ref={railRef}
        className="webui-model-effort-rail"
        onPointerDown={handlePointerDown}
        onPointerMove={handlePointerMove}
        onPointerUp={handlePointerUp}
        onPointerCancel={handlePointerCancel}
        onLostPointerCapture={handlePointerCancel}
      >
        <div className="webui-model-effort-track" />
        <div
          className="webui-model-effort-fill"
          style={{ width: `calc(${position} - 1px)` }}
        >
          <span
            className="webui-model-effort-ultra-fill"
            data-ultra={ultra ? "true" : "false"}
            aria-hidden="true"
          >
            {ULTRA_STARS.map((star, starIndex) => (
              <span
                key={`${star.left}-${star.top}-${starIndex}`}
                className="webui-model-effort-star"
                data-webui-range-spark=""
                style={{
                  left: `${star.left}%`,
                  top: `${star.top}%`,
                  width: `${star.size}px`,
                  height: `${star.size}px`,
                }}
              />
            ))}
          </span>
        </div>
        {scale.stops.map((stop, at) => (
          <span
            key={stop.value}
            className="webui-model-effort-dot"
            data-passed={at <= index ? "true" : "false"}
            style={{ left: `${TRAVEL} ${effortStopRatio(at, total)})` }}
          />
        ))}
        <span
          className="webui-model-effort-thumb"
          style={{ left: position }}
        />
        <input
          ref={inputRef}
          className="webui-model-effort-range"
          type="range"
          min={0}
          max={Math.max(0, total - 1)}
          step={1}
          value={Math.max(0, index)}
          disabled={scale.disabled}
          aria-label="思考程度"
          aria-valuetext={ariaValueText}
          onChange={handleRangeChange}
        />
      </div>
    </div>
  );
}
