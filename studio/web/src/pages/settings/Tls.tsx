import { useEffect, useRef, useState } from "react";
import { api } from "../../api";
import { Button, Card, Dialog, Empty, Field, Input, Table, Td, Textarea, useToast } from "../../components/ui";

interface TlsInfo {
  mode: string;
  enabled: boolean;
  selfSigned?: boolean;
  subject?: string;
  issuer?: string;
  notBefore?: string;
  notAfter?: string;
  daysLeft?: number;
  san?: string[];
  sha256?: string;
  keyStore?: string;
  restartRequired?: boolean;
}

interface CertEntry {
  id: string;
  subject: string;
  issuer: string;
  notAfter: string;
  daysLeft: number;
  sha256: string;
  active: boolean;
}

// 证书：状态概览（面板同款字段）、手动上传（PEM / keystore）、证书库切换。
// ACME / DNS 凭证由面板负责（面板终止 TLS），独立部署先用自签名或手动上传。
export default function Tls() {
  const toast = useToast();
  const [info, setInfo] = useState<TlsInfo | null>(null);
  const [certs, setCerts] = useState<CertEntry[]>([]);
  const [tab, setTab] = useState<"pem" | "keystore">("pem");
  const [certPem, setCertPem] = useState("");
  const [keyPem, setKeyPem] = useState("");
  const [storePass, setStorePass] = useState("");
  const [confirmRegen, setConfirmRegen] = useState(false);
  const [busy, setBusy] = useState(false);
  const fileInput = useRef<HTMLInputElement>(null);

  const load = () => {
    api.get<TlsInfo>("settings/tls").then(setInfo).catch(() => setInfo(null));
    api
      .get<{ certs: CertEntry[] }>("settings/tls/certs")
      .then((r) => setCerts(r.certs))
      .catch(() => setCerts([]));
  };
  useEffect(() => {
    void load();
  }, []);

  const uploadPem = async () => {
    setBusy(true);
    try {
      const r = await api.post<TlsInfo>("settings/tls/upload", { certPem, keyPem });
      setInfo(r);
      setCertPem("");
      setKeyPem("");
      load();
      toast("ok", "证书已替换，重启实例后生效");
    } catch (e) {
      toast("error", e instanceof Error ? e.message : "上传失败");
    } finally {
      setBusy(false);
    }
  };

  const uploadKeystore = async (file: File) => {
    setBusy(true);
    try {
      const form = new FormData();
      form.append("file", file);
      if (storePass) form.append("password", storePass);
      const res = await fetch("api/settings/tls/upload-keystore", {
        method: "POST",
        body: form,
        credentials: "same-origin",
      });
      const data = (await res.json()) as TlsInfo & { message?: string };
      if (!res.ok) throw new Error(data.message ?? "上传失败");
      setInfo(data);
      setStorePass("");
      load();
      toast("ok", "keystore 已替换，重启实例后生效");
    } catch (e) {
      toast("error", e instanceof Error ? e.message : "上传失败");
    } finally {
      setBusy(false);
    }
  };

  const activate = async (id: string) => {
    setBusy(true);
    try {
      await api.post("settings/tls/certs/activate", { id });
      load();
      toast("ok", "已切换证书，重启实例后生效");
    } catch (e) {
      toast("error", e instanceof Error ? e.message : "切换失败");
    } finally {
      setBusy(false);
    }
  };

  const remove = async (id: string) => {
    setBusy(true);
    try {
      await api.post("settings/tls/certs/delete", { id });
      load();
      toast("info", "证书已删除");
    } catch (e) {
      toast("error", e instanceof Error ? e.message : "删除失败");
    } finally {
      setBusy(false);
    }
  };

  const regenerate = async () => {
    setConfirmRegen(false);
    setBusy(true);
    try {
      const r = await api.post<TlsInfo>("settings/tls/regenerate");
      setInfo(r);
      load();
      toast("ok", "已重新生成自签名证书，重启实例后生效");
    } catch (e) {
      toast("error", e instanceof Error ? e.message : "生成失败");
    } finally {
      setBusy(false);
    }
  };

  if (!info) return null;

  return (
    <div className="stack-lg">
      {!info.enabled ? (
        <Card
          title="证书状态"
          desc={
            info.mode === "MANAGED"
              ? "Studio 由面板托管：TLS 在面板侧终止，本机没有自己的证书。"
              : "本次启动没有开启 TLS（--tls）：浏览器与 Studio 之间是明文 HTTP，只建议在本机回环或 SSH 隧道下使用。"
          }
        >
          <p className="dim text-sm m0">
            {info.mode === "MANAGED"
              ? "证书/DNS/ACME 都在面板的「全局设置 → HTTPS」管理；面板反代到 Studio 走本机回环。"
              : "重新以 --tls 启动会首启生成自签名证书，控制台会打印 SHA-256 指纹。"}
          </p>
        </Card>
      ) : (
        <Card title="证书状态" desc={info.selfSigned ? "自签名证书：浏览器会警告一次，核对指纹后再信任。" : "自定义证书。"}>
          <div className="stack">
            <Row label="主体" value={info.subject} mono wrap />
            <Row label="签发者" value={info.issuer} mono wrap />
            <Row label="SAN" value={(info.san ?? []).join("、") || "—"} mono wrap />
            <Row
              label="到期"
              value={`${info.notAfter ?? "—"}${info.daysLeft != null ? `（剩 ${info.daysLeft} 天）` : ""}`}
              mono
            />
            {info.daysLeft != null && info.daysLeft <= 30 && (
              <span className="text-warn text-xs">证书将在 {info.daysLeft} 天内到期，请尽快更换。</span>
            )}
            <Row label="SHA-256" value={info.sha256} mono wrap />
            <Row label="keystore" value={info.keyStore} mono wrap />
          </div>
        </Card>
      )}

      {info.enabled && (
        <>
          <Card
            title="手动上传"
            desc="PEM（证书链 + PKCS#8/RSA/EC 私钥）或 keystore（.p12/.pfx/.jks）。重启实例后生效。"
          >
            <div className="stack">
              <div className="row">
                <Button size="sm" variant={tab === "pem" ? "primary" : "default"} onClick={() => setTab("pem")}>
                  PEM 证书 + 私钥
                </Button>
                <Button
                  size="sm"
                  variant={tab === "keystore" ? "primary" : "default"}
                  onClick={() => setTab("keystore")}
                >
                  密钥库（.p12/.pfx/.jks）
                </Button>
              </div>
              {tab === "pem" ? (
                <>
                  <Field label="证书 PEM">
                    <Textarea
                      rows={5}
                      placeholder="-----BEGIN CERTIFICATE-----"
                      value={certPem}
                      onChange={(e) => setCertPem(e.target.value)}
                    />
                  </Field>
                  <Field label="私钥 PEM" hint="只进不出">
                    <Textarea
                      rows={5}
                      placeholder="-----BEGIN PRIVATE KEY-----"
                      value={keyPem}
                      onChange={(e) => setKeyPem(e.target.value)}
                    />
                  </Field>
                  <div>
                    <Button
                      variant="primary"
                      busy={busy}
                      onClick={uploadPem}
                      disabled={!certPem.trim() || !keyPem.trim()}
                    >
                      上传并应用
                    </Button>
                  </div>
                </>
              ) : (
                <>
                  <div className="row">
                    <input
                      ref={fileInput}
                      type="file"
                      accept=".p12,.pfx,.jks"
                      className="hidden"
                      onChange={(e) => {
                        const f = e.target.files?.[0];
                        if (f) void uploadKeystore(f);
                        e.currentTarget.value = "";
                      }}
                    />
                    <Button size="sm" onClick={() => fileInput.current?.click()}>
                      选择 keystore 文件
                    </Button>
                    <Field label="密钥库密码" hint="没有就留空">
                      <Input
                        type="password"
                        value={storePass}
                        onChange={(e) => setStorePass(e.target.value)}
                        className="w-120"
                      />
                    </Field>
                  </div>
                  <span className="dim text-xs">
                    上传时会用这里的密码打开密钥库，再以本实例的 keystore 密码重新封装。
                  </span>
                </>
              )}
            </div>
          </Card>

          <Card title="证书库" desc="上传过的证书都会归档在这里，可切换或删除（当前使用中的不能删）。">
            {certs.length === 0 ? (
              <Empty>还没有归档的证书。</Empty>
            ) : (
              <Table>
                <thead>
                  <tr>
                    <Td>证书</Td>
                    <Td>到期</Td>
                    <Td>状态</Td>
                    <Td></Td>
                  </tr>
                </thead>
                <tbody>
                  {certs.map((c) => (
                    <tr key={c.id}>
                      <Td className="mono text-xs" style={{ wordBreak: "break-all" }}>
                        {c.subject}
                        <span className="dim"> · {c.id}</span>
                      </Td>
                      <Td className="mono text-xs">
                        {c.notAfter.slice(0, 10)}（剩 {c.daysLeft} 天）
                      </Td>
                      <Td className="text-xs">
                        {c.active ? <span className="text-ok">使用中</span> : "备用"}
                      </Td>
                      <Td align="right">
                        {!c.active && (
                          <>
                            <Button size="sm" busy={busy} onClick={() => activate(c.id)} style={{ marginRight: 6 }}>
                              启用
                            </Button>
                            <Button size="sm" variant="danger" busy={busy} onClick={() => remove(c.id)}>
                              删除
                            </Button>
                          </>
                        )}
                      </Td>
                    </tr>
                  ))}
                </tbody>
              </Table>
            )}
          </Card>

          <Card title="重新生成" desc="丢弃当前证书，生成新的自签名证书（CN=HDSL Studio）。重启实例后生效。">
            <div>
              <Button variant="danger" busy={busy} onClick={() => setConfirmRegen(true)}>
                重新生成自签名证书
              </Button>
            </div>
          </Card>
        </>
      )}

      {confirmRegen && (
        <Dialog
          title="重新生成证书？"
          onClose={() => setConfirmRegen(false)}
          actions={
            <>
              <Button variant="ghost" onClick={() => setConfirmRegen(false)}>
                取消
              </Button>
              <Button variant="danger" onClick={regenerate}>
                重新生成
              </Button>
            </>
          }
        >
          <p className="dim text-sm m0">旧证书会被覆盖，已信任旧指纹的浏览器需要重新核对。重启实例后生效。</p>
        </Dialog>
      )}
    </div>
  );
}

function Row({
  label,
  value,
  mono,
  wrap,
}: {
  label: string;
  value?: string;
  mono?: boolean;
  wrap?: boolean;
}) {
  return (
    <div className="row-between" style={wrap ? { alignItems: "flex-start" } : undefined}>
      <span className="dim text-sm">{label}</span>
      <span
        className={`${mono ? "mono " : ""}text-xs`}
        style={wrap ? { wordBreak: "break-all", textAlign: "right" } : undefined}
      >
        {value ?? "—"}
      </span>
    </div>
  );
}
