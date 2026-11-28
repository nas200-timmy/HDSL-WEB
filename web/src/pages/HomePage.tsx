// ---------------------------------------------------------------------------
// Home page: wallpaper, the launch pane, and a compact status overview.
// ---------------------------------------------------------------------------

import LaunchPane from "../components/LaunchPane";
import { Hint } from "../ui";
import { useStore } from "../store";

export default function HomePage() {
  const store = useStore();
  return (
    <div className="page-body" style={{ height: "100%" }}>
      {store.guardMessage && <Hint kind="warning">{store.guardMessage}——到「设置 → 开发者模式」输入开发者密码。</Hint>}
      <LaunchPane />
    </div>
  );
}
