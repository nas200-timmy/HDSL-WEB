import { Image as ImageIcon, RefreshCw } from "lucide-react";
import { createContext, useContext, useEffect, useRef, useState } from "react";
import { fullImage, requestImage } from "../chat-images";

export const PauseChatImages = createContext(false);

type Props = {
  src: string;
  alt: string;
  attachment?: boolean;
  open: (image: { src: string; alt: string; thumbnail?: string }) => void;
};

export function ChatImage(props: Props) {
  // A reused item can change from an optimistic data URL to a saved attachment.
  return <ImageButton key={props.src} {...props} />;
}

function ImageButton({ src, alt, attachment, open }: Props) {
  const paused = useContext(PauseChatImages);
  const ref = useRef<HTMLButtonElement>(null);
  // Only use a credentialed fetch for the app's own file routes. Let the
  // browser handle external and embedded images without requiring CORS.
  const managed = /^\/(?!\/)[^?#]*(?:api\/(?:files|generated-images)\/raw\?|attachments\/)/.test(
    src,
  );
  const [thumb, setThumb] = useState(false);
  const [url, setUrl] = useState(managed ? "" : src);
  const [error, setError] = useState(false);
  useEffect(() => {
    const node = ref.current;
    if (!node || paused || url || error || !managed) return;
    let cancel: (() => void) | undefined;
    let near = false;
    const update = () => {
      if (!near || document.hidden) {
        cancel?.();
        cancel = undefined;
      } else if (!cancel) {
        cancel = requestImage(
          src,
          (blob, thumbnail) => {
            setThumb(thumbnail);
            if (!blob) setError(true);
            else setUrl(URL.createObjectURL(blob));
          },
          attachment ? alt : undefined,
        );
      }
    };
    const observer = new IntersectionObserver(
      ([entry]) => {
        near = entry.isIntersecting;
        update();
      },
      { root: node.closest(".conversation"), rootMargin: "80px 0px" },
    );
    observer.observe(node);
    document.addEventListener("visibilitychange", update);
    return () => {
      observer.disconnect();
      document.removeEventListener("visibilitychange", update);
      cancel?.();
    };
  }, [src, managed, url, paused, error, attachment, alt]);
  useEffect(
    () => () => {
      if (managed && url) URL.revokeObjectURL(url);
    },
    [managed, url],
  );
  const name = alt || "image";
  return (
    <button
      ref={ref}
      type="button"
      className={
        attachment
          ? "user-attachment-preview"
          : `conversation-image${!url || error ? " placeholder" : ""}`
      }
      aria-label={error ? "Retry loading " + name : "View " + name}
      aria-busy={!error && !url}
      disabled={!url && !error}
      onClick={() => {
        if (error) {
          if (managed) setUrl("");
          setError(false);
        } else open(thumb ? { src, alt, thumbnail: url } : { src: url, alt });
      }}
    >
      {error ? (
        <span className="image-placeholder">
          <RefreshCw />
          {!attachment && "Retry image"}
        </span>
      ) : url ? (
        <img
          src={url}
          alt={attachment ? "" : alt}
          decoding="async"
          loading={managed ? "eager" : "lazy"}
          fetchPriority="low"
          onError={() => setError(true)}
        />
      ) : (
        <span className="image-placeholder">
          <ImageIcon />
        </span>
      )}
    </button>
  );
}

export function OriginalImage({
  src,
  thumbnail,
  alt,
  close,
}: {
  src: string;
  thumbnail: string;
  alt: string;
  close: (value: null) => void;
}) {
  const [url, setUrl] = useState("");
  const [failed, setFailed] = useState(false);
  useEffect(() => {
    let live = true;
    let local = "";
    const cancel = fullImage(
      src,
      (blob) => {
        if (!live) return;
        if (!blob) setFailed(true);
        else {
          local = URL.createObjectURL(blob);
          setUrl(local);
        }
      },
      () => close(null),
    );
    const key = (e: KeyboardEvent) => {
      if (e.key === "Escape") close(null);
    };
    document.addEventListener("keydown", key);
    return () => {
      live = false;
      cancel();
      if (local) URL.revokeObjectURL(local);
      document.removeEventListener("keydown", key);
    };
  }, [src, close]);
  return (
    <>
      <img src={url || thumbnail} alt={alt} decoding="async" />
      {!url && (
        <div className="original-state" role="status">
          {failed ? (
            <a href={src} target="_blank" rel="noreferrer">
              Open original
            </a>
          ) : (
            "Loading original…"
          )}
        </div>
      )}
    </>
  );
}
