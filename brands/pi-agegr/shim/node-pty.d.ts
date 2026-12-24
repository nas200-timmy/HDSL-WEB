declare module "node-pty" {
  export interface IPty {
    pid: number;
    cols: number;
    rows: number;
    onData(listener: (data: string) => void): { dispose(): void };
    onExit(listener: (e: { exitCode: number; signal?: number }) => void): { dispose(): void };
    write(data: string): void;
    resize(cols: number, rows: number): void;
    kill(signal?: string): void;
  }
  export function spawn(file: string, args: string[] | string, options?: Record<string, unknown>): IPty;
}
