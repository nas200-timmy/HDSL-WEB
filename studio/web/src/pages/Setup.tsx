import { useState } from "react";
import { useNavigate } from "react-router-dom";
import { api } from "../api";
import { BrandPage, Button, Field, Input } from "../components/ui";

export default function Setup() {
  const navigate = useNavigate();
  const [username, setUsername] = useState("");
  const [password, setPassword] = useState("");
  const [confirm, setConfirm] = useState("");
  const [error, setError] = useState("");
  const [busy, setBusy] = useState(false);

  const submit = async (e: React.FormEvent) => {
    e.preventDefault();
    if (password !== confirm) {
      setError("两次密码不一致");
      return;
    }
    setBusy(true);
    setError("");
    try {
      await api.post("auth/setup", { username, password });
      navigate("/welcome", { replace: true });
    } catch (err) {
      setError(err instanceof Error ? err.message : "初始化失败");
      setBusy(false);
    }
  };

  return (
    <BrandPage>
      <h1 className="text-xl m0">
        初始化
      </h1>
      <p className="dim text-sm m0">
        创建管理员账号。这是本机账号，只存在这个实例里。
      </p>
      <form onSubmit={submit} className="stack">
        <Field label="用户名">
          <Input value={username} onChange={(e) => setUsername(e.target.value)} autoFocus />
        </Field>
        <Field label="密码" hint="至少 8 位">
          <Input
            type="password"
            value={password}
            onChange={(e) => setPassword(e.target.value)}
          />
        </Field>
        <Field label="再输一遍" error={error || null}>
          <Input
            type="password"
            value={confirm}
            onChange={(e) => setConfirm(e.target.value)}
          />
        </Field>
        <Button variant="primary" busy={busy} className="btn-block">
          创建并进入
        </Button>
      </form>
    </BrandPage>
  );
}
