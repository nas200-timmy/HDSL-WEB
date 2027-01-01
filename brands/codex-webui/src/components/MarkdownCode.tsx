import { useEffect, useRef, useState } from "react";
import { Check, CodeXml, Copy } from "lucide-react";
import type { Components } from "react-markdown";
import { copyText } from "../clipboard";

const supported = new Set(
  "js javascript jsx ts typescript tsx json bash sh shell python py css html xml sql diff".split(
    " ",
  ),
);
let worker: Worker | undefined;
let sequence = 0;
const requests = new Map<number, (html: string | null) => void>();

function highlight(code: string, lang: string, receive: (html: string | null) => void) {
  if (!worker) {
    worker = new Worker(new URL("../highlight.worker.ts", import.meta.url), { type: "module" });
    worker.onmessage = ({ data }) => {
      requests.get(data.id)?.(data.html);
      requests.delete(data.id);
    };
    worker.onerror = () => {
      worker?.terminate();
      worker = undefined;
      requests.clear();
    };
  }
  const id = ++sequence;
  requests.set(id, receive);
  worker.postMessage({ id, code, language: lang === "shell" ? "bash" : lang });
  return () => {
    requests.delete(id);
  };
}

function CodeBlock({ code, language }: { code: string; language: string }) {
  const container = useRef<HTMLElement>(null);
  const [result, setResult] = useState<{ source: string; language: string; html: string }>();
  const [status, setStatus] = useState<"Copy" | "Copied" | "Copy failed">("Copy");
  useEffect(() => {
    if (status === "Copy") return;
    const timeout = window.setTimeout(() => setStatus("Copy"), 1800);
    return () => window.clearTimeout(timeout);
  }, [status]);
  useEffect(() => {
    if (
      !container.current ||
      code.length > 24_000 ||
      !supported.has(language) ||
      !window.Worker ||
      !window.IntersectionObserver
    )
      return;
    let cancel: (() => void) | undefined;
    let timer: number | undefined;
    // Don't tokenize invisible history or dispatch work for every streamed token.
    const observer = new IntersectionObserver(
      ([entry]) => {
        if (!entry.isIntersecting) return;
        observer.disconnect();
        timer = window.setTimeout(() => {
          try {
            cancel = highlight(code, language, (html) => {
              if (html) setResult({ source: code, language, html });
            });
          } catch {
            // Workers may be disabled by the embedding page. Keep the plain text.
          }
        }, 160);
      },
      { rootMargin: "150px" },
    );
    observer.observe(container.current);
    return () => {
      observer.disconnect();
      window.clearTimeout(timer);
      cancel?.();
    };
  }, [code, language]);
  return (
    <figure className="code-block" ref={container}>
      <figcaption>
        <CodeXml aria-hidden="true" />
        <span>{language || "code"}</span>
        <button
          type="button"
          aria-label="Copy code"
          onClick={() => {
            void copyText(code).then(
              () => setStatus("Copied"),
              () => setStatus("Copy failed"),
            );
          }}
        >
          {status === "Copied" ? <Check /> : <Copy />}
          <span aria-live="polite">{status}</span>
        </button>
      </figcaption>
      <pre>
        {result && result.source === code && result.language === language ? (
          // Only the bundled highlighter's escaped markup may enter this branch.
          <code className="hljs" dangerouslySetInnerHTML={{ __html: result.html }} />
        ) : (
          <code>{code}</code>
        )}
      </pre>
    </figure>
  );
}

export const MarkdownCode: Components["pre"] = ({ node, children }) => {
  const child = node?.children[0];
  if (child?.type !== "element" || child.tagName !== "code" || child.children[0]?.type !== "text")
    return <pre>{children}</pre>;
  const language =
    /(?:^|\s)language-([\w+#.-]+)/.exec(String(child.properties.className || ""))?.[1] || "";
  return (
    <CodeBlock
      language={language.toLowerCase().slice(0, 32)}
      code={child.children[0].value.replace(/\n$/, "")}
    />
  );
};
