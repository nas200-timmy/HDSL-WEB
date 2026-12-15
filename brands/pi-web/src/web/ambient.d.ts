declare namespace NodeJS {
  interface Process {
    parentPort?: {
      on(event: string, listener: (event: { data: any; ports?: unknown[] }) => void): void;
      postMessage(message: unknown): void;
    };
  }
}

declare module "react" {
  export type CSSProperties = Record<string, string | number | undefined>;
}

declare module "react-markdown" {
  export type Options = {
    components?: Record<string, any>;
    remarkPlugins?: any[];
    rehypePlugins?: any[];
    [key: string]: any;
  };
}

declare module "rehype-katex";
declare module "rehype-raw";
