import React from "react";

// Field：标签在上、输入在下，hint 与 error 各就各位。
export function Field({
  label,
  hint,
  error,
  className,
  children,
}: {
  label?: React.ReactNode;
  hint?: React.ReactNode;
  error?: string | null;
  className?: string;
  children: React.ReactNode;
}) {
  return (
    <div className={`field${error ? " has-error" : ""}${className ? ` ${className}` : ""}`}>
      {(label || hint) && (
        <div className="field-label-row">
          {label && <span className="field-label">{label}</span>}
          {hint && <span className="field-hint">{hint}</span>}
        </div>
      )}
      {children}
      {error && <span className="field-error">{error}</span>}
    </div>
  );
}

export const Input = React.forwardRef<
  HTMLInputElement,
  React.InputHTMLAttributes<HTMLInputElement> & { small?: boolean }
>(function Input({ small, className, ...rest }, ref) {
  return (
    <input ref={ref} className={`input${small ? " input-sm" : ""}${className ? ` ${className}` : ""}`} {...rest} />
  );
});

export function Select({ className, ...rest }: React.SelectHTMLAttributes<HTMLSelectElement>) {
  return <select className={`select${className ? ` ${className}` : ""}`} {...rest} />;
}

export const Textarea = React.forwardRef<
  HTMLTextAreaElement,
  React.TextareaHTMLAttributes<HTMLTextAreaElement>
>(function Textarea({ className, ...rest }, ref) {
  return <textarea ref={ref} className={`textarea${className ? ` ${className}` : ""}`} {...rest} />;
});
