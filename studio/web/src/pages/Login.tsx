import { useState } from "react";
import { useNavigate } from "react-router-dom";
import { api } from "../api";
import { BrandPage, Button, Field, Input } from "../components/ui";

export default function Login() {
  const navigate = useNavigate();
  const [username, setUsername] = useState("");
  const [password, setPassword] = useState("");
  const [error, setError] = useState("");
  const [busy, setBusy] = useState(false);

  const submit = async (e: React.FormEvent) => {
    e.preventDefault();
    setBusy(true);
    setError("");
    try {
      await api.post("auth/login", { username, password });
      navigate("/", { replace: true });
    } catch (err) {
      setError(err instanceof Error ? err.message : "登录失败");
      setBusy(false);
    }
  };

  return (
    <BrandPage>
      <h1 className="text-xl m0">
        登录
      </h1>
      <form onSubmit={submit} className="stack">
        <Field label="用户名">
          <Input value={username} onChange={(e) => setUsername(e.target.value)} autoFocus />
        </Field>
        <Field label="密码">
          <Input
            type="password"
            value={password}
            onChange={(e) => setPassword(e.target.value)}
          />
        </Field>
        {error && <div className="text-error">{error}</div>}
        <Button variant="primary" busy={busy} className="btn-block">
          登录
        </Button>
      </form>
    </BrandPage>
  );
}
