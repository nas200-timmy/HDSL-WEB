const unsupported = (): never => {
  throw new Error("Feishu/Lark channels are not enabled in the HDSL panel web build");
};

export type Logger = {
  trace?: (...args: any[]) => void;
  error?: (...args: any[]) => void;
  warn?: (...args: any[]) => void;
  info?: (...args: any[]) => void;
  debug?: (...args: any[]) => void;
};

export type Domain = "feishu" | "lark";
export const Domain = { Feishu: "feishu" as Domain, Lark: "lark" as Domain };
export const AppType = { SelfBuild: 0 };
export const LoggerLevel = { error: 3 };

export interface HttpInstance {
  interceptors: {
    request: { use: (onFulfilled?: (request: any) => any, onRejected?: (error: any) => any) => void };
    response: { use: (onFulfilled?: (response: any) => any, onRejected?: (error: any) => any) => void };
  };
  request<T = any>(...args: any[]): Promise<T>;
}

export const defaultHttpInstance: HttpInstance = {
  interceptors: {
    request: { use: () => undefined },
    response: { use: () => undefined },
  },
  request: () => unsupported(),
};

export class Client {
  readonly im: any;
  readonly cardkit: any;
  constructor(..._args: any[]) {
    unsupported();
  }
  request<T = any>(..._args: any[]): Promise<T> {
    return unsupported();
  }
}

export class WSClient {
  constructor(_options: {
    onReady?: () => void;
    onError?: (error: unknown) => void;
    onReconnecting?: () => void;
    onReconnected?: () => void;
    [key: string]: any;
  }) {
    unsupported();
  }
  start(..._args: any[]): Promise<void> {
    return unsupported();
  }
  close(_options?: { force?: boolean }): void {}
}

export class EventDispatcher {
  constructor(..._args: any[]) {
    unsupported();
  }
  register(_handlers: Record<string, (event: any) => void | Promise<void>>): this {
    return this;
  }
}

export function registerApp(_options: {
  onQRCodeReady?: (info: any) => void;
  onStatusChange?: (info: any) => void;
  [key: string]: any;
}): Promise<any> {
  return unsupported();
}
