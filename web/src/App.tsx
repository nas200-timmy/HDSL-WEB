// Router + shell. The basename comes from window.__HDSL_BASE__ so one build
// serves both the root mount and a path-stripping reverse proxy.

import React from "react";
import {
  BrowserRouter, Navigate, Route, Routes, useLocation,
} from "react-router-dom";
import { routerBasename } from "./lib/base";
import { SessionProvider, useSession } from "./state/session";
import { GatewayProvider } from "./state/gateway";
import { DeveloperProvider } from "./state/developer";
import { ToastProvider } from "./state/toast";
import { Layout } from "./components/Layout";
import { LoginPage } from "./pages/LoginPage";
import { HomePage } from "./pages/HomePage";
import { InstancesPage } from "./pages/InstancesPage";
import { InstanceDetailPage } from "./pages/InstanceDetailPage";
import { BrandsPage } from "./pages/BrandsPage";
import { ChatPage } from "./pages/ChatPage";
import { TasksPage } from "./pages/TasksPage";
import { AccountsPage } from "./pages/AccountsPage";
import { DownloadsPage } from "./pages/DownloadsPage";
import { RuntimePage } from "./pages/RuntimePage";
import { NodePage } from "./pages/NodePage";
import { SettingsPage } from "./pages/SettingsPage";
import { DoctorPage } from "./pages/DoctorPage";
import { TranscodePage } from "./pages/TranscodePage";
import { PacksPage } from "./pages/PacksPage";
import { ExportsPage } from "./pages/ExportsPage";

function Gate() {
  const { username, loading, setupRequired } = useSession();
  const location = useLocation();
  if (loading) {
    return (
      <div className="boot-screen">
        <span className="spinner" aria-hidden="true" />
        <p>正在连接面板…</p>
      </div>
    );
  }
  if (!username || setupRequired) {
    if (location.pathname !== "/login") {
      return <Navigate to="/login" replace state={{ from: location.pathname }} />;
    }
    return (
      <Routes>
        <Route path="/login" element={<LoginPage />} />
        <Route path="*" element={<LoginPage />} />
      </Routes>
    );
  }
  return (
    <Layout>
      <Routes>
        <Route path="/" element={<HomePage />} />
        <Route path="/instances" element={<InstancesPage />} />
        <Route path="/instances/:id" element={<InstanceDetailPage />} />
        <Route path="/brands" element={<BrandsPage />} />
        <Route path="/brands/:brand" element={<BrandsPage />} />
        <Route path="/chat" element={<ChatPage />} />
        <Route path="/tasks" element={<TasksPage />} />
        <Route path="/accounts" element={<AccountsPage />} />
        <Route path="/downloads" element={<DownloadsPage />} />
        <Route path="/runtime" element={<RuntimePage />} />
        <Route path="/node" element={<NodePage />} />
        <Route path="/doctor" element={<DoctorPage />} />
        <Route path="/transcode" element={<TranscodePage />} />
        <Route path="/packs" element={<PacksPage />} />
        <Route path="/exports" element={<ExportsPage />} />
        <Route path="/settings" element={<SettingsPage />} />
        <Route path="/settings/:tab" element={<SettingsPage />} />
        <Route path="/login" element={<Navigate to="/" replace />} />
        <Route path="*" element={<NotFound />} />
      </Routes>
    </Layout>
  );
}

function NotFound() {
  return (
    <div className="page">
      <h1>页面不存在</h1>
      <p className="hint">这个地址没有对应的页面。</p>
    </div>
  );
}

export function App() {
  return (
    <BrowserRouter basename={routerBasename()}>
      <ToastProvider>
        <SessionProvider>
          <GatewayProvider>
            <DeveloperProvider>
              <Gate />
            </DeveloperProvider>
          </GatewayProvider>
        </SessionProvider>
      </ToastProvider>
    </BrowserRouter>
  );
}
