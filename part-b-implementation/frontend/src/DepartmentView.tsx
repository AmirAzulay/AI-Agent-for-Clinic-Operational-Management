import type { Activity, ClinicState, DepartmentState, Room } from './api'
import { AlertsPanel, openRooms, QueueBar, Stat, StatusBadge } from './common'
import { LiveFeed, WalkoutShare } from './PatientFlow'

const ROOM_LABEL: Record<Room['status'], string> = {
  AVAILABLE: 'Free',
  OCCUPIED: 'Treating a patient',
  INACTIVE: 'Closed',
  MAINTENANCE: 'Maintenance',
}

/** Everything about one department: queue, waits, rooms, doctors, its flow, alerts and feed. */
export default function DepartmentView({ department: d, state, activity }:
  { department: DepartmentState; state: ClinicState; activity: Activity | null }) {
  const flow = activity?.runId ? activity : null
  const counts = flow?.departments.find((f) => f.departmentId === d.id)?.counts
  const alerts = state.activeAlerts.filter((a) => a.departmentId === d.id)

  return (
    <>
      <section className={`card department-hero status-${d.status.toLowerCase()}`}>
        <header className="department-header">
          <h1>{d.name}</h1>
          <StatusBadge status={d.status} />
        </header>
        <QueueBar department={d} />
        <p className="muted small">
          Status follows the queue, and room pressure: with every room taken, a wait of 15, 25 or 45 minutes
          makes the department Warning, Overloaded or Critical.
        </p>
      </section>

      <section className="summary" aria-label={`${d.name} summary`}>
        <Stat label="Waiting" value={d.waitingCount} />
        <Stat label="In treatment" value={d.inTreatmentCount} />
        <Stat label="Average wait" value={`${d.avgWaitMinutes} min`} />
        <Stat label="Longest wait" value={`${d.maxWaitMinutes} min`} tone={d.maxWaitMinutes >= 45 ? 'bad' : d.maxWaitMinutes >= 15 ? 'warn' : undefined} />
        <Stat label="Rooms free" value={`${d.roomsAvailable} / ${openRooms(d)}`} hint="Free rooms out of the open ones; closed rooms are not counted" tone={d.roomsAvailable === 0 ? 'bad' : undefined} />
        <Stat label="Doctors available" value={`${d.doctorsAvailable} / ${d.doctorsTotal}`} tone={d.doctorsAvailable < d.doctorsTotal ? 'warn' : undefined} />
        {counts && <Stat label="Arrived, last hour" value={counts.arrived} />}
        {counts && <Stat label="Treated, last hour" value={counts.treated} />}
        {counts && <Stat label="Walked out, last hour" value={counts.walkedOut} tone={counts.walkedOut ? 'bad' : undefined} />}
      </section>
      {counts && <WalkoutShare counts={counts} />}

      <div className="columns">
        <section className="card">
          <h2>Rooms</h2>
          <ul className="room-list">
            {d.rooms.map((room) => (
              <li key={room.id} className={`room room-${room.status.toLowerCase()}`}>
                <strong>{room.name}</strong>
                <span>{ROOM_LABEL[room.status]}</span>
              </li>
            ))}
          </ul>
          {d.roomsInactive > 0 && (
            <p className="muted small">{d.roomsInactive} closed room{d.roomsInactive > 1 ? 's' : ''} can be opened when the department is under pressure.</p>
          )}
        </section>

        <section className="card">
          <h2>Doctors</h2>
          <table className="table">
            <thead><tr><th>Name</th><th>Status</th><th className="num">Patients at once</th></tr></thead>
            <tbody>
              {d.doctors.map((doc) => (
                <tr key={doc.id} className={doc.available ? '' : 'row-muted'}>
                  <td>{doc.name}</td>
                  <td>{doc.available ? <span className="badge status-normal">On shift</span> : <span className="badge status-idle">Off</span>}</td>
                  <td className="num">{doc.maxConcurrentPatients}</td>
                </tr>
              ))}
            </tbody>
          </table>
        </section>
      </div>

      <div className="columns">
        {flow && <LiveFeed activity={flow} departmentId={d.id} />}
        <AlertsPanel alerts={alerts} departments={state.departments} title={`Alerts for ${d.name}`} />
      </div>
    </>
  )
}
