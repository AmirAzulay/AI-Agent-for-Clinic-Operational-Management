import type { Activity, FlowCounts, FlowEvent } from './api'

const EVENT: Record<FlowEvent['type'], { icon: string; text: string; tone: string }> = {
  ARRIVED: { icon: '→', text: 'arrived', tone: 'flow-in' },
  TREATMENT_STARTED: { icon: '⏵', text: 'started treatment', tone: 'flow-start' },
  TREATED: { icon: '✓', text: 'treated, went home', tone: 'flow-out' },
  WALKED_OUT: { icon: '✕', text: 'walked out', tone: 'flow-left' },
}

/** Arrivals, treated and walkouts per department in the activity window, with a total row. */
export function FlowTable({ activity, onSelect }: { activity: Activity; onSelect?: (departmentId: number) => void }) {
  const { total } = activity
  return (
    <section className="card" aria-label="Patient flow">
      <h2>Patient flow <span className="muted small">last {activity.minutes} simulated minutes</span></h2>
      <table className="table">
        <thead>
          <tr>
            <th>Department</th>
            <th className="num" title="Arrived">→ In</th>
            <th className="num" title="Treated and went home">✓ Treated</th>
            <th className="num" title="Left without treatment">✕ Walked out</th>
          </tr>
        </thead>
        <tbody>
          {activity.departments.map((d) => (
            <tr key={d.departmentId}>
              <td>{onSelect ? <button className="link" onClick={() => onSelect(d.departmentId)}>{d.name}</button> : d.name}</td>
              <td className="num">{d.counts.arrived}</td>
              <td className="num">{d.counts.treated}</td>
              <td className={`num ${d.counts.walkedOut ? 'flow-left' : ''}`}>{d.counts.walkedOut}</td>
            </tr>
          ))}
          <tr className="total">
            <td>All departments</td>
            <td className="num">{total.arrived}</td>
            <td className="num">{total.treated}</td>
            <td className={`num ${total.walkedOut ? 'flow-left' : ''}`}>{total.walkedOut}</td>
          </tr>
        </tbody>
      </table>
      <WalkoutShare counts={total} />
    </section>
  )
}

export function WalkoutShare({ counts }: { counts: FlowCounts }) {
  if (counts.arrived === 0) return null
  return (
    <p className="muted small">
      {Math.round((counts.walkedOut / counts.arrived) * 100)}% of arrivals in this window walked out.
    </p>
  )
}

/** Newest-first feed of patient events, optionally for one department. */
export function LiveFeed({ activity, departmentId }: { activity: Activity; departmentId?: number }) {
  const events = departmentId == null ? activity.events : activity.events.filter((e) => e.departmentId === departmentId)
  return (
    <section className="card" aria-label="Live feed">
      <h2>Live feed <span className="muted small">newest first · {activity.simClock}</span></h2>
      {events.length === 0 ? (
        <p className="muted">Nothing yet in this window.</p>
      ) : (
        <ol className="feed">
          {events.map((e) => {
            const kind = EVENT[e.type]
            return (
              <li key={`${e.patientId}-${e.type}`} className={kind.tone}>
                <span className="feed-time">{e.simClock}</span>
                <span className="feed-icon" aria-hidden>{kind.icon}</span>
                <span>
                  Patient #{e.patientId} <span className={`urgency urgency-${e.urgency.toLowerCase()}`}>{e.urgency}</span>
                  {' '}{kind.text}{departmentId == null && <> · {e.department}</>}
                  {e.waitedMinutes != null && <span className="muted"> · waited {Math.round(e.waitedMinutes)} min</span>}
                </span>
              </li>
            )
          })}
        </ol>
      )}
    </section>
  )
}
