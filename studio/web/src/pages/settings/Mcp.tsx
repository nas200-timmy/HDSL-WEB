import { useEffect, useState } from "react";
import { api } from "../../api";
import { Button, Card, Input, useToast } from "../../components/ui";

// 外部工具（MCP）：登记 HTTP MCP server，工具进 agent 的工具循环。
interface McpServer {
  id: string;
  name: string;
  url: string;
  hasToken?: boolean;
  tokenTail?: string;
}

export default function Mcp() {
  const toast = useToast();
  const [servers, setServers] = useState<McpServer[]>([]);
  const [name, setName] = useState("");
  const [url, setUrl] = useState("");
  const [token, setToken] = useState("");

  const load = () => api.get<McpServer[]>("mcp-servers").then(setServers).catch(() => {});
  useEffect(() => {
    void load();
  }, []);

  const add = async () => {
    try {
      const r = await api.post<{ registered: number }>("mcp-servers", {
        name,
        url,
        token: token || undefined,
      });
      toast("ok", `已登记，注册了 ${r.registered} 个工具`);
      setName("");
      setUrl("");
      setToken("");
      load();
    } catch (e) {
      toast("error", e instanceof Error ? e.message : "登记失败");
    }
  };

  return (
    <div className="stack-lg">
      <Card
        title="外部工具（MCP）"
        desc="登记 HTTP MCP server，它们的工具会进 agent 的工具循环（mcp__服务器__工具）。"
      >
        <div className="stack">
          {servers.map((s) => (
            <div key={s.id} className="row text-sm">
              <span>{s.name}</span>
              <span className="mono dim text-xs">{s.url}</span>
              {s.hasToken && <span className="dim text-xs">token…{s.tokenTail}</span>}
              <span className="spacer" />
              <Button
                size="sm"
                variant="danger"
                onClick={() =>
                  api
                    .post(`mcp-servers/${s.id}/delete`)
                    .then(load)
                    .catch(() => toast("error", "删除失败"))
                }
              >
                删除
              </Button>
            </div>
          ))}
          <div className="row-wrap">
            <Input small placeholder="名字" value={name} onChange={(e) => setName(e.target.value)} className="w-120" />
            <Input small placeholder="https://…/mcp" value={url} onChange={(e) => setUrl(e.target.value)} className="flex-1" />
            <Input
              small
              type="password"
              placeholder="Bearer token（可选）"
              value={token}
              onChange={(e) => setToken(e.target.value)}
              className="w-120"
            />
            <Button size="sm" onClick={add} disabled={!name.trim() || !url.trim()}>
              登记
            </Button>
          </div>
          <div className="row">
            <Button
              size="sm"
              variant="ghost"
              onClick={() => {
                setName("kling");
                setUrl("https://klingai.com/mcp");
              }}
            >
              填入 Kling MCP 预设
            </Button>
            <span className="dim text-xs">
              远端要授权时把它的 Bearer token 填上（如可灵开放平台）；没有 token 的 server 会以 401 注册失败。
            </span>
          </div>
        </div>
      </Card>
    </div>
  );
}
