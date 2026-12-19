import { useCallback, useEffect, useState, type ReactNode } from 'react'
import { ROLE_LABELS, type Session } from './api'
import EdView, { ED_SECTIONS, EdTitle, ReconnectBanner, SECTION_LABEL, useEdStatus, type EdSection } from './EdView'
import Login from './Login'
import StaffView from './StaffView'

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

/**
 * Tabs live in the URL hash (#ed, #ed-journey/<run>/<patient>, #ed-summary, #ed-compare, #staff)
 * so a reload keeps the tab and a patient journey can be linked. Any other hash opens the ED flow.
 */
type Tab = { kind: 'staff' } | { kind: 'ed'; section: EdSection; runId?: number; patientId?: string }

function parseTab(hash: string): Tab {
  const journey = /^#ed-journey(?:\/(\d+)\/([A-Za-z0-9-]+))?$/.exec(hash)
  if (journey) return { kind: 'ed', section: 'journey', runId: journey[1] ? Number(journey[1]) : undefined, patientId: journey[2] }
  if (hash === '#ed-compare') return { kind: 'ed', section: 'compare' }
  if (hash === '#ed-summary') return { kind: 'ed', section: 'summary' }
  if (hash === '#ed-oncall') return { kind: 'ed', section: 'oncall' }
  if (hash === '#ed-ai') return { kind: 'ed', section: 'ai' }
  if (hash === '#staff') return { kind: 'staff' }
  return { kind: 'ed', section: 'flow' }
}

function tabHash(tab: Tab): string {
  if (tab.kind === 'staff') return '#staff'
  if (tab.section === 'journey') return tab.runId && tab.patientId ? `#ed-journey/${tab.runId}/${tab.patientId}` : '#ed-journey'
  if (tab.section === 'summary') return '#ed-summary'
  if (tab.section === 'oncall') return '#ed-oncall'
  if (tab.section === 'ai') return '#ed-ai'
  return tab.section === 'compare' ? '#ed-compare' : '#ed'
}

export default function App() {
  const [session, setSession] = useState<Session | null>(loadSession)

  const login = (s: Session) => { saveSession(s); setSession(s); window.location.hash = '#ed' }
  const logout = useCallback(() => { saveSession(null); setSession(null) }, [])

  if (!session) return <Login onLogin={login} />
  return <Dashboard session={session} onLogout={logout} />
}

function Dashboard({ session, onLogout }: { session: Session; onLogout: () => void }) {
  const [hashTab, setTabState] = useState<Tab>(() => parseTab(window.location.hash))
  const isManager = session.role === 'CLINIC_MANAGER'
  const ed = useEdStatus(session.token, onLogout)
  const tab: Tab = hashTab.kind === 'staff' && !isManager ? { kind: 'ed', section: 'flow' } : hashTab

  useEffect(() => {
    const onHash = () => setTabState(parseTab(window.location.hash))
    window.addEventListener('hashchange', onHash)
    return () => window.removeEventListener('hashchange', onHash)
  }, [])

  const setTab = (next: Tab) => { window.location.hash = tabHash(next) }

  return (
    <div className="app">
      <header className="topbar">
        <div className="brand"><span className="logo" aria-hidden>+</span>Clinic Operations</div>
        <div className="user">
          <span title={ROLE_LABELS[session.role]}>{session.displayName}</span>
          <button onClick={onLogout}>Sign out</button>
        </div>
      </header>
      {ed.offline && <ReconnectBanner />}
      {tab.kind === 'ed' && <EdTitle status={ed.status} />}
      <nav className="tabs" aria-label="Pages">
        {ED_SECTIONS.map((s) => (
          <TabButton key={s} active={tab.kind === 'ed' && tab.section === s} onClick={() => setTab({ kind: 'ed', section: s })}>
            {SECTION_LABEL[s]}
          </TabButton>
        ))}
        {isManager && <TabButton active={tab.kind === 'staff'} onClick={() => setTab({ kind: 'staff' })}>Staff</TabButton>}
      </nav>
      <main className="content">
        {tab.kind === 'ed' && (
          <EdView token={session.token} isManager={isManager} section={tab.section} onUnauthorized={onLogout}
                  status={ed.status} reloadStatus={ed.reload}
                  journeyLink={tab.runId && tab.patientId ? { runId: tab.runId, patientId: tab.patientId } : null} />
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
