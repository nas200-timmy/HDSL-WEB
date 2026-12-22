import { StrictMode } from "react";
import { createRoot } from "react-dom/client";
import { BrowserRouter } from "react-router-dom";
import App from "./App";
import { MusicBar, MusicProvider } from "./music";
import { installRipple } from "./components/Ripple";
import { bindSystemThemeListener, initRescueTheme, initTheme } from "./theme";
import { basePath } from "./base";
import "./styles/monet.css";
import "./styles/base.css";
import "./styles/components.css";
import "./styles/layout.css";
import "./styles/transcode.css";
import "./styles/chat.css";
import "./styles/studio.css";
import "./styles/media.css";
import "./styles/mobile.css";
import "katex/dist/katex.min.css";

// Monet 主题：启动时用种子 #5C6BC0 生成亮/暗两套 --monet-* 变量（FIDELITY · Spec 2025）
initTheme();
// 应急 Agent 页面使用独立种子色（.rescue-theme），不随整站种子变化
initRescueTheme();
bindSystemThemeListener();
installRipple();

const rootEl = document.getElementById("root");
if (!rootEl) throw new Error("找不到 #root 挂载点");

createRoot(rootEl).render(
  <StrictMode>
    <MusicProvider>
      <BrowserRouter basename={basePath() || undefined}>
        <App />
        <MusicBar />
      </BrowserRouter>
    </MusicProvider>
  </StrictMode>,
);
