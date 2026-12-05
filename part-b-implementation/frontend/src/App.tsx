import { useCallback, useEffect, useState, type ReactNode } from 'react'
import { ROLE_LABELS, type Session } from './api'
import DepartmentView from './DepartmentView'
import Login from './Login'
import MedicationsView from './MedicationsView'
import OverviewView from './OverviewView'
import RunControls from './RunControls'
import SimulationView, { SimulationPill } from './SimulationView'
import StaffView from './StaffView'
import { useClinicData } from './useClinicData'

const SESSION_KEY = 'clinic.session'

function loadSession(): Session | null {
  try {
    const raw = sessionStorage.getItem(SESSION_KEY)
    if (!raw) return null
    const session = JSON.parse(raw) as Session
    return new Date(session.expiresAt) > new Date() ? session : null
  } catch {
    return null
  }
}

function saveSession(session: Session | null) {
  try {
    if (session) sessionStorage.setItem(SESSION_KEY, JSON.stringify(session))
    else sessionStorage.removeItem(SESSION_KEY)
  } catch {
    // storage unavailable (private mode); the session just won't survive a reload
  }
}

/** Tabs live in the URL hash (#overview, #department-2, #simulation, #staff) so a reload keeps the tab. */
type Tab = { kind: 'overview' } | { kind: 'department'; id: number } | { kind: 'medications' } | { kind: 'simulation' } | { kind: 'staff' }

function parseTab(hash: string): Tab {
  const department = /^#department-(\d+)$/.exec(hash)
  if (department) return { kind: 'department', id: Number(department[1]) }
  if (hash === '#simulation') return { kind: 'simulation' }
  if (hash === '#medications') return { kind: 'medications' }
  if (hash === '#staff') return { kind: 'staff' }
  return { kind: 'overview' }
}

function tabHash(tab: Tab): string {
  return tab.kind === 'department' ? `#department-${tab.id}` : `#${tab.kind}`
}

export default function App() {
  const [session, setSession] = useState<Session | null>(loadSession)

  const login = (s: Session) => { saveSession(s); setSession(s); window.location.hash = '#overview' }
  const logout = useCallback(() => { saveSession(null); setSession(null) }, [])

  if (!session) return <Login onLogin={login} />
  return <Dashboard session={session} onLogout={logout} />
}

function Dashboard({ session, onLogout }: { session: Session; onLogout: () => void }) {
  const [hashTab, setTabState] = useState<Tab>(() => parseTab(window.location.hash))
  const data = useClinicData(session.token, onLogout)
  const isManager = session.role === 'CLINIC_MANAGER'
  const tab: Tab = hashTab.kind === 'staff' && !isManager ? { kind: 'overview' } : hashTab

  useEffect(() => {
    const onHash = () => setTabState(parseTab(window.location.hash))
    window.addEventListener('hashchange', onHash)
    return () => window.removeEventListener('hashchange', onHash)
  }, [])

  const setTab = (next: Tab) => { window.location.hash = tabHash(next) }
  const is = (t: Tab) => tabHash(t) === tabHash(tab)
  const { state } = data
  const department = tab.kind === 'department' ? state?.departments.find((d) => d.id === tab.id) : undefined

  return (
    <div className="app">
      <header className="topbar">
        <div className="brand"><span className="logo" aria-hidden>+</span>Clinic Operations</div>
        <SimulationPill status={data.simulation} onClick={() => setTab({ kind: 'simulation' })} />
        <div className="user">
          <span>{session.displayName}</span>
          <span className="muted small">{ROLE_LABELS[session.role]}</span>
          <button onClick={onLogout}>Sign out</button>
        </div>
      </header>
      <nav className="tabs" aria-label="Sections">
        <TabButton active={is({ kind: 'overview' })} onClick={() => setTab({ kind: 'overview' })}>Overview</TabButton>
        {state?.departments.map((d) => (
          <TabButton key={d.id} active={is({ kind: 'department', id: d.id })} onClick={() => setTab({ kind: 'department', id: d.id })}>
            <span className={`tab-dot status-${d.status.toLowerCase()}`} title={d.status.toLowerCase()} aria-hidden />
            {d.name}
            {d.waitingCount > 0 && <span className="tab-count">{d.waitingCount}</span>}
          </TabButton>
        ))}
        <TabButton active={is({ kind: 'medications' })} onClick={() => setTab({ kind: 'medications' })}>
          Medications
          {state && state.medications.some((m) => m.belowThreshold) && (
            <span className="tab-count warn">{state.medications.filter((m) => m.belowThreshold).length} low</span>
          )}
        </TabButton>
        <TabButton active={is({ kind: 'simulation' })} onClick={() => setTab({ kind: 'simulation' })}>Simulation</TabButton>
        {isManager && <TabButton active={is({ kind: 'staff' })} onClick={() => setTab({ kind: 'staff' })}>Staff</TabButton>}
      </nav>
      <main className="content">
        {tab.kind !== 'staff' && tab.kind !== 'simulation' && (
          <div className="toolbar">
            <span className="muted small">
              {data.error ? <span className="error">{data.error}</span> : data.updatedAt && (
                <span className="live"><span className={`dot ${data.simulation?.running ? 'dot-live' : ''}`} aria-hidden />
                  {data.simulation?.running ? 'Live' : 'Paused'} · updated {data.updatedAt.toLocaleTimeString()}</span>
              )}
            </span>
          </div>
        )}
        {(tab.kind === 'overview' || tab.kind === 'department' || tab.kind === 'medications') && !state && (
          <p className="muted center">{data.error ?? 'Loading clinic state…'}</p>
        )}
        {tab.kind === 'overview' && state && (
          <OverviewView state={state} activity={data.activity} simulation={data.simulation} isManager={isManager}
                        onSelectDepartment={(id) => setTab({ kind: 'department', id })}
                        onOpenSimulation={() => setTab({ kind: 'simulation' })}
                        onOpenMedications={() => setTab({ kind: 'medications' })}
                        controls={<RunControls token={session.token} status={data.simulation} isManager={isManager} compact
                                               start={{ traffic: 1, speed: 1 }} onStart={() => {}}
                                               onChange={data.reload} onUnauthorized={onLogout} />} />
        )}
        {tab.kind === 'medications' && state && <MedicationsView medications={state.medications} />}
        {tab.kind === 'department' && state && (department
          ? <DepartmentView department={department} state={state} activity={data.activity} />
          : <p className="muted center">No such department. <button className="link" onClick={() => setTab({ kind: 'overview' })}>Back to the overview</button></p>)}
        {tab.kind === 'simulation' && (
          <SimulationView token={session.token} status={data.simulation} isManager={isManager}
                          onChange={data.reload} onUnauthorized={onLogout} />
        )}
        {tab.kind === 'staff' && isManager && (
          <StaffView token={session.token} currentEmail={session.email} onUnauthorized={onLogout} />
        )}
      </main>
    </div>
  )
}

function TabButton({ active, onClick, children }: { active: boolean; onClick: () => void; children: ReactNode }) {
  return (
    <button className={active ? 'tab active' : 'tab'} aria-current={active ? 'page' : undefined} onClick={onClick}>
      {children}
    </button>
  )
}
