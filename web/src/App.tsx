import { lazy, Suspense } from "react";
import { BrowserRouter, Navigate, Route, Routes } from "react-router-dom";
import { routerBasename } from "./lib/base";
import { SessionProvider, useSession } from "./state/session";
import { ToastProvider } from "./state/toast";
import { DeveloperProvider } from "./state/developer";
import { EventProvider } from "./state/events";
import { CurrentInstanceProvider } from "./state/current";
import { Layout } from "./components/Layout";
import { LoginPage } from "./pages/LoginPage";
import { OverviewPage } from "./pages/OverviewPage";
import { InstancesPage } from "./pages/InstancesPage";

// The heavy pages (xterm, markdown, charts) are split out of the first load.
const InstanceDetailPage = lazy(() => import("./pages/InstanceDetailPage").then((m) => ({ default: m.InstanceDetailPage })));
const BrandsPage = lazy(() => import("./pages/BrandsPage").then((m) => ({ default: m.BrandsPage })));
const ChatPage = lazy(() => import("./pages/ChatPage").then((m) => ({ default: m.ChatPage })));
const AccountsPage = lazy(() => import("./pages/AccountsPage").then((m) => ({ default: m.AccountsPage })));
const SystemPage = lazy(() => import("./pages/SystemPage").then((m) => ({ default: m.SystemPage })));
const TasksPage = lazy(() => import("./pages/TasksPage").then((m) => ({ default: m.TasksPage })));
const SettingsPage = lazy(() => import("./pages/SettingsPage").then((m) => ({ default: m.SettingsPage })));
const DoctorPage = lazy(() => import("./pages/DoctorPage").then((m) => ({ default: m.DoctorPage })));
const DownloadsPage = lazy(() => import("./pages/DownloadsPage").then((m) => ({ default: m.DownloadsPage })));

function Shell() {
  const { ready, setupRequired, username } = useSession();

  if (!ready) {
    return (
      <div className="boot-splash">
        <div className="boot-mark">H</div>
        <p>正在读取面板状态…</p>
      </div>
    );
  }
  if (setupRequired || !username) return <LoginPage />;

  return (
    <CurrentInstanceProvider>
      <Layout>
        <Suspense fallback={<div className="loading-block"><span className="spinner" /><span>载入页面…</span></div>}>
          <Routes>
            <Route path="/" element={<OverviewPage />} />
            <Route path="/instances" element={<InstancesPage />} />
            <Route path="/instances/:id" element={<InstanceDetailPage />} />
            <Route path="/downloads" element={<DownloadsPage />} />
            <Route path="/brands" element={<BrandsPage />} />
            <Route path="/brands/:brand" element={<BrandsPage />} />
            <Route path="/chat" element={<ChatPage />} />
            <Route path="/chat/:sessionId" element={<ChatPage />} />
            <Route path="/accounts" element={<AccountsPage />} />
            <Route path="/system" element={<SystemPage />} />
            <Route path="/tasks" element={<TasksPage />} />
            <Route path="/settings" element={<SettingsPage />} />
            <Route path="/doctor" element={<DoctorPage />} />
            <Route path="*" element={<Navigate to="/" replace />} />
          </Routes>
        </Suspense>
      </Layout>
    </CurrentInstanceProvider>
  );
}

export default function App() {
  return (
    <BrowserRouter basename={routerBasename()}>
      <SessionProvider>
        <ToastProvider>
          <DeveloperProvider>
            <EventProvider>
              <Shell />
            </EventProvider>
          </DeveloperProvider>
        </ToastProvider>
      </SessionProvider>
    </BrowserRouter>
  );
}
