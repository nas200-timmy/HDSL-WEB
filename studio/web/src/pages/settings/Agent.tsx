import { useEffect, useState } from "react";
import { api } from "../../api";
import { Button, Card, Empty, Field, Input, Table, Td, Textarea, useToast } from "../../components/ui";

interface Policy {
  shellMode: string;
  allowlist: string;
  timeoutSeconds: string;
  disabledTools: string;
  approvalMode: string;
  shellRuntime?: string;
}

interface ToolInfo {
  name: string;
  description: string;
  costsMoney: boolean;
  enabled: boolean;
}

interface AuditEntry {
  action: string;
  subject: string;
  detail: string;
  createdAt: number;
}

// Agent 权限：shell 的开关/白名单/超时，以及最近的审计。
export default function Agent() {
  const toast = useToast();
  const [policy, setPolicy] = useState<Policy | null>(null);
  const [mode, setMode] = useState("off");
  const [allowlist, setAllowlist] = useState("");
  const [timeoutSeconds, setTimeoutSeconds] = useState("20");
  const [approvalMode, setApprovalMode] = useState("sensitive");
  const [audit, setAudit] = useState<AuditEntry[]>([]);
  const [tools, setTools] = useState<ToolInfo[]>([]);
  const [disabled, setDisabled] = useState<Set<string>>(new Set());
  const [busy, setBusy] = useState(false);

  const loadAudit = () =>
    api
      .get<{ entries: AuditEntry[] }>("agent/audit?limit=50")
      .then((r) => setAudit(r.entries))
      .catch(() => {});

  useEffect(() => {
    api
      .get<Policy>("agent/policy")
      .then((p) => {
        setPolicy(p);
        setMode(p.shellMode);
        setAllowlist(p.allowlist);
        setTimeoutSeconds(p.timeoutSeconds);
        setApprovalMode(p.approvalMode ?? "sensitive");
        setDisabled(
          new Set(
            (p.disabledTools ?? "")
              .split(",")
              .map((x) => x.trim())
              .filter(Boolean)
          )
        );
      })
      .catch(() => {});
    api
      .get<{ tools: ToolInfo[] }>("agent/tools")
      .then((r) => setTools(r.tools))
      .catch(() => {});
    void loadAudit();
  }, []);

  const save = async () => {
    setBusy(true);
    try {
      await api.post("agent/policy", {
        shellMode: mode,
        allowlist,
        timeoutSeconds: Number(timeoutSeconds) || 20,
        disabledTools: [...disabled],
        approvalMode,
      });
      toast("ok", "Agent 权限已保存");
    } catch (e) {
      toast("error", e instanceof Error ? e.message : "保存失败");
    } finally {
      setBusy(false);
    }
  };

  if (!policy) return null;

  return (
    <div className="stack-lg">
      <Card
        title="shell 执行"
        desc="agent 的 shell_exec 工具。默认关闭；命令在实例工作目录里执行，环境变量只给 PATH/HOME/LANG，每次执行都落审计。"
      >
        <div className="stack">
          <span className="dim text-xs">
            执行环境：<span className="mono">{policy.shellRuntime ?? "未知"}</span>
            （Windows 依次探测 pwsh → powershell → cmd；Linux/macOS 用 sh；
            命令可调用的工具取决于该环境 PATH 里有什么）
          </span>
          <div className="row">
            <Button variant={mode === "off" ? "primary" : "default"} onClick={() => setMode("off")}>
              关闭
            </Button>
            <Button
              variant={mode === "allowlist" ? "primary" : "default"}
              onClick={() => setMode("allowlist")}
            >
              白名单
            </Button>
            <Button variant={mode === "all" ? "primary" : "default"} onClick={() => setMode("all")}>
              全部放行
            </Button>
            <span className="spacer" />
            <span className="dim text-xs">
              {mode === "off"
                ? "agent 调用 shell 会被拒绝"
                : mode === "allowlist"
                  ? "只有以白名单前缀开头的命令能执行"
                  : "所有命令都能执行（谨慎）"}
            </span>
          </div>
          {mode === "allowlist" && (
            <Field label="命令前缀白名单" hint="一行一个，按前缀匹配">
              <Textarea
                rows={4}
                placeholder={"ls\ngit\nffmpeg"}
                value={allowlist}
                onChange={(e) => setAllowlist(e.target.value)}
              />
            </Field>
          )}
          <div className="row">
            <Field label="超时（秒）" hint="1–120" className="field-narrow">
              <Input
                type="number"
                min={1}
                max={120}
                value={timeoutSeconds}
                onChange={(e) => setTimeoutSeconds(e.target.value)}
                className="w-120"
              />
            </Field>
            <span className="spacer" />
            <Button variant="primary" busy={busy} onClick={save}>
              保存
            </Button>
          </div>
        </div>
      </Card>

      <Card
        title="审批门"
        desc="敏感操作先挂起，等你在对话里点「批准」。超时或拒绝都不会执行（fail closed）。"
      >
        <div className="stack">
          <div className="row-wrap">
            <Button
              variant={approvalMode === "sensitive" ? "primary" : "default"}
              onClick={() => setApprovalMode("sensitive")}
            >
              敏感操作询问（推荐）
            </Button>
            <Button
              variant={approvalMode === "always" ? "primary" : "default"}
              onClick={() => setApprovalMode("always")}
            >
              始终询问
            </Button>
            <Button
              variant={approvalMode === "never" ? "primary" : "default"}
              onClick={() => setApprovalMode("never")}
            >
              从不询问
            </Button>
          </div>
          <span className="dim text-xs">
            敏感 = rm/mv/chmod/kill、读取 env 或密钥（.env、*_KEY、~/.ssh）、
            向外部上传（curl -F / scp）、写入系统目录、sudo 等。
          </span>
          <div>
            <Button variant="primary" busy={busy} onClick={save}>
              保存审批设置
            </Button>
          </div>
        </div>
      </Card>

      <Card
        title="工具开关"
        desc="关掉的工具 agent 调用会被拒绝；花钱工具另有审批门（AWAITING_APPROVAL）与日预算。"
      >
        <div className="stack">
          {tools.map((t) => (
            <label key={t.name} className="row text-sm">
              <input
                type="checkbox"
                checked={!disabled.has(t.name)}
                onChange={(e) =>
                  setDisabled((prev) => {
                    const next = new Set(prev);
                    if (e.target.checked) next.delete(t.name);
                    else next.add(t.name);
                    return next;
                  })
                }
              />
              <span className="mono text-xs">{t.name}</span>
              {t.costsMoney && <span className="text-warn text-xs">花钱</span>}
              <span className="dim text-xs flex-1">{t.description}</span>
            </label>
          ))}
          <div>
            <Button variant="primary" busy={busy} onClick={save}>
              保存工具开关
            </Button>
          </div>
        </div>
      </Card>

      <Card title="最近审计" actions={<Button size="sm" onClick={() => void loadAudit()}>刷新</Button>}>
        {audit.length === 0 ? (
          <Empty>还没有审计记录。</Empty>
        ) : (
          <Table>
            <thead>
              <tr>
                <Td>时间</Td>
                <Td>动作</Td>
                <Td>对象</Td>
              </tr>
            </thead>
            <tbody>
              {audit.map((a, i) => (
                <tr key={i}>
                  <Td className="mono text-xs">
                    {new Date(a.createdAt).toLocaleString("zh-CN", { hour12: false })}
                  </Td>
                  <Td className="text-xs">{a.action}</Td>
                  <Td className="mono text-xs" style={{ wordBreak: "break-all" }}>
                    {a.subject}
                    {a.detail && a.detail !== "{}" ? (
                      <span className="dim"> · {a.detail}</span>
                    ) : null}
                  </Td>
                </tr>
              ))}
            </tbody>
          </Table>
        )}
      </Card>
    </div>
  );
}
