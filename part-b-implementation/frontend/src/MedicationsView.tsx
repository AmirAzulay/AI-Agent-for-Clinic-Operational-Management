import type { Medication } from './api'
import { Stat } from './common'

/** Medication stock, shared by every department. */
export default function MedicationsView({ medications }: { medications: Medication[] }) {
  const low = medications.filter((m) => m.belowThreshold)
  return (
    <>
      <section className="summary" aria-label="Medication summary">
        <Stat label="Medications" value={medications.length} />
        <Stat label="Below threshold" value={low.length} tone={low.length ? 'warn' : undefined} />
        <Stat label="Out of stock" value={medications.filter((m) => m.stock === 0).length}
              tone={medications.some((m) => m.stock === 0) ? 'bad' : undefined} />
      </section>
      <MedicationsPanel medications={medications} />
    </>
  )
}

function MedicationsPanel({ medications }: { medications: Medication[] }) {
  return (
    <section className="card">
      <h2>Medication stock <span className="muted small">shared by all departments; every treatment uses some</span></h2>
      <table className="table">
        <thead>
          <tr><th>Name</th><th className="num">Stock</th><th className="num">Threshold</th><th>Level</th><th /></tr>
        </thead>
        <tbody>
          {medications.map((m) => (
            <tr key={m.id} className={m.belowThreshold ? 'row-warn' : ''}>
              <td>{m.name}</td>
              <td className="num">{m.stock}</td>
              <td className="num">{m.threshold}</td>
              <td className="level-cell">
                <div className={`bar ${m.stock === 0 ? 'status-critical' : m.belowThreshold ? 'status-warning' : ''}`}>
                  <div className="bar-fill" style={{ width: `${Math.min(100, Math.round((m.stock / (m.threshold * 3)) * 100))}%` }} />
                </div>
              </td>
              <td>{m.belowThreshold && <span className="badge status-warning">Low</span>}</td>
            </tr>
          ))}
        </tbody>
      </table>
    </section>
  )
}
