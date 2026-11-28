import ReactMarkdown from "react-markdown";
import remarkGfm from "remark-gfm";

export function Markdown({ children }: { children: string }) {
  return (
    <div className="markdown">
      <ReactMarkdown
        remarkPlugins={[remarkGfm]}
        components={{
          a: ({ href, children: linkChildren }) => (
            <a href={href} target="_blank" rel="noreferrer noopener">{linkChildren}</a>
          ),
          code: ({ className, children: codeChildren }) => {
            const inline = !className;
            return inline ? (
              <code className="inline-code">{codeChildren}</code>
            ) : (
              <pre className="code-block"><code>{codeChildren}</code></pre>
            );
          },
        }}
      >
        {children}
      </ReactMarkdown>
    </div>
  );
}
