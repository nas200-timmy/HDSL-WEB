import { doctorApi } from "../api";
import type { DoctorCheck } from "../api/catalog";
import { useAsync } from "../lib/hooks";
import { formatDateTime } from "../lib/format";
import { Badge, Button, Card, EmptyState, PageHeader, Spinner } from "../components/ui";
import { Icon } from "../components/Icon";

const groupOf = (id: string): string => {
  if (/node|pnpm|npm|corepack|registry/.test(id)) return "工具链";
  if (/tls|cert|ca\b|acme/.test(id)) return "证书与网络";
  if (/inotify|disk|memory|cpu|fs/.test(id)) return "宿主能力";
  if (/ffmpeg|transcode|gpu/.test(id)) return "转码";
  if (/dsh|brand|java|runtime/.test(id)) return "运行时";
  return "其它";
};

export function DoctorPage() {
  const doctor = useAsync(() => doctorApi.run(), []);
  const checks = doctor.data?.checks ?? [];
  const groups = new Map<string, DoctorCheck[]>();
  checks.forEach((check) => {
    const group = groupOf(check.id);
    groups.set(group, [...(groups.get(group) ?? []), check]);
  });
  const problems = checks.filter((check) => check.status !== "ok").length;

  return (
    <>
      <PageHeader
        title="运行环境体检"
        description={doctor.data?.generatedAt ? `生成于 ${formatDateTime(doctor.data.generatedAt)}` : "检查面板依赖、托管运行时与宿主能力。"}
        actions={<Button variant="ghost" icon="refresh" loading={doctor.loading} onClick={() => void doctor.refresh()}>重新体检</Button>}
      />

      {doctor.loading && !doctor.data ? <Spinner label="正在体检…" /> : doctor.error ? (
        <EmptyState icon="error" title="体检失败" description={doctor.error} action={<Button onClick={() => void doctor.refresh()}>重试</Button>} />
      ) : checks.length === 0 ? (
        <EmptyState icon="heart" title="没有检查项" description="后端没有返回任何体检结果。" />
      ) : (
        <>
          <div className="doctor-summary">
            <div className={`doctor-score ${problems === 0 ? "ok" : "warn"}`}>
              <strong>{checks.length - problems}</strong>
              <span>/ {checks.length} 通过</span>
            </div>
            <div className="doctor-summary-copy">
              <h2>{problems === 0 ? "运行环境正常" : `${problems} 项需要处理`}</h2>
              <p>每一项都对应面板的一个真实依赖；修复后重新体检即可。</p>
            </div>
            <div className="check-row">
              {["ok", "warn", "error", "skip"].map((status) => {
                const count = checks.filter((check) => check.status === status).length;
                return count > 0 ? <Badge key={status} tone={status === "ok" ? "success" : status === "error" ? "danger" : "warning"}>{status} {count}</Badge> : null;
              })}
            </div>
          </div>

          <div className="doctor-groups">
            {[...groups.entries()].map(([group, rows]) => (
              <Card key={group} title={group} subtitle={`${rows.length} 项`} bodyClassName="flush">
                <ul className="check-list">
                  {rows.map((check) => (
                    <li key={check.id}>
                      <span className={`check-icon status-${check.status}`}>
                        <Icon name={check.status === "ok" ? "check" : check.status === "warn" ? "warning" : check.status === "error" ? "error" : "info"} size={16} />
                      </span>
                      <div className="check-main">
                        <div className="check-name">{check.name}<span className="mono muted">{check.id}</span></div>
                        {check.detail && <p>{check.detail}</p>}
                        {check.hint && <p className="check-hint">{check.hint}</p>}
                      </div>
                      <Badge tone={check.status === "ok" ? "success" : check.status === "error" ? "danger" : "warning"}>{check.status}</Badge>
                    </li>
                  ))}
                </ul>
              </Card>
            ))}
          </div>
        </>
      )}
    </>
  );
}
