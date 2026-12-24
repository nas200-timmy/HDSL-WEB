import { lazy, Suspense } from "react";
import type { ComponentType, ReactNode } from "react";

// Loosened props typing: upstream agegr targets React 19 types while the panel ships React 18.
export default function dynamic(
  loader: () => Promise<unknown>,
  _options?: { ssr?: boolean; loading?: () => unknown },
) {
  const Component = lazy(async () => {
    const mod = (await loader()) as { default?: ComponentType<never> } | ComponentType<never>;
    const resolved = (mod && typeof mod === "object" && "default" in mod ? mod.default : mod) as ComponentType<Record<string, unknown>>;
    return { default: resolved };
  });
  return function DynamicWrapper(props: Record<string, unknown>): ReactNode {
    return <Suspense fallback={null}><Component {...props} /></Suspense>;
  };
}
