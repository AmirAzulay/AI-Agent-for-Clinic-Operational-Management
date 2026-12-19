import type { Alert, DepartmentState } from './api'

export const STATUS_LABEL: Record<DepartmentState['status'], string> = {
  NORMAL: 'Normal',
  WARNING: 'Warning',
  OVERLOADED: 'Overloaded',
  CRITICAL: 'Critical',
}

/** Rooms that can take patients now or later today: not closed, not in maintenance. */
export function openRooms(d: DepartmentState): number {
  return d.rooms.length - d.roomsInactive - d.roomsMaintenance
}

export function Stat({ label, value, tone, hint, color }:
  { label: string; value: number | string; tone?: 'warn' | 'bad'; hint?: string; color?: 'yellow' | 'green' | 'red' }) {
  return (
    <div className={`card stat ${tone ?? ''} ${color ? `stat-${color}` : ''}`} title={hint}>
      {/* Keyed by the value, so the number pops each time it changes. */}
      <div className="stat-value" key={String(value)}>{value}</div>
      <div className="muted small">{label}</div>
    </div>
  )
}

export function StatusBadge({ status }: { status: DepartmentState['status'] }) {
  return <span className={`badge status-${status.toLowerCase()}`}>{STATUS_LABEL[status]}</span>
}

export function QueueBar({ department: d }: { department: DepartmentState }) {
  const percent = Math.min(100, Math.round((d.waitingCount / d.maxQueue) * 100))
  return (
    <div className={`queue status-${d.status.toLowerCase()}`}>
      <div className="queue-label">
        <span><strong>{d.waitingCount}</strong> waiting</span>
        <span className="muted small">max {d.maxQueue}</span>
      </div>
      <div className="bar" role="progressbar" aria-valuenow={d.waitingCount} aria-valuemin={0} aria-valuemax={d.maxQueue}>
        <div className="bar-fill" style={{ width: `${percent}%` }} />
      </div>
    </div>
  )
}

const ALERT_SOURCE: Record<Alert['createdBy'], string> = {
  SYSTEM: 'Automatic',
  AI: 'AI agent',
  USER: 'Staff',
}

export function AlertsPanel({ alerts, departments, title = 'Active alerts' }:
  { alerts: Alert[]; departments: DepartmentState[]; title?: string }) {
  const departmentName = (id: number | null) => departments.find((d) => d.id === id)?.name ?? 'Clinic'
  return (
    <section className="card">
      <h2>{title}</h2>
      {alerts.length === 0 ? (
        <p className="muted">No active alerts.</p>
      ) : (
        <ul className="alerts">
          {alerts.map((a) => (
            <li key={a.id} className={`alert severity-${a.severity.toLowerCase()}`}>
              <div className="alert-head">
                <span className={`badge severity-${a.severity.toLowerCase()}`}>{a.severity}</span>
                <span className="muted small">{departmentName(a.departmentId)} · {ALERT_SOURCE[a.createdBy]} · {new Date(a.createdAt).toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' })}</span>
              </div>
              <p>{a.message}</p>
            </li>
          ))}
        </ul>
      )}
    </section>
  )
}
