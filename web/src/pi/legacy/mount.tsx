import { createRoot } from "react-dom/client";
import PiApp from "./PiApp";
import "../../styles/monet.css";
import "../../styles/chat.css";
import "./pi.css";

export function mountLegacy(root: HTMLElement): void {
  createRoot(root).render(<PiApp />);
}
