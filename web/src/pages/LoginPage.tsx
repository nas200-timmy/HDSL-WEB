import { useState } from "react";
import { useSession } from "../state/session";
import { ApiError } from "../lib/http";
import { Button, Field } from "../components/ui";
import { Icon } from "../components/Icon";

export function LoginPage() {
  const { setupRequired, login, setup, healthVersion } = useSession();
  const [username, setUsername] = useState("");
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
    if (password.length < 6) {
      setError("密码至少 6 位");
      return;
    }
    setBusy(true);
    try {
      if (setupRequired) await setup(username.trim(), password);
      else await login(username.trim(), password);
    } catch (e) {
      if (e instanceof ApiError && e.status === 429) {
        setError("尝试次数过多，请稍后再试");
      } else {
        setError(e instanceof Error ? e.message : String(e));
      }
    } finally {
      setBusy(false);
    }
  };

  return (
    <div className="login-page">
      <div className="login-visual" aria-hidden="true">
        <div className="orb orb-a" />
        <div className="orb orb-b" />
        <div className="grid-glow" />
        <div className="login-statement">
          <div className="login-logo">H</div>
          <h1>一个面板，<br />管理所有 agent 实例。</h1>
          <p>dsh、Kimi Code、OpenCode、Claude Web……同一个域名、端口与证书。启动、终端、日志、会话，都在这里。</p>
          <div className="login-features">
            <span><Icon name="terminal" size={15} /> 原地终端</span>
            <span><Icon name="shield" size={15} /> 双层门禁</span>
            <span><Icon name="activity" size={15} /> 实时状态</span>
          </div>
        </div>
      </div>

      <div className="login-panel">
        <form className="login-card" onSubmit={submit}>
          <div className="login-head">
            <span className="brand-mark">H</span>
            <div>
              <h2>{setupRequired ? "初始化 HDSL-web" : "登录 HDSL-web"}</h2>
              <p>{setupRequired ? "创建第一个管理员账户" : "使用面板账户继续"}</p>
            </div>
          </div>

          <Field label="用户名">
            <input
              className="input"
              autoComplete="username"
              autoFocus
              value={username}
              onChange={(event) => setUsername(event.target.value)}
              placeholder="admin"
            />
          </Field>
          <Field label="密码">
            <input
              className="input"
              type="password"
              autoComplete={setupRequired ? "new-password" : "current-password"}
              value={password}
              onChange={(event) => setPassword(event.target.value)}
              placeholder="至少 6 位"
            />
          </Field>
          {setupRequired && (
            <Field label="确认密码">
              <input
                className="input"
                type="password"
                autoComplete="new-password"
                value={confirm}
                onChange={(event) => setConfirm(event.target.value)}
                placeholder="再输入一次"
              />
            </Field>
          )}
          {error && <div className="note note-error"><Icon name="error" size={16} /><span>{error}</span></div>}

          <Button variant="primary" size="lg" type="submit" loading={busy} className="login-submit">
            {setupRequired ? "创建并进入" : "登录"}
          </Button>

          <div className="login-foot">
            <span>密码在传输前用 X25519 信封加密</span>
            {healthVersion && <span className="mono">v{healthVersion}</span>}
          </div>
        </form>
      </div>
    </div>
  );
}
