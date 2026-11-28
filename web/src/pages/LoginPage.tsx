// Login, and the first-run setup that creates the admin account. The
// password travels in the v1 envelope (lib/crypto → PasswordCrypto).

import React, { useState } from "react";
import { useNavigate } from "react-router-dom";
import { useSession } from "../state/session";
import { useHealth } from "../components/Layout";

export function LoginPage() {
  const { login, setup, setupRequired } = useSession();
  const navigate = useNavigate();
  const health = useHealth();

  const [username, setUsername] = useState(setupRequired ? "admin" : "");
  const [password, setPassword] = useState("");
  const [confirm, setConfirm] = useState("");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);

  const submit = async (event: React.FormEvent) => {
    event.preventDefault();
    setError(null);
    if (setupRequired && password !== confirm) {
      setError("两次输入的密码不一致");
      return;
    }
    setBusy(true);
    try {
      if (setupRequired) {
        await setup(username.trim(), password);
      } else {
        await login(username.trim(), password);
      }
      navigate("/", { replace: true });
    } catch (e) {
      setError(e instanceof Error ? e.message : String(e));
      setBusy(false);
    }
  };

  return (
    <div className="login-screen">
      <div className="login-card">
        <div className="login-title">
          <span className="nav-logo" aria-hidden="true">◈</span>
          <h1>HDSL-web</h1>
        </div>
        <p className="login-sub">
          {setupRequired
            ? "首次启动 —— 创建管理员账号"
            : "登录面板"}
          {health && !setupRequired ? ` · v${health.version}` : ""}
        </p>
        <form onSubmit={submit}>
          <label className="field">
            <span className="field-label">用户名</span>
            <input
              className="input"
              value={username}
              onChange={(e) => setUsername(e.target.value)}
              autoComplete="username"
              autoFocus
              required
              maxLength={32}
            />
            {setupRequired && (
              <span className="field-hint">1–32 个字符，不能含空白。</span>
            )}
          </label>
          <label className="field">
            <span className="field-label">密码</span>
            <input
              className="input"
              type="password"
              value={password}
              onChange={(e) => setPassword(e.target.value)}
              autoComplete={setupRequired ? "new-password" : "current-password"}
              required
            />
            {setupRequired && <span className="field-hint">至少 8 个字符。</span>}
          </label>
          {setupRequired && (
            <label className="field">
              <span className="field-label">确认密码</span>
              <input
                className="input"
                type="password"
                value={confirm}
                onChange={(e) => setConfirm(e.target.value)}
                autoComplete="new-password"
                required
              />
            </label>
          )}
          {error && <p className="error-note">{error}</p>}
          <div className="modal-actions">
            <button className="btn btn-primary" type="submit" disabled={busy || !username || !password}>
              {busy ? "请稍候…" : setupRequired ? "创建并登录" : "登录"}
            </button>
          </div>
        </form>
        {!setupRequired && (
          <p className="hint" style={{ marginTop: 14 }}>
            无脚本环境：<a href="plain" onClick={(e) => { e.preventDefault(); window.location.href = "plain"; }}>进入纯文本版</a>
            （登录连续失败会被暂时锁定）。
          </p>
        )}
      </div>
    </div>
  );
}
