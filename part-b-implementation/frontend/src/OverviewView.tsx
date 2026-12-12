import type { Activity, ClinicState, DepartmentState, SimulationStatus } from './api'
import { AlertsPanel, openRooms, QueueBar, Stat, StatusBadge } from './common'
import type { ReactNode } from 'react'
import { FlowTable } from './PatientFlow'

/** The whole clinic at a glance; each department card opens that department's tab. */
export default function OverviewView({ state, activity, simulation, isManager, onSelectDepartment, onOpenSimulation, onOpenMedications, controls }: {
  state: ClinicState
  activity: Activity | null
  simulation: SimulationStatus | null
  isManager: boolean
  onSelectDepartment: (id: number) => void
  onOpenSimulation: () => void
  onOpenMedications: () => void
  /** Speed and traffic sliders, shown while a run goes. */
  controls: ReactNode
}) {
  const sum = (f: (d: DepartmentState) => number) => state.departments.reduce((total, d) => total + f(d), 0)
  const totalWaiting = sum((d) => d.waitingCount)
  const totalInTreatment = sum((d) => d.inTreatmentCount)
  const roomsFree = sum((d) => d.roomsAvailable)
  const roomsTotal = sum(openRooms)
  const underPressure = state.departments.filter((d) => d.status !== 'NORMAL').length
  const lowMedications = state.medications.filter((m) => m.belowThreshold).length
  const flow = activity?.runId ? activity : null
  const walkoutPercent = flow && flow.total.arrived ? Math.round((flow.total.walkedOut / flow.total.arrived) * 100) : null

  return (
    <>
      {simulation?.running && <section className="card">{controls}</section>}

      <section className="summary" aria-label="Clinic summary">
        <Stat label="Waiting" value={totalWaiting} />
        <Stat label="In treatment" value={totalInTreatment} />
        <Stat label="Rooms free" value={`${roomsFree} / ${roomsTotal}`} hint="Free rooms out of the open ones; closed rooms are not counted" tone={roomsFree === 0 ? 'bad' : undefined} />
        <Stat label="Departments under pressure" value={`${underPressure} / ${state.departments.length}`} tone={underPressure ? 'warn' : undefined} />
        {flow && <Stat label="Arrivals, last hour" value={flow.total.arrived} />}
        {walkoutPercent != null && (
          <Stat label="Walked out, last hour" value={`${walkoutPercent}%`} tone={walkoutPercent >= 10 ? 'bad' : walkoutPercent > 0 ? 'warn' : undefined} />
        )}
        <button className="stat-link" onClick={onOpenMedications} title="Open the Medications tab">
          <Stat label="Medications low →" value={`${lowMedications} / ${state.medications.length}`} tone={lowMedications ? 'warn' : undefined} />
        </button>
        <Stat label="Active alerts" value={state.activeAlerts.length} tone={state.activeAlerts.length ? 'warn' : undefined} />
      </section>

      <section className="departments" aria-label="Departments">
        {state.departments.map((d) => {
          const counts = flow?.departments.find((f) => f.departmentId === d.id)?.counts
          return (
            <button key={d.id} className={`card department compact status-${d.status.toLowerCase()}`}
                    onClick={() => onSelectDepartment(d.id)} title={`Open ${d.name}`}>
              <header className="department-header">
                <h2>{d.name}</h2>
                <StatusBadge status={d.status} />
              </header>
              <QueueBar department={d} />
              <dl className="metrics">
                <div><dt>Avg wait</dt><dd>{d.avgWaitMinutes} min</dd></div>
                <div><dt>Rooms free</dt><dd>{d.roomsAvailable} / {openRooms(d)}</dd></div>
                <div><dt>Doctors</dt><dd>{d.doctorsAvailable} / {d.doctorsTotal}</dd></div>
                <div><dt>Walked out (1 h)</dt><dd className={counts?.walkedOut ? 'flow-left' : ''}>{counts?.walkedOut ?? 0}</dd></div>
              </dl>
              <span className="muted small more">Details →</span>
            </button>
          )
        })}
      </section>

      <div className="columns">
        {flow && <FlowTable activity={flow} onSelect={onSelectDepartment} />}
        <AlertsPanel alerts={state.activeAlerts} departments={state.departments} />
      </div>

      {totalWaiting === 0 && totalInTreatment === 0 && (
        <p className="muted small center">
          No patients right now.{' '}
          {simulation?.running ? '' : isManager
            ? <>Start a simulation in the <button className="link" onClick={onOpenSimulation}>Simulation</button> tab to bring patients in.</>
            : 'Patients arrive once the clinic manager starts a simulation.'}
        </p>
      )}
    </>
  )
}
