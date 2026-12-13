import "../polyfills";
import { createRoot } from "react-dom/client";
import { bindSystemThemeListener, initTheme } from "../theme";
import PiApp from "./PiApp";
import "../styles/monet.css";
import "../styles/chat.css";
import "./pi.css";

initTheme();
bindSystemThemeListener();

const root = document.getElementById("root");
if (!root) throw new Error("找不到 #root 挂载点");

// No StrictMode: its double-invoked effects would open two SSE streams and
// two bootstrap requests per mount, which is exactly the noise this page is
// meant to remove.
createRoot(root).render(<PiApp />);
