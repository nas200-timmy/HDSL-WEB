// ---------------------------------------------------------------------------
// Login and first-run setup. The password travels as a plain JSON string —
// the backend accepts it (PasswordCrypto.decode) and the panel expects HTTPS;
// the X25519 envelope is an optional hardening left to a later pass.
// ---------------------------------------------------------------------------

import { useState, type FormEvent } from "react";
import { api, ApiError } from "../api";
import { useStore } from "../store";

export default function LoginPage() {
  const store = useStore();
  const [username, setUsername] = useState("");
  const [password, setPassword] = useState("");
  const [confirm, setConfirm] = useState("");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const setup = store.setupRequired;

  const submit = async (event: FormEvent) => {
    event.preventDefault();
    setError(null);
    setBusy(true);
    try {
      if (setup) {
        if (password !== confirm) {
          setError("两次输入的密码不一致");
          return;
        }
        await api("/api/auth/setup", { body: { username, password } });
        await store.refreshAuth();
        return;
      }
      await api("/api/auth/login", { body: { username, password } });
      await store.refreshAuth();
    } catch (err) {
      if (err instanceof ApiError && err.status === 429) {
        setError("失败次数过多，请稍后再试");
      } else {
        setError(err instanceof Error ? err.message : String(err));
      }
    } finally {
      setBusy(false);
    }
  };

  return (
    <div className="login-page">
      <form className="login-card" onSubmit={submit}>
        <div className="login-title">{setup ? "初始化 HDSL-web" : "登录 HDSL-web"}</div>
        {setup && <div className="hint info">首次启动：创建面板管理员账户。</div>}
        <input
          className="input"
          placeholder="用户名"
          value={username}
          onChange={(event) => setUsername(event.target.value)}
          autoComplete="username"
          autoFocus
        />
        <input
          className="input"
          type="password"
          placeholder="密码"
          value={password}
          onChange={(event) => setPassword(event.target.value)}
          autoComplete={setup ? "new-password" : "current-password"}
        />
        {setup && (
          <input
            className="input"
            type="password"
            placeholder="确认密码"
            value={confirm}
            onChange={(event) => setConfirm(event.target.value)}
            autoComplete="new-password"
          />
        )}
        {error && <div className="form-error">{error}</div>}
        <button className="btn-raised" style={{ width: "100%" }} disabled={busy || !username || !password}>
          {busy ? "请稍候…" : setup ? "创建账户" : "登录"}
        </button>
      </form>
    </div>
  );
}
