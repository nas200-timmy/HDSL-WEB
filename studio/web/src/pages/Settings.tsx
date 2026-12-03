import { NavLink, Outlet } from "react-router-dom";
import Icon, { IconName } from "../components/ui/Icon";

// 设置二级界面（照搬面板的信息架构：左子导航 + 内容区），风格仍是暗房。
const ITEMS: { to: string; label: string; icon: IconName }[] = [
  { to: "account", label: "账号与安全", icon: "user" },
  { to: "models", label: "模型管理", icon: "sliders" },
  { to: "mcp", label: "外部工具", icon: "layers" },
  { to: "usage", label: "用量", icon: "columns" },
  { to: "appearance", label: "外观", icon: "image" },
  { to: "agent", label: "Agent 权限", icon: "terminal" },
  { to: "tls", label: "证书", icon: "lock" },
  { to: "about", label: "关于", icon: "tag" },
];

export default function Settings() {
  return (
    <div className="settings-layout">
      <nav className="settings-nav">
        <div className="settings-nav-title">设置</div>
        {ITEMS.map((it) => (
          <NavLink
            key={it.to}
            to={it.to}
            className={({ isActive }) => `settings-item${isActive ? " is-active" : ""}`}
          >
            <Icon name={it.icon} />
            <span>{it.label}</span>
          </NavLink>
        ))}
      </nav>
      <div className="settings-content">
        <Outlet />
      </div>
    </div>
  );
}
