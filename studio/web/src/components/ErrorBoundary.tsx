import React from "react";
import { Button } from "./ui";

// 渲染崩溃的最后防线：显示可读错误，不甩一串压缩后的乱码给用户。
export default class ErrorBoundary extends React.Component<
  { children: React.ReactNode },
  { error: Error | null }
> {
  state = { error: null as Error | null };

  static getDerivedStateFromError(error: Error) {
    return { error };
  }

  render() {
    if (!this.state.error) return this.props.children;
    return (
      <div className="page stack measure">
        <h2 className="section-title">界面出错了</h2>
        <p className="dim text-sm">把这段信息发给维护者：</p>
        <pre
          className="mono text-xs error-pre"
        >
          {String(this.state.error.stack ?? this.state.error)}
        </pre>
        <div>
          <Button
            onClick={() => {
              this.setState({ error: null });
              window.location.hash = "#/";
              window.location.reload();
            }}
          >
            回到首页
          </Button>
        </div>
      </div>
    );
  }
}
