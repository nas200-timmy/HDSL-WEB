import { useEffect, useState } from "react";
import { useNavigate } from "react-router-dom";
import { api } from "../../api";
import { Button, Card, Field, Input, useToast } from "../../components/ui";

// 账号与安全：本机账号（STANDALONE）或面板托管（MANAGED）。
export default function Account() {
  const toast = useToast();
  const navigate = useNavigate();
  const [me, setMe] = useState<{ authenticated: boolean; name: string | null; managed: boolean } | null>(null);
  const [oldPass, setOldPass] = useState("");
  const [newPass, setNewPass] = useState("");
  const [confirm, setConfirm] = useState("");
  const [busy, setBusy] = useState(false);

  useEffect(() => {
    api
      .get<{ authenticated: boolean; name: string | null; managed: boolean }>("auth/me")
      .then(setMe)
      .catch(() => setMe(null));
  }, []);

  const change = async () => {
    if (newPass !== confirm) {
      toast("error", "两次新密码不一致");
      return;
    }
    setBusy(true);
    try {
      await api.post("auth/password", { oldPassword: oldPass, newPassword: newPass });
      setOldPass("");
      setNewPass("");
      setConfirm("");
      toast("ok", "密码已修改，其它会话已退出");
    } catch (e) {
      toast("error", e instanceof Error ? e.message : "修改失败");
    } finally {
      setBusy(false);
    }
  };

  const logout = async () => {
    try {
      await api.post("auth/logout");
    } catch {
      /* 会话可能已失效 */
    }
    navigate("/login", { replace: true });
  };

  return (
    <div className="stack-lg">
      <Card title="当前账号">
        <div className="stack">
          <div className="row-between">
            <span className="dim text-sm">用户名</span>
            <span className="mono">{me?.name ?? "—"}</span>
          </div>
          <div className="row-between">
            <span className="dim text-sm">登录方式</span>
            <span>{me?.managed ? "面板托管（无需本机账号）" : "本机账号"}</span>
          </div>
        </div>
      </Card>

      {me?.managed ? (
        <Card
          title="账号由面板托管"
          desc="Studio 以 MANAGED 形态运行：登录门在面板侧（loopback + 启动令牌），本机没有账号体系，也就不存在本机密码与证书登录。"
        >
          <p className="dim text-sm m0">
            账号、会话、证书都由面板管理；要改这些去面板的「全局设置」。这里的「证书」页只报告
            Studio 进程看到的现状。
          </p>
        </Card>
      ) : (
        <>
          <Card title="修改密码" desc="至少 8 位。修改后其它浏览器上的会话会被踢掉。">
            <div className="stack">
              <Field label="当前密码">
                <Input type="password" value={oldPass} onChange={(e) => setOldPass(e.target.value)} />
              </Field>
              <Field label="新密码">
                <Input type="password" value={newPass} onChange={(e) => setNewPass(e.target.value)} />
              </Field>
              <Field label="再输一遍" error={confirm && newPass !== confirm ? "两次不一致" : null}>
                <Input type="password" value={confirm} onChange={(e) => setConfirm(e.target.value)} />
              </Field>
              <div>
                <Button
                  variant="primary"
                  busy={busy}
                  onClick={change}
                  disabled={!oldPass || newPass.length < 8}
                >
                  修改密码
                </Button>
              </div>
            </div>
          </Card>

          <Card title="会话">
            <div>
              <Button variant="danger" onClick={logout}>
                退出登录
              </Button>
            </div>
          </Card>
        </>
      )}
    </div>
  );
}
