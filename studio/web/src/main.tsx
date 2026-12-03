import React from "react";
import { createRoot } from "react-dom/client";
import { createHashRouter, RouterProvider } from "react-router-dom";
import App from "./App";
import ErrorBoundary from "./components/ErrorBoundary";
import { ToastProvider } from "./components/ui";
import Login from "./pages/Login";
import Setup from "./pages/Setup";
import Welcome from "./pages/Welcome";
import Create from "./pages/Create";
import Assets from "./pages/Assets";
import Styles from "./pages/Styles";
import Queue from "./pages/Queue";
import Settings from "./pages/Settings";
import SettingsAccount from "./pages/settings/Account";
import SettingsModels from "./pages/settings/Models";
import SettingsMcp from "./pages/settings/Mcp";
import SettingsUsage from "./pages/settings/Usage";
import SettingsTls from "./pages/settings/Tls";
import SettingsAppearance from "./pages/settings/Appearance";
import SettingsAgent from "./pages/settings/Agent";
import SettingsAbout from "./pages/settings/About";
import "./theme.css";
import "./styles/base.css";
import "./styles/ui.css";
import "./styles/chat.css";

// Hash routing: the address bar never leaves the mount root, so the app works
// under any base path without knowing what it is (docs/studio.md §1.1).
const router = createHashRouter([
  { path: "/login", element: <Login /> },
  { path: "/setup", element: <Setup /> },
  { path: "/welcome", element: <Welcome /> },
  {
    path: "/",
    element: <App />,
    children: [
      { index: true, element: <Create /> },
      { path: "assets", element: <Assets /> },
      { path: "styles", element: <Styles /> },
      { path: "queue", element: <Queue /> },
      {
        path: "settings",
        element: <Settings />,
        children: [
          { index: true, element: <SettingsAccount /> },
          { path: "account", element: <SettingsAccount /> },
          { path: "models", element: <SettingsModels /> },
          { path: "mcp", element: <SettingsMcp /> },
          { path: "usage", element: <SettingsUsage /> },
          { path: "appearance", element: <SettingsAppearance /> },
          { path: "agent", element: <SettingsAgent /> },
          { path: "tls", element: <SettingsTls /> },
          { path: "about", element: <SettingsAbout /> },
        ],
      },
    ],
  },
]);

createRoot(document.getElementById("root")!).render(
  <React.StrictMode>
    <ErrorBoundary>
      <ToastProvider>
        <RouterProvider router={router} />
      </ToastProvider>
    </ErrorBoundary>
  </React.StrictMode>
);
