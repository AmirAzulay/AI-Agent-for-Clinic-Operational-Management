import { useCallback, useEffect, useRef, useState, type ReactNode } from 'react'
import { ApiError } from './api'
import { Stat as StatCard } from './common'
import {
  ADVISOR_LABEL, edApi, minutes, POLICY_LABEL, policyLabel, stat,
  type AdvisorMode, type ComparisonReport, type Diagnostics, type EdEvent, type EdStatus, type Flow, type Journey,
  type AgentStatus, type Finding, type ListedComparison, type RunPair, type PairAction, type PairMeasure, type PatientTotals, type RunSummaryView, type MetricsView, type PatientRow, type RunSummary, type StoredComparison,
} from './edApi'

/** Conclusions the agent wrote about one run or comparison (via its write_ed_finding tool). */
function Findings({ token, runId, comparisonId, guard }: { token: string; runId?: number; comparisonId?: number; guard: Guard }) {
  const [list, setList] = useState<Finding[]>([])
  useEffect(() => {
    guard(() => edApi.findings(token, { runId, comparisonId })).then((f) => f && setList(f))
  }, [guard, token, runId, comparisonId])
  return (
    <section className="card" aria-label="Agent findings">
      <h2>Agent findings <span className="muted small">written by the AI agent about this {runId ? 'run' : 'comparison'}; synthetic data, not clinical advice</span></h2>
      {list.length === 0 ? <p className="muted small">No findings yet.</p> : (
        <ul className="findings">
          {list.map((f) => (
            <li key={f.id}><span className="muted small">#{f.id} · {new Date(f.createdAt).toLocaleString()} · {f.author.toLowerCase()}</span>
              <p>{f.text}</p></li>
          ))}
        </ul>
      )}
    </section>
  )
}

export type EdSection = 'flow' | 'journey' | 'summary' | 'pair' | 'compare'

const REFRESH_MS = 2000

const SECTION_LABEL: Record<EdSection, string> = {
  flow: 'Live flow', journey: 'Patient journey', summary: 'Run summary', pair: 'Two runs side by side',
  compare: 'Policy comparison (many days)',
}

/** The ED workflow tab: live flow, patient journey and run comparison. Synthetic data only. */
export default function EdView({ token, isManager, section, onSection, onUnauthorized, journeyLink }: {
  token: string
  isManager: boolean
  section: EdSection
  onSection: (s: EdSection) => void
  onUnauthorized: () => void
  /** From the URL: #ed-journey/<run>/<patient> opens that journey. */
  journeyLink: { runId: number; patientId: string } | null
}) {
  const [status, setStatus] = useState<EdStatus | null>(null)
  const [error, setError] = useState<string | null>(null)

  const guard = useCallback(async <T,>(action: () => Promise<T>): Promise<T | undefined> => {
    try {
      setError(null)
      return await action()
    } catch (e) {
      if (e instanceof ApiError && e.status === 401) onUnauthorized()
      else setError(e instanceof Error ? e.message : String(e))
      return undefined
    }
  }, [onUnauthorized])

  const loadStatus = useCallback(() => guard(() => edApi.status(token)).then((s) => s && setStatus(s)), [guard, token])
  useEffect(() => {
    loadStatus()
    const timer = setInterval(loadStatus, REFRESH_MS)
    return () => clearInterval(timer)
  }, [loadStatus])

  const openJourney = (runId: number, patientId: string) => {
    window.location.hash = `#ed-journey/${runId}/${patientId}`
  }

  return (
    <>
      <section className="card simulation ed-header" aria-label="ED run">
        <div className="simulation-status">
          <span className={`dot ${status?.running ? 'dot-live' : ''}`} aria-hidden />
          {status?.runId ? (
            <span>
              <strong>{status.running ? 'ED run going' : `ED run ${status.status?.toLowerCase()}`}</strong>
              {status.now && <> · {status.simDate} {status.now.clock}</>}
              {' · '}{policyLabel(status.policy)} · {status.traffic}× traffic
              {status.running && status.speed && <> · {status.speed}× speed</>}
              <span className="muted small"> · seed {status.seed} · run #{status.runId}
                {status.mirrorRunId && <> · mirrored by run B #{status.mirrorRunId}</>}</span>
            </span>
          ) : <span><strong>No ED run yet.</strong></span>}
        </div>
        <p className="muted small synthetic">
          Synthetic emergency-department workflow ({status?.configVersion}, config {status?.configHash}). {status?.notice} Patient
          IDs, priority levels, routes, durations and targets are generated or configured for the demonstration.
        </p>
        <nav className="subtabs" aria-label="ED views">
          {(['flow', 'journey', 'summary', 'pair', 'compare'] as EdSection[]).map((s) => (
            <button key={s} className={section === s ? 'subtab active' : 'subtab'} onClick={() => onSection(s)}>
              {SECTION_LABEL[s]}
            </button>
          ))}
        </nav>
        {error && <p className="error">{error}</p>}
      </section>
      {section === 'flow' && <FlowView token={token} isManager={isManager} status={status} guard={guard}
                                         reload={loadStatus} onPatient={openJourney} />}
      {section === 'journey' && <JourneyView token={token} status={status} guard={guard} link={journeyLink} onPatient={openJourney} />}
      {section === 'summary' && <SummaryView token={token} status={status} guard={guard} onPatient={openJourney} />}
      {section === 'pair' && <PairView token={token} status={status} guard={guard} onPatient={openJourney} />}
      {section === 'compare' && <CompareView token={token} isManager={isManager} guard={guard} />}
    </>
  )
}

type Guard = <T>(action: () => Promise<T>) => Promise<T | undefined>

/** The synthetic priority level of a patient, 1 = most urgent. Not a clinical triage scale. */
export function LevelBadge({ level }: { level: number | null | undefined }) {
  if (level == null) return null
  const word = level <= 2 ? 'most urgent' : level === 3 ? 'urgent' : 'less urgent'
  return <span className={`level level-${level}`} title={`Synthetic priority level ${level} of 5 (1 = most urgent)`}>Level {level} · {word}</span>
}

// ---------------------------------------------------------------------------------------------- flow

function FlowView({ token, isManager, status, guard, reload, onPatient }: {
  token: string; isManager: boolean; status: EdStatus | null; guard: Guard; reload: () => void
  onPatient: (runId: number, patientId: string) => void
}) {
  const [busy, setBusy] = useState(false)
  const [tick, setTick] = useState(0)
  const [show, setShow] = useState<'A' | 'B' | 'BOTH'>('B')
  const runId = status?.runId ?? null
  const mirrorId = status?.mirrorRunId ?? null

  async function act(action: () => Promise<unknown>) {
    setBusy(true)
    await guard(action)
    setBusy(false)
    reload()
    setTick((t) => t + 1)
  }

  const panel = (id: number, side: 'A' | 'B' | null) => (
    <FlowPanel key={`${id}-${tick}`} token={token} runId={id} side={side} isManager={isManager} running={!!status?.running}
               status={status} guard={guard} reload={() => { reload(); setTick((t) => t + 1) }} onPatient={onPatient} />
  )

  return (
    <>
      {isManager && <StartPanel token={token} status={status} busy={busy} act={act} />}
      {runId == null ? <p className="muted center">Start an ED run to see the flow.</p>
        : mirrorId == null ? panel(runId, null) : (
          <>
            <ImprovementBar token={token} a={runId} b={mirrorId} running={!!status?.running} guard={guard} />
            <nav className="subtabs run-switch" aria-label="Which run to show">
              {([['A', 'Run A · Regular day'], ['B', 'Run B · Smart ED'], ['BOTH', 'Both side by side']] as const).map(([k, label]) => (
                <button key={k} className={show === k ? 'subtab active' : 'subtab'} onClick={() => setShow(k)}>{label}</button>
              ))}
            </nav>
            {show === 'BOTH' ? (
              <div className="mirror-grid">
                {panel(runId, 'A')}
                {panel(mirrorId, 'B')}
              </div>
            ) : show === 'A' ? panel(runId, 'A') : panel(mirrorId, 'B')}
          </>
        )}
    </>
  )
}

/** The key differences of a mirrored day, refreshed while it plays. Full detail: "Two runs side by side". */
function ImprovementBar({ token, a, b, running, guard }: { token: string; a: number; b: number; running: boolean; guard: Guard }) {
  const [pair, setPair] = useState<RunPair | null>(null)
  const load = useCallback(() => { guard(() => edApi.pair(token, a, b)).then((p) => p && setPair(p)) }, [guard, token, a, b])
  useEffect(() => {
    load()
    if (!running) return
    const timer = setInterval(load, REFRESH_MS * 2)
    return () => clearInterval(timer)
  }, [load, running])
  if (!pair) return null
  const pick = (list: PairMeasure[], labels: string[]) => labels.map((l) => list.find((m) => m.label === l)).filter((m): m is PairMeasure => !!m)
  const key = [
    ...pick(pair.measures, ['Completed (discharged or admitted)', 'Walked out before a clinician', 'Still in the ED',
      'Average time in the ED, completed patients', 'Average waiting per patient', 'Average time to first clinician']),
    ...pick(pair.resources, ['All staff: hours on duty', 'All staff: busy share of duty', 'Staff hours on duty per completed patient']),
  ]
  return (
    <section className="card improvement" aria-label="Improvement of run B over run A">
      <h2>Run B vs run A, same patients <span className="muted small">at {pair.a.now?.clock} · difference is B − A</span></h2>
      <div className="improvement-grid">
        {key.map((m) => (
          <div key={m.label} className="improvement-item">
            <div className="muted small">{m.label}</div>
            <div><span className="muted small">A</span> {fmt(m.a, m.unit)} <span className="muted small">→ B</span> <strong>{fmt(m.b, m.unit)}</strong></div>
            <div className={deltaClass(m.difference, m.lowerIsBetter)}>{signed(m.difference, m.unit)}</div>
          </div>
        ))}
      </div>
      <p className="muted small">Green: better in run B. Red: worse in run B. Full detail, per stage, per patient and staff use: “Two runs side by side”.</p>
    </section>
  )
}

/** The AI agent on run B: off until a manager turns it on and confirms the cost; spending shown live. */
function AgentPanel({ token, isManager, guard }: { token: string; isManager: boolean; guard: Guard }) {
  const [agent, setAgent] = useState<AgentStatus | null>(null)
  const [busy, setBusy] = useState(false)
  const load = useCallback(() => { guard(() => edApi.agent(token)).then((a) => a && setAgent(a)) }, [guard, token])
  useEffect(() => {
    load()
    const timer = setInterval(load, REFRESH_MS)
    return () => clearInterval(timer)
  }, [load])
  if (!agent) return null
  async function turn(on: boolean) {
    if (on && !window.confirm(`Turn on the AI agent (${agent!.model}) for this run?\n\nIt calls the Claude API, which COSTS MONEY on the `
      + `server's API key. It wakes only when a queue forms or a patient waits long for a clinician, at most ${agent!.maxWakes} times, `
      + `and stops at $${agent!.runCapUsd.toFixed(2)} for this run and $${agent!.dayCapUsd.toFixed(2)} a day. It is off again on the next run.`)) return
    setBusy(true)
    const r = await guard(() => edApi.setAgent(token, on, on))
    if (r) setAgent(r)
    setBusy(false)
  }
  return (
    <section className={`card agent-panel ${agent.on ? 'agent-on' : ''}`} aria-label="AI agent">
      <h2>AI agent {agent.on ? <span className="badge status-normal">on{agent.thinking ? ' · thinking' : ''}</span>
        : <span className="badge">off</span>} <span className="muted small">{agent.model}</span></h2>
      {!agent.available && <p className="muted small">Not available on this server: {agent.unavailableReason}</p>}
      <p className="small">Spent this run <strong>${agent.costUsd.toFixed(4)}</strong> of ${agent.runCapUsd.toFixed(2)} ·
        {' '}{agent.wakes}/{agent.maxWakes} wakes · today ${agent.costTodayUsd.toFixed(4)} of ${agent.dayCapUsd.toFixed(2)}</p>
      {agent.note && <p className="muted small">Last: {agent.note}</p>}
      {isManager && agent.available && (
        agent.on ? <button disabled={busy} onClick={() => turn(false)}>Turn the agent off</button>
          : <button className="primary" disabled={busy} onClick={() => turn(true)}>Turn on the AI agent (costs money)…</button>
      )}
    </section>
  )
}

function fmt(v: number | null, unit: string) {
  return v == null ? '—' : `${v}${unit ? (unit === '%' ? '%' : ' ' + unit) : ''}`
}

function FlowPanel({ token, runId, side, isManager, running, status, guard, reload, onPatient }: {
  token: string; runId: number; side: 'A' | 'B' | null; isManager: boolean; running: boolean; status: EdStatus | null
  guard: Guard; reload: () => void; onPatient: (runId: number, patientId: string) => void
}) {
  const [flow, setFlow] = useState<Flow | null>(null)
  const [runStatus, setRunStatus] = useState<EdStatus | null>(null)
  const [busy, setBusy] = useState(false)
  const [notice, setNotice] = useState<string | null>(null)
  // On a mirrored day run A is the untouched regular day: actions go to run B.
  const canAct = isManager && running && side !== 'A'

  const load = useCallback(() => {
    guard(() => edApi.flow(token, runId)).then((f) => f && setFlow(f))
    if (side) guard(() => edApi.run(token, runId)).then((r) => r && setRunStatus(r))
  }, [guard, token, runId, side])
  useEffect(() => {
    load()
    if (!running) return
    const timer = setInterval(load, REFRESH_MS)
    return () => clearInterval(timer)
  }, [load, running])

  async function act(action: () => Promise<unknown>, done?: (r: unknown) => void) {
    setBusy(true)
    const result = await guard(action)
    if (result !== undefined) done?.(result)
    setBusy(false)
    reload()
    load()
  }

  function applySuggestion(e: EdEvent) {
    const reason = window.prompt('Reason for opening ' + e.resourceId + ' (it goes into the audit log):',
      'Manager applies the advisor suggestion: ' + (e.detail ?? '').slice(0, 120))
    if (!reason || !e.resourceId) return
    act(() => edApi.openStation(token, e.resourceId!, reason), (r) => {
      const outcome = r as { executed: boolean; message: string }
      setNotice(outcome.executed ? outcome.message : 'Not executed: ' + outcome.message)
    })
  }

  return (
    <div className={side ? `mirror-side side-${side.toLowerCase()}` : undefined}>
      {side && (
        <section className={`card side-title side-title-${side.toLowerCase()}`}>
          <h2>{side === 'A' ? 'Run A · Regular day' : 'Run B · Smart ED'} <span className="muted small">#{runId}</span></h2>
          <p className="small">{policyLabel(runStatus?.policy ?? null)}
            {side === 'A' ? ' · nobody intervenes' : ' · actions by the manager, the advisor or the agent apply here'}</p>
        </section>
      )}
      {side !== 'A' && running && <AgentPanel token={token} isManager={isManager} guard={guard} />}
      {!flow ? <p className="muted center">Loading the ED flow…</p> : (
        <>
          <div className="stats-row">
            <StatCard label="Arrived" value={flow.counts.arrived} />
            <StatCard label="In the ED now" value={flow.counts.inProgress} />
            <StatCard label="Completed (discharged + admitted)" value={flow.counts.completed}
                      hint={`${flow.counts.discharged} discharged, ${flow.counts.admitted} transferred to inpatient care`} />
            <StatCard label="Walked out (not completed)" value={flow.counts.walkedOut} tone={flow.counts.walkedOut ? 'warn' : undefined} />
          </div>

          <section className={`card bottleneck ${flow.bottleneck ? 'has' : ''}`} aria-label="Bottleneck">
            <h2>Bottleneck now {flow.finished && <span className="muted small">(run ended)</span>}</h2>
            {flow.bottleneck
              ? <p><strong>{flow.bottleneck.label}</strong>: {flow.bottleneck.explanation}</p>
              : <p className="muted">Nobody is waiting for a service right now.</p>}
            {flow.openExceptions.length > 0 && (
              <p className="error">Open exception{flow.openExceptions.length > 1 ? 's' : ''}: {flow.openExceptions.join(', ')}. Queue left intact; no eligible alternative.</p>
            )}
          </section>

          <div className="columns">
            <section className="card" aria-label="Stages">
              <h2>Where patients are <span className="muted small">{flow.now.clock}</span></h2>
              <table className="table">
                <thead><tr><th>Stage</th><th className="num">Waiting</th><th className="num">In progress</th>
                  <th className="num">Longest wait</th><th className="num">Avg wait</th></tr></thead>
                <tbody>
                  {flow.stages.map((s) => (
                    <tr key={s.stage} className={s.waiting > 0 && s.stage === flow.bottleneck?.stage ? 'row-warn' : ''}
                        title={s.mainReason ?? undefined}>
                      <td>{s.label} <span className="muted small">· {s.area}{s.kind === 'DELAY' ? ' · no staff needed' : ''}</span>
                        {s.mainReason && s.waiting > 0 && <div className="muted small">{s.mainReason}</div>}</td>
                      <td className="num">{s.kind === 'DELAY' ? '—' : s.waiting}</td>
                      <td className="num">{s.inProgress}</td>
                      <td className="num">{minutes(s.oldestWaitMinutes)}</td>
                      <td className="num">{minutes(s.averageWaitMinutes)}</td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </section>

            <section className="card" aria-label="Resources">
              <h2>Staff and stations</h2>
              {flow.resources.length === 0 && <p className="muted">Resource states are shown while a run is going.</p>}
              {groupByRole(flow.resources).map(([role, list]) => (
                <div key={role} className="resource-group">
                  <h3>{plural(role, list.length)}</h3>
                  <ul className="resources">
                    {list.map((r) => (
                      <li key={r.id} className={`resource state-${r.state.toLowerCase()}`}
                          title={r.qualifications.length ? 'Qualified for: ' + r.qualifications.join(', ').toLowerCase() : undefined}>
                        <div className="resource-name">{r.name}</div>
                        <div className="muted small">{r.role} · {r.id}</div>
                        <div className="small resource-state">{RESOURCE_STATE[r.state]}{r.standby ? ' (standby room)' : ''}</div>
                        {r.busyPatient && (
                          <div className="small resource-patient">
                            With patient <strong>{r.busyPatient}</strong> <LevelBadge level={r.busyPatientLevel} />
                            <div>Stage: {r.busyStageLabel}</div>
                          </div>
                        )}
                        <div className="muted small">Busy {r.utilisationPercent}% of the run so far</div>
                      </li>
                    ))}
                  </ul>
                </div>
              ))}
              {canAct && <AvailabilityControl flow={flow} busy={busy}
                onChange={(id, available, reason) => act(() => edApi.availability(token, id, available, reason),
                  (r) => setNotice((r as { message: string }).message))} />}
              {canAct && side === 'B' && <p className="muted small">A change in staff availability happens to the department, so it
                is applied to both runs and the comparison stays fair.</p>}
            </section>
          </div>

          <section className="card" aria-label="Recommendations and decisions">
            <h2>What the system recommended or did, and why</h2>
            {notice && <p className="notice">{notice}</p>}
            {flow.decisions.length === 0 ? <p className="muted">No recommendations, actions or exceptions yet.</p> : (
              <ol className="decisions">
                {flow.decisions.map((e, i) => (
                  <li key={`${e.minute}-${i}`} className={`decision type-${e.type.toLowerCase()}`}>
                    <span className="feed-time">{clockOf(status, e.minute)}</span>
                    <span className="badge">{DECISION_LABEL[e.type] ?? e.type}</span>
                    <span className="muted small">{e.actor ?? ''}</span>
                    <span>{e.detail}</span>
                    {canAct && e.type === 'SUGGESTION' && e.resourceId && (
                      <button disabled={busy} onClick={() => applySuggestion(e)}>Apply (checks run again)</button>
                    )}
                  </li>
                ))}
              </ol>
            )}
          </section>

          <RecentPatients token={token} runId={runId} guard={guard} live={running} onPatient={onPatient} />
        </>
      )}
    </div>
  )
}

const RESOURCE_STATE: Record<string, string> = {
  FREE: 'Free', BUSY: 'Busy', BUSY_THEN_OFF: 'Busy, goes off after this patient', OFF_SHIFT: 'Off shift', CLOSED: 'Closed',
}

function groupByRole(resources: Flow['resources']): [string, Flow['resources']][] {
  const groups = new Map<string, Flow['resources']>()
  for (const r of resources) groups.set(r.role, [...(groups.get(r.role) ?? []), r])
  return [...groups.entries()]
}

function plural(role: string, n: number) {
  return n === 1 ? role : `${role}s`
}

const DECISION_LABEL: Record<string, string> = {
  SUGGESTION: 'Suggestion', SUGGESTION_BLOCKED: 'Suggestion blocked', ACTION_EXECUTED: 'Action done',
  ACTION_REJECTED: 'Action rejected', REVIEW_REQUESTED: 'For staff review', EXCEPTION: 'Exception',
  EXCEPTION_CLEARED: 'Exception cleared', RESOURCE_GOING_OFF: 'Going off', RESOURCE_UNAVAILABLE: 'Unavailable',
  RESOURCE_AVAILABLE: 'Available', POLICY_NOTE: 'Policy note', AGENT_WAKE: 'AI agent',
}

function clockOf(status: EdStatus | null, minute: number) {
  if (!status?.now) return `+${minute}m`
  const start = status.now.minute
  const [h, m] = status.now.clock.split(':').map(Number)
  const total = ((h * 60 + m + (minute - start)) % 1440 + 1440) % 1440
  return `${String(Math.floor(total / 60)).padStart(2, '0')}:${String(total % 60).padStart(2, '0')}`
}

function StartPanel({ token, status, busy, act }: {
  token: string; status: EdStatus | null; busy: boolean; act: (a: () => Promise<unknown>) => void
}) {
  const [seed, setSeed] = useState('')
  const [traffic, setTraffic] = useState(1.4)
  const [diagnostics, setDiagnostics] = useState<Diagnostics>('SEQUENTIAL')
  const [advisor, setAdvisor] = useState<AdvisorMode>('OFF')
  const [speed, setSpeed] = useState(30)
  const [mirror, setMirror] = useState(true)
  const [mirrorDiagnostics, setMirrorDiagnostics] = useState<Diagnostics>('SMART')
  const [mirrorAdvisor, setMirrorAdvisor] = useState<AdvisorMode>('OFF')
  const running = status?.running ?? false
  return (
    <section className="card simulation" aria-label="ED run controls">
      <h2>ED scenario</h2>
      {!running ? (
        <div className="simulation-controls">
          <label>Traffic
            <select value={traffic} onChange={(e) => setTraffic(Number(e.target.value))}>
              <option value={1.0}>Normal (1.0×)</option>
              <option value={1.4}>Congested (1.4×)</option>
              <option value={1.8}>Heavy (1.8×)</option>
            </select>
          </label>
          <label>{mirror ? 'Run A (regular day): diagnostics' : 'Diagnostics policy'}
            <select value={diagnostics} onChange={(e) => setDiagnostics(e.target.value as Diagnostics)}>
              {(Object.keys(POLICY_LABEL) as Diagnostics[]).map((d) => <option key={d} value={d}>{POLICY_LABEL[d]}</option>)}
            </select>
          </label>
          <label>{mirror ? 'Run A: advisor' : 'Advisor'}
            <select value={advisor} onChange={(e) => setAdvisor(e.target.value as AdvisorMode)}>
              {(Object.keys(ADVISOR_LABEL) as AdvisorMode[]).map((a) => <option key={a} value={a}>{ADVISOR_LABEL[a]}</option>)}
            </select>
          </label>
          <label className="inline checkbox" title="Run B plays the same day, with exactly the same patients, under its own settings, side by side with run A">
            <input type="checkbox" checked={mirror} onChange={(e) => setMirror(e.target.checked)} /> Mirror: run B with the same patients
          </label>
          {mirror && <>
            <label>Run B (Smart ED): diagnostics
              <select value={mirrorDiagnostics} onChange={(e) => setMirrorDiagnostics(e.target.value as Diagnostics)}>
                {(Object.keys(POLICY_LABEL) as Diagnostics[]).map((d) => <option key={d} value={d}>{POLICY_LABEL[d]}</option>)}
              </select>
            </label>
            <label>Run B: advisor
              <select value={mirrorAdvisor} onChange={(e) => setMirrorAdvisor(e.target.value as AdvisorMode)}>
                {(Object.keys(ADVISOR_LABEL) as AdvisorMode[]).map((a) => <option key={a} value={a}>{ADVISOR_LABEL[a]}</option>)}
              </select>
            </label>
          </>}
          <label>Speed (sim min per real min)
            <select value={speed} onChange={(e) => setSpeed(Number(e.target.value))}>
              {[10, 30, 60, 120].map((s) => <option key={s} value={s}>{s}×</option>)}
            </select>
          </label>
          <label>Seed (optional)
            <input inputMode="numeric" placeholder="random" value={seed} onChange={(e) => setSeed(e.target.value.replace(/[^0-9]/g, ''))} />
          </label>
          <button className="primary" disabled={busy} onClick={() => act(() => edApi.start(token,
            { traffic, diagnostics, advisor, speed, ...(seed ? { seed: Number(seed) } : {}),
              ...(mirror ? { mirrorDiagnostics, mirrorAdvisor } : {}) }))}>{mirror ? 'Start runs A and B' : 'Start ED run'}</button>
          <button className="danger" disabled={busy} onClick={() => {
            if (window.confirm('Delete all stored ED runs that have ended, with their patients, stages and events? '
              + 'Comparisons are kept. This cannot be undone.')) act(() => edApi.deleteStoredRuns(token))
          }}>Delete stored runs</button>
        </div>
      ) : (
        <div className="ed-run-buttons">
          <button disabled={busy} onClick={() => act(() => edApi.step(token, 30))}>+30 simulated min</button>
          <button disabled={busy} onClick={() => act(() => edApi.step(token, 120))}>+2 h</button>
          <label className="inline">Speed
            <select value={status?.speed ?? 30} onChange={(e) => act(() => edApi.speed(token, Number(e.target.value)))}>
              {[10, 30, 60, 120].map((s) => <option key={s} value={s}>{s}×</option>)}
            </select>
          </label>
          <button disabled={busy} onClick={() => {
            if (window.confirm('Throw this run away (nothing is stored) and start again from 08:00 with the same settings?'))
              act(() => edApi.restart(token))
          }}>Restart from 08:00</button>
          <button className="danger" disabled={busy} onClick={() => act(() => edApi.stop(token))}>Stop and store the run</button>
        </div>
      )}
      {mirror && !running && <p className="muted small">Run A is the regular day: nobody intervenes. Run B plays the same day with the
        same patients (same seed) under its own settings; the manager's and the agent's actions apply to run B only.</p>}
      <p className="muted small">The day runs 08:00–24:00 simulated; arrivals stop at 20:00. A run is stored when it ends or is stopped,
        and the same seed with the same settings replays it exactly. The clinic simulation is separate and unaffected.</p>
    </section>
  )
}

function AvailabilityControl({ flow, busy, onChange }: {
  flow: Flow; busy: boolean; onChange: (id: string, available: boolean, reason: string) => void
}) {
  const [id, setId] = useState('')
  const r = flow.resources.find((x) => x.id === id)
  const off = r && (r.state === 'OFF_SHIFT' || r.state === 'CLOSED')
  return (
    <div className="availability">
      <label className="inline">Change availability
        <select value={id} onChange={(e) => setId(e.target.value)}>
          <option value="">choose…</option>
          {flow.resources.map((x) => <option key={x.id} value={x.id}>{x.name}, {x.role} ({x.id}) – {RESOURCE_STATE[x.state].toLowerCase()}</option>)}
        </select>
      </label>
      {r && (
        <button disabled={busy} onClick={() => {
          const reason = window.prompt(`Reason for marking ${r.name} (${r.id}) ${off ? 'available' : 'unavailable'}:`, off ? 'Back on shift' : 'Called away')
          if (reason) onChange(r.id, !!off, reason)
        }}>{off ? 'Mark available' : 'Mark unavailable'}</button>
      )}
    </div>
  )
}

function RecentPatients({ token, runId, guard, live, onPatient }: {
  token: string; runId: number; guard: Guard; live: boolean; onPatient: (runId: number, patientId: string) => void
}) {
  const [rows, setRows] = useState<PatientRow[]>([])
  useEffect(() => {
    const load = () => guard(() => edApi.patients(token, runId)).then((r) => r && setRows(r))
    load()
    if (!live) return
    const timer = setInterval(load, REFRESH_MS * 2)
    return () => clearInterval(timer)
  }, [guard, token, runId, live])
  const inEd = rows.filter((r) => r.outcome === 'IN_PROGRESS').sort((a, b) => (b.minutesInEd ?? 0) - (a.minutesInEd ?? 0)).slice(0, 12)
  return (
    <section className="card" aria-label="Patients in the ED">
      <h2>Patients in the ED, longest first <span className="muted small">click one for the journey</span></h2>
      {inEd.length === 0 ? <p className="muted">Nobody in the ED.</p> : (
        <table className="table">
          <thead><tr><th>Patient</th><th>Synthetic priority</th><th>Arrived</th><th>Now</th><th className="num">Time in ED</th></tr></thead>
          <tbody>
            {inEd.map((p) => (
              <tr key={p.patientId}>
                <td><button className="link" onClick={() => onPatient(runId, p.patientId)}>{p.patientId}</button></td>
                <td><LevelBadge level={p.priorityLevel} /></td><td>{p.arrivedAt.clock}</td><td>{p.currentStage ?? '—'}</td>
                <td className="num">{minutes(p.minutesInEd)}</td>
              </tr>
            ))}
          </tbody>
        </table>
      )}
    </section>
  )
}

// ---------------------------------------------------------------------------------------------- journey

const OUTCOME: Record<string, string> = {
  IN_PROGRESS: 'In the ED', DISCHARGED: 'Discharged', ADMITTED: 'Transferred to inpatient care', WALKED_OUT: 'Walked out',
}
const STATUS_LABEL: Record<string, string> = {
  DONE: 'done', IN_SERVICE: 'in progress', WAITING: 'waiting', PENDING: 'blocked by gate', CANCELLED: 'cancelled',
}

type SeverityFilter = 'ALL' | 'URGENT_MOST' | 'URGENT' | 'LESS' | 'L1' | 'L2' | 'L3' | 'L4' | 'L5'
const SEVERITY_LABEL: Record<SeverityFilter, string> = {
  ALL: 'All levels', URGENT_MOST: 'Most urgent (levels 1–2)', URGENT: 'Urgent (level 3)', LESS: 'Less urgent (levels 4–5)',
  L1: 'Level 1 only', L2: 'Level 2 only', L3: 'Level 3 only', L4: 'Level 4 only', L5: 'Level 5 only',
}
const SEVERITY_FILTER: Record<Exclude<SeverityFilter, 'ALL'>, number[]> = {
  URGENT_MOST: [1, 2], URGENT: [3], LESS: [4, 5], L1: [1], L2: [2], L3: [3], L4: [4], L5: [5],
}
type StateFilter = 'ALL' | 'COMPLETED' | 'DISCHARGED' | 'ADMITTED' | 'IN_PROGRESS' | 'WALKED_OUT'
const STATE_LABEL: Record<StateFilter, string> = {
  ALL: 'All patients', COMPLETED: 'Completed (discharged or admitted)', DISCHARGED: 'Completed: discharged',
  ADMITTED: 'Completed: transferred to inpatient care', IN_PROGRESS: 'Not completed: still in the ED',
  WALKED_OUT: 'Not completed: walked out',
}
const STATE_FILTER: Record<Exclude<StateFilter, 'ALL'>, string[]> = {
  COMPLETED: ['DISCHARGED', 'ADMITTED'], DISCHARGED: ['DISCHARGED'], ADMITTED: ['ADMITTED'],
  IN_PROGRESS: ['IN_PROGRESS'], WALKED_OUT: ['WALKED_OUT'],
}

function JourneyView({ token, status, guard, link, onPatient }: {
  token: string; status: EdStatus | null; guard: Guard; link: { runId: number; patientId: string } | null
  onPatient: (runId: number, patientId: string) => void
}) {
  const [runs, setRuns] = useState<RunSummary[]>([])
  const [runId, setRunId] = useState<number | null>(link?.runId ?? status?.runId ?? null)
  const [query, setQuery] = useState('')
  const [severity, setSeverity] = useState<SeverityFilter>('ALL')
  const [state, setState] = useState<StateFilter>('ALL')
  const choosing = useRef(false)
  const [notFound, setNotFound] = useState<string | null>(null)
  const [patients, setPatients] = useState<PatientRow[]>([])
  const [journey, setJourney] = useState<Journey | null>(null)
  const [metrics, setMetrics] = useState<MetricsView | null>(null)
  const patientId = link && link.runId === runId ? link.patientId : null
  const liveRun = status?.running && status.runId === runId

  useEffect(() => { guard(() => edApi.runs(token)).then((r) => r && setRuns(r)) }, [guard, token, status?.runId])
  useEffect(() => { if (runId == null && status?.runId) setRunId(status.runId) }, [runId, status?.runId])
  // Only when the URL points at another patient: the parent re-renders every few seconds with a new
  // link object, and resetting the box then would undo the user's typing.
  const linkRun = link?.runId
  const linkPatient = link?.patientId
  useEffect(() => {
    if (linkRun != null && linkPatient) setRunId(linkRun)
  }, [linkRun, linkPatient])

  useEffect(() => {
    if (runId == null) return
    const load = () => {
      // While the user has the patient list open, keep it still: new arrivals join after they choose.
      guard(() => edApi.patients(token, runId)).then((r) => { if (r && !choosing.current) setPatients(r) })
      guard(() => edApi.metrics(token, runId)).then((m) => m && setMetrics(m))
      if (patientId) guard(() => edApi.journey(token, runId, patientId)).then((j) => setJourney(j ?? null))
    }
    load()
    if (!liveRun) return
    const timer = setInterval(load, REFRESH_MS * 2)
    return () => clearInterval(timer)
  }, [guard, token, runId, patientId, liveRun])

  const q = query.trim().toUpperCase()
  const filtered = patients.filter((p) =>
    (!q || p.patientId.toUpperCase().includes(q))
    && (severity === 'ALL' || SEVERITY_FILTER[severity].includes(p.priorityLevel))
    && (state === 'ALL' || STATE_FILTER[state].includes(p.outcome)))
  const runOptions = [...runs]
  if (status?.runId && !runs.some((r) => r.id === status.runId)) {
    runOptions.unshift({ id: status.runId, mode: 'LIVE', comparisonId: null, seed: status.seed ?? 0, traffic: status.traffic ?? 1,
      policy: status.policy!, status: 'RUNNING', startedAt: '', stoppedAt: null, patients: 0 })
  }
  const chosenShown = patientId != null && filtered.some((p) => p.patientId === patientId)

  /** Opens the typed ID. "26" and "ed-26" both mean ED-0026. */
  function openTyped() {
    if (runId == null) return
    const raw = query.trim().toUpperCase()
    if (!raw) return
    const digits = raw.replace(/^ED-?/, '')
    const id = /^\d+$/.test(digits) ? `ED-${digits.padStart(4, '0')}` : raw
    const found = patients.find((p) => p.patientId === id)
    if (!found) { setNotFound(`No patient ${id} in run #${runId} (yet).`); return }
    setNotFound(null)
    setQuery(found.patientId)
    onPatient(runId, found.patientId)
  }

  return (
    <>
      <section className="card simulation" aria-label="Find a patient">
        <h2>Find a patient journey</h2>
        <div className="simulation-controls journey-filters">
          <label>Run
            <select value={runId ?? ''} onChange={(e) => { setRunId(Number(e.target.value)); setJourney(null) }}>
              {runOptions.map((r) => (
                <option key={r.id} value={r.id}>
                  #{r.id} · {r.mode === 'LIVE' ? 'live' : `comparison ${r.comparisonId}`} · seed {r.seed} · {r.traffic}× · {policyLabel(r.policy)} · {r.status.toLowerCase()}
                </option>
              ))}
            </select>
          </label>
          <label>Severity (synthetic priority)
            <select value={severity} onChange={(e) => setSeverity(e.target.value as SeverityFilter)}>
              {(Object.keys(SEVERITY_LABEL) as SeverityFilter[]).map((k) => <option key={k} value={k}>{SEVERITY_LABEL[k]}</option>)}
            </select>
          </label>
          <label>Status
            <select value={state} onChange={(e) => setState(e.target.value as StateFilter)}>
              {(Object.keys(STATE_LABEL) as StateFilter[]).map((k) => <option key={k} value={k}>{STATE_LABEL[k]}</option>)}
            </select>
          </label>
          <label className="patient-select">Synthetic patient ID ({filtered.length} of {patients.length} match the filters)
            <span className="id-entry">
              <input value={query} placeholder="Type an ID, e.g. ED-0026 or 26, then Enter" list="ed-patient-ids"
                     onFocus={() => { choosing.current = true }} onBlur={() => { choosing.current = false }}
                     onChange={(e) => { setQuery(e.target.value); setNotFound(null) }}
                     onKeyDown={(e) => { if (e.key === 'Enter') openTyped() }} />
              <button className="primary" disabled={runId == null || !query.trim()} onClick={openTyped}>Open</button>
            </span>
            <datalist id="ed-patient-ids">
              {filtered.map((p) => <option key={p.patientId} value={p.patientId} />)}
            </datalist>
          </label>
        </div>
        {notFound && <p className="error small">{notFound}</p>}
        {patientId && !chosenShown && filtered.length > 0 && (
          <p className="muted small">The patient shown below ({patientId}) is outside these filters.</p>
        )}
      </section>

      {journey && patientId ? <JourneyDetail journey={journey} /> : <p className="muted center">Pick a patient to see their journey.</p>}
      {metrics && <RunMetricsPanel metrics={metrics} />}
      {runId != null && <Findings token={token} runId={runId} guard={guard} />}
    </>
  )
}

function JourneyDetail({ journey: j }: { journey: Journey }) {
  const start = j.arrivedAt.minute
  const end = j.departedAt?.minute ?? start + j.minutesInEdSoFar
  const span = Math.max(1, end - start)
  const pct = (m: number) => `${((m - start) / span) * 100}%`
  return (
    <>
      <section className="card" aria-label="Journey summary">
        <h2>{j.patientId} <span className={`badge outcome-${j.outcome.toLowerCase()}`}>{OUTCOME[j.outcome]}</span>
           <LevelBadge level={j.priorityLevel} />
          <span className="muted small"> · route: {j.pathwayLabel}</span></h2>
        <div className="stats-row">
          <StatCard label={j.lengthOfStayMinutes != null ? 'Total time in the ED' : j.outcome === 'WALKED_OUT' ? 'Time before walking out' : 'Time in the ED so far'}
                    value={minutes(j.lengthOfStayMinutes ?? j.minutesInEdSoFar)} />
          <StatCard label="Arrival to triage" value={minutes(j.arrivalToTriageMinutes)} />
          <StatCard label="Arrival to first clinician" value={minutes(j.arrivalToFirstClinicianMinutes)} />
          <StatCard label="Waiting for staff or rooms" value={minutes(j.totalWaitMinutes)} tone={j.totalWaitMinutes > 60 ? 'warn' : undefined} />
          <StatCard label="Being served" value={minutes(j.totalServiceMinutes)} />
          <StatCard label="Results / bed" value={minutes(j.totalResultOrBedMinutes)} />
        </div>
        <p className="muted small">Arrived {j.arrivedAt.clock}{j.departedAt ? `, left ${j.departedAt.clock}` : ''}.
          {j.currentStage && <> Now: {j.currentStage}.</>} {j.note}</p>

        <div className="timeline" aria-label="Timeline">
          {j.stages.filter((s) => s.readyAt).map((s) => {
            const ready = s.readyAt!.minute
            const startAt = s.startedAt?.minute ?? end
            const endAt = s.endedAt?.minute ?? end
            return (
              <div key={s.stage} className="timeline-row" title={`${s.label}: ${STATUS_LABEL[s.status]}`}>
                <span className="timeline-label small">{s.label}</span>
                <span className="timeline-track">
                  {startAt > ready && s.kind === 'SERVICE' && (
                    <span className="seg wait" style={{ left: pct(ready), width: `calc(${pct(startAt)} - ${pct(ready)})` }} />
                  )}
                  {s.startedAt && (
                    <span className={`seg ${s.kind === 'DELAY' ? 'delay' : 'service'}`}
                          style={{ left: pct(startAt), width: `max(2px, calc(${pct(endAt)} - ${pct(startAt)}))` }} />
                  )}
                </span>
              </div>
            )
          })}
          <div className="timeline-legend small muted">
            <span><i className="seg wait" /> waiting for staff/room</span>
            <span><i className="seg service" /> being served</span>
            <span><i className="seg delay" /> waiting for results or a bed</span>
            <span>{j.arrivedAt.clock} → {j.departedAt?.clock ?? 'now'}</span>
          </div>
        </div>
      </section>

      <div className="columns">
        <section className="card" aria-label="Time per area">
          <h2>Time per area</h2>
          <table className="table">
            <thead><tr><th>Area</th><th className="num">Waiting</th><th className="num">Served</th><th className="num">Results / bed</th><th className="num">Total</th></tr></thead>
            <tbody>
              {j.byArea.map((a) => (
                <tr key={a.area}><td>{a.area}</td><td className="num">{minutes(a.waitMinutes)}</td><td className="num">{minutes(a.serviceMinutes)}</td>
                  <td className="num">{minutes(a.resultOrBedMinutes)}</td>
                  <td className="num"><strong>{minutes(a.waitMinutes + a.serviceMinutes + a.resultOrBedMinutes)}</strong></td></tr>
              ))}
            </tbody>
          </table>
        </section>
        <section className="card" aria-label="Next step">
          <h2>Next step</h2>
          <p className={j.next.known ? '' : 'uncertain'}>{j.next.known ? '' : 'Not known yet. '}{j.next.note}</p>
          {j.next.stages.length > 0 && <ul className="small">{j.next.stages.map((s) => <li key={s}>{s}</li>)}</ul>}
        </section>
      </div>

      <section className="card" aria-label="Stages">
        <h2>Every stage</h2>
        <table className="table journey">
          <thead><tr><th>Stage</th><th>Status</th><th>Queued</th><th>Started</th><th>Ended</th><th className="num">Wait</th>
            <th className="num">Duration</th><th>Who / where</th><th>Why it waited</th></tr></thead>
          <tbody>
            {j.stages.map((s) => (
              <tr key={s.stage} className={s.status === 'WAITING' ? 'row-warn' : s.status === 'PENDING' || s.status === 'CANCELLED' ? 'row-muted' : ''}>
                <td>{s.label}<div className="muted small">{s.area}</div></td>
                <td>{STATUS_LABEL[s.status]}{s.status === 'PENDING' && s.prerequisites.length > 0 &&
                  <div className="muted small">after {s.prerequisites.join(', ')}</div>}</td>
                <td>{s.readyAt?.clock ?? '—'}</td><td>{s.startedAt?.clock ?? '—'}</td><td>{s.endedAt?.clock ?? '—'}</td>
                <td className="num">{s.kind === 'DELAY' ? '—' : minutes(s.waitMinutes)}</td>
                <td className="num">{minutes(s.serviceMinutes)}</td>
                <td className="small">{[s.staffName ?? s.staffId, s.stationName ?? s.stationId].filter(Boolean).map((x) => <div key={x}>{x}</div>)}
                  {!s.staffId && !s.stationId && (s.kind === 'DELAY' ? 'No staff needed' : '—')}</td>
                <td className="small">{s.delayReason ?? ''}</td>
              </tr>
            ))}
          </tbody>
        </table>
        {j.events.length > 0 && (
          <ul className="small journey-events">{j.events.map((e, i) => <li key={i}><strong>{e.type.replace(/_/g, ' ').toLowerCase()}</strong> · {e.detail}</li>)}</ul>
        )}
      </section>
    </>
  )
}

function RunMetricsPanel({ metrics: m }: { metrics: MetricsView }) {
  const rows: [string, (x: MetricsView['all']) => ReactNode][] = [
    ['Arrival to triage', (x) => stat(x.arrivalToTriage)],
    ['Arrival to first clinician', (x) => stat(x.arrivalToFirstClinician)],
    ['Length of stay, completed visits', (x) => stat(x.lengthOfStay)],
    ['Completed / walked out / still in the ED', (x) => `${x.counts.completed} / ${x.counts.walkedOut} / ${x.counts.inProgress} of ${x.counts.arrived}`],
  ]
  return (
    <section className="card" aria-label="Run metrics">
      <h2>This run, in simulated minutes <span className="muted small">at {m.at.clock}{m.live ? ' (live)' : ''}</span></h2>
      <table className="table">
        <thead><tr><th /><th>All patients</th>{Object.keys(m.slices).map((k) => <th key={k}>{k}</th>)}</tr></thead>
        <tbody>
          {rows.map(([label, f]) => (
            <tr key={label}><td>{label}</td><td>{f(m.all)}</td>{Object.values(m.slices).map((s, i) => <td key={i} className="small">{f(s)}</td>)}</tr>
          ))}
        </tbody>
      </table>
      <h2 className="spaced">Wait and service per stage</h2>
      <table className="table">
        <thead><tr><th>Stage</th><th>Wait</th><th>Service</th><th className="num">Still waiting</th></tr></thead>
        <tbody>{m.all.stages.map((s) => (
          <tr key={s.stage}><td>{s.label}</td><td className="small">{stat(s.waitMinutes)}</td><td className="small">{stat(s.serviceMinutes)}</td>
            <td className="num">{s.stillWaiting}</td></tr>))}</tbody>
      </table>
      <p className="muted small">Walkouts: {m.all.walkoutRate}. Synthetic targets (not clinical): {m.all.targets.map((t) =>
        `${t.name} > ${t.syntheticMinutes} min: ${t.violations} of ${t.denominator}`).join('; ')}. A median needs 5 values and a p90 20.</p>
    </section>
  )
}

/** Downloads rows as a CSV file Excel opens correctly (UTF-8 with BOM, quoted where needed). */
function downloadCsv(filename: string, header: string[], rows: (string | number | null | undefined)[][]) {
  const cell = (v: string | number | null | undefined) => {
    const t = v == null ? '' : String(v)
    return /[",\n\r]/.test(t) ? `"${t.replace(/"/g, '""')}"` : t
  }
  const text = [header, ...rows].map((r) => r.map(cell).join(',')).join('\r\n')
  const url = URL.createObjectURL(new Blob(['﻿' + text], { type: 'text/csv;charset=utf-8' }))
  const a = document.createElement('a')
  a.href = url
  a.download = filename
  a.click()
  URL.revokeObjectURL(url)
}

// ---------------------------------------------------------------------------------------------- run summary

type SortKey = 'patientId' | 'priorityLevel' | 'outcome' | 'arrived' | 'timeInEdMinutes' | 'waitMinutes' | 'serviceMinutes'
  | 'resultOrBedMinutes' | 'arrivalToTriageMinutes' | 'arrivalToFirstClinicianMinutes'

const SORT_VALUE: Record<SortKey, (r: PatientTotals) => number | string> = {
  patientId: (r) => r.patientId, priorityLevel: (r) => r.priorityLevel, outcome: (r) => OUTCOME[r.outcome],
  arrived: (r) => r.arrivedAt.minute, timeInEdMinutes: (r) => r.timeInEdMinutes, waitMinutes: (r) => r.waitMinutes,
  serviceMinutes: (r) => r.serviceMinutes, resultOrBedMinutes: (r) => r.resultOrBedMinutes,
  arrivalToTriageMinutes: (r) => r.arrivalToTriageMinutes ?? -1,
  arrivalToFirstClinicianMinutes: (r) => r.arrivalToFirstClinicianMinutes ?? -1,
}

/** Totals for one run: waiting, being served, results or bed, per patient, per stage and per area. */
function SummaryView({ token, status, guard, onPatient }: {
  token: string; status: EdStatus | null; guard: Guard; onPatient: (runId: number, patientId: string) => void
}) {
  const [runs, setRuns] = useState<RunSummary[]>([])
  const [runId, setRunId] = useState<number | null>(status?.runId ?? null)
  const [severity, setSeverity] = useState<SeverityFilter>('ALL')
  const [state, setState] = useState<StateFilter>('ALL')
  const [summary, setSummary] = useState<RunSummaryView | null>(null)
  const [sort, setSort] = useState<{ key: SortKey; desc: boolean }>({ key: 'waitMinutes', desc: true })
  const liveRun = status?.running && status.runId === runId

  useEffect(() => { guard(() => edApi.runs(token)).then((r) => r && setRuns(r)) }, [guard, token, status?.runId])
  useEffect(() => { if (runId == null && status?.runId) setRunId(status.runId) }, [runId, status?.runId])
  useEffect(() => {
    if (runId == null) return
    const levels = severity === 'ALL' ? [] : SEVERITY_FILTER[severity]
    const outcomes = state === 'ALL' ? [] : STATE_FILTER[state]
    const load = () => guard(() => edApi.summary(token, runId, levels, outcomes)).then((s) => s && setSummary(s))
    load()
    if (!liveRun) return
    const timer = setInterval(load, REFRESH_MS * 2)
    return () => clearInterval(timer)
  }, [guard, token, runId, severity, state, liveRun])

  const runOptions = [...runs]
  if (status?.runId && !runs.some((r) => r.id === status.runId)) {
    runOptions.unshift({ id: status.runId, mode: 'LIVE', comparisonId: null, seed: status.seed ?? 0, traffic: status.traffic ?? 1,
      policy: status.policy!, status: 'RUNNING', startedAt: '', stoppedAt: null, patients: 0 })
  }
  const rows = summary ? [...summary.rows].sort((a, b) => {
    const x = SORT_VALUE[sort.key](a), y = SORT_VALUE[sort.key](b)
    const c = typeof x === 'number' && typeof y === 'number' ? x - y : String(x).localeCompare(String(y))
    return sort.desc ? -c : c
  }) : []
  const th = (key: SortKey, label: string, num = true) => (
    <th className={`${num ? 'num' : ''} sortable`} onClick={() => setSort({ key, desc: sort.key === key ? !sort.desc : num })}>
      {label}{sort.key === key ? (sort.desc ? ' ▼' : ' ▲') : ''}
    </th>
  )
  const hours = (m: number) => m >= 120 ? ` (${(m / 60).toFixed(1)} h)` : ''

  return (
    <>
      <section className="card simulation" aria-label="Summary filters">
        <h2>Run summary {summary && <span className="muted small">at {summary.at.clock}{liveRun ? ' (live, updating)' : ''}</span>}</h2>
        {summary && summary.patients > 0 && (
          <div className="export-buttons">
            <span className="muted small">Export to CSV (synthetic data, with the filters above):</span>
            <button onClick={() => exportCsv('patients')}>Per patient</button>
            <button onClick={() => exportCsv('stages')}>Per stage</button>
            <button onClick={() => exportCsv('areas')}>Per area</button>
          </div>
        )}
        <div className="simulation-controls journey-filters">
          <label>Run
            <select value={runId ?? ''} onChange={(e) => setRunId(Number(e.target.value))}>
              {runOptions.map((r) => (
                <option key={r.id} value={r.id}>
                  #{r.id} · {r.mode === 'LIVE' ? 'live' : `comparison ${r.comparisonId}`} · seed {r.seed} · {r.traffic}× · {policyLabel(r.policy)} · {r.status.toLowerCase()}
                </option>
              ))}
            </select>
          </label>
          <label>Severity (synthetic priority)
            <select value={severity} onChange={(e) => setSeverity(e.target.value as SeverityFilter)}>
              {(Object.keys(SEVERITY_LABEL) as SeverityFilter[]).map((k) => <option key={k} value={k}>{SEVERITY_LABEL[k]}</option>)}
            </select>
          </label>
          <label>Status
            <select value={state} onChange={(e) => setState(e.target.value as StateFilter)}>
              {(Object.keys(STATE_LABEL) as StateFilter[]).map((k) => <option key={k} value={k}>{STATE_LABEL[k]}</option>)}
            </select>
          </label>
        </div>
      </section>

      {!summary ? <p className="muted center">{runId ? 'Loading…' : 'Start an ED run first.'}</p> : summary.patients === 0
        ? <p className="muted center">No patient matches these filters.</p> : (
        <>
          <div className="stats-row">
            <StatCard label={`Patients: ${summary.completed} completed · ${summary.walkedOut} walked out · ${summary.stillInEd} still in the ED`}
                      value={summary.patients} />
            <StatCard label={`Total time in the ED${hours(summary.totalTimeInEdMinutes)} · average ${minutes(summary.averageTimeInEdMinutes)} per patient`}
                      value={minutes(summary.totalTimeInEdMinutes)} />
            <StatCard label={`Total waiting for staff or rooms${hours(summary.totalWaitMinutes)} · average ${minutes(summary.averageWaitMinutes)} per patient`}
                      value={minutes(summary.totalWaitMinutes)} tone={summary.totalWaitMinutes > 0 ? 'warn' : undefined} />
            <StatCard label={`Total being served${hours(summary.totalServiceMinutes)} · average ${minutes(summary.averageServiceMinutes)} per patient`}
                      value={minutes(summary.totalServiceMinutes)} />
            <StatCard label={`Total waiting for results or a bed${hours(summary.totalResultOrBedMinutes)}`} value={minutes(summary.totalResultOrBedMinutes)} />
          </div>

          <div className="stack">
            <section className="card" aria-label="Per stage">
              <h2>Per stage</h2>
              <table className="table">
                <thead><tr><th>Stage</th><th className="num">Patients</th><th className="num">Total wait</th><th className="num">Avg wait</th>
                  <th className="num">Longest wait</th><th className="num">Total service</th><th className="num">Avg service</th>
                  <th className="num">Waiting now</th></tr></thead>
                <tbody>
                  {summary.stages.map((s) => (
                    <tr key={s.stage}>
                      <td>{s.label}<div className="muted small">{s.area}{s.kind === 'DELAY' ? ' · results or bed, no staff' : ''}</div></td>
                      <td className="num">{s.patients}</td>
                      <td className="num">{s.kind === 'DELAY' ? '—' : minutes(s.totalWaitMinutes)}</td>
                      <td className="num">{s.kind === 'DELAY' ? '—' : minutes(s.averageWaitMinutes)}</td>
                      <td className="num">{s.kind === 'DELAY' ? '—' : minutes(s.longestWaitMinutes)}</td>
                      <td className="num">{minutes(s.totalServiceMinutes)}</td>
                      <td className="num">{minutes(s.averageServiceMinutes)}</td>
                      <td className="num">{s.kind === 'DELAY' ? '—' : s.waitingNow}</td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </section>
            <section className="card" aria-label="Per area">
              <h2>Per area</h2>
              <table className="table">
                <thead><tr><th>Area</th><th className="num">Patients</th><th className="num">Waiting</th><th className="num">Served</th>
                  <th className="num">Results / bed</th><th className="num">Total</th></tr></thead>
                <tbody>
                  {summary.areas.map((a) => (
                    <tr key={a.area}><td>{a.area}</td><td className="num">{a.patients}</td><td className="num">{minutes(a.waitMinutes)}</td>
                      <td className="num">{minutes(a.serviceMinutes)}</td><td className="num">{minutes(a.resultOrBedMinutes)}</td>
                      <td className="num"><strong>{minutes(a.waitMinutes + a.serviceMinutes + a.resultOrBedMinutes)}</strong></td></tr>
                  ))}
                </tbody>
              </table>
            </section>
          </div>

          <section className="card" aria-label="Per patient">
            <h2>Per patient <span className="muted small">click a column to sort · click an ID for the full journey</span></h2>
            <div className="table-scroll">
              <table className="table">
                <thead><tr>
                  {th('patientId', 'Patient', false)}{th('priorityLevel', 'Severity', false)}{th('outcome', 'Status', false)}
                  {th('arrived', 'Arrived', false)}<th>Left</th>
                  {th('timeInEdMinutes', 'Time in ED')}{th('waitMinutes', 'Waiting')}{th('serviceMinutes', 'Served')}
                  {th('resultOrBedMinutes', 'Results / bed')}{th('arrivalToTriageMinutes', 'To triage')}
                  {th('arrivalToFirstClinicianMinutes', 'To first clinician')}
                </tr></thead>
                <tbody>
                  {rows.map((r) => (
                    <tr key={r.patientId}>
                      <td><button className="link" onClick={() => runId != null && onPatient(runId, r.patientId)}>{r.patientId}</button></td>
                      <td><LevelBadge level={r.priorityLevel} /></td>
                      <td className="small">{OUTCOME[r.outcome]}{r.stillInEd && r.currentStage ? <div className="muted">{r.currentStage}</div> : null}</td>
                      <td>{r.arrivedAt.clock}</td><td>{r.departedAt?.clock ?? '—'}</td>
                      <td className="num">{minutes(r.timeInEdMinutes)}{r.stillInEd ? ' so far' : ''}</td>
                      <td className="num">{minutes(r.waitMinutes)}</td>
                      <td className="num">{minutes(r.serviceMinutes)}</td>
                      <td className="num">{minutes(r.resultOrBedMinutes)}</td>
                      <td className="num">{minutes(r.arrivalToTriageMinutes)}</td>
                      <td className="num">{minutes(r.arrivalToFirstClinicianMinutes)}</td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          </section>
          <p className="muted small">{summary.note}</p>
        </>
      )}
    </>
  )

  function exportCsv(kind: 'patients' | 'stages' | 'areas') {
    if (!summary || runId == null) return
    const run = runOptions.find((r) => r.id === runId)
    const context = [runId, run?.seed ?? '', run?.traffic ?? '', run ? policyLabel(run.policy) : '', summary.at.clock,
      SEVERITY_LABEL[severity], STATE_LABEL[state]]
    const contextHeader = ['run_id', 'seed', 'traffic', 'policy', 'simulated_time', 'severity_filter', 'status_filter']
    const name = `ed-run-${runId}-${kind}-${summary.at.clock.replace(':', '')}.csv`
    if (kind === 'patients') {
      downloadCsv(name, [...contextHeader, 'patient_id', 'priority_level', 'status', 'current_stage', 'arrived', 'left',
        'time_in_ed_min', 'still_in_ed', 'waiting_min', 'served_min', 'results_or_bed_min', 'arrival_to_triage_min',
        'arrival_to_first_clinician_min'],
      rows.map((r) => [...context, r.patientId, r.priorityLevel, OUTCOME[r.outcome], r.currentStage, r.arrivedAt.clock,
        r.departedAt?.clock, r.timeInEdMinutes, r.stillInEd ? 'yes' : 'no', r.waitMinutes, r.serviceMinutes,
        r.resultOrBedMinutes, r.arrivalToTriageMinutes, r.arrivalToFirstClinicianMinutes]))
    } else if (kind === 'stages') {
      downloadCsv(name, [...contextHeader, 'stage', 'area', 'kind', 'patients', 'total_wait_min', 'avg_wait_min',
        'longest_wait_min', 'total_service_min', 'avg_service_min', 'waiting_now'],
      summary.stages.map((st) => [...context, st.label, st.area, st.kind === 'DELAY' ? 'results or bed (no staff)' : 'service',
        st.patients, st.kind === 'DELAY' ? '' : st.totalWaitMinutes, st.kind === 'DELAY' ? '' : st.averageWaitMinutes,
        st.kind === 'DELAY' ? '' : st.longestWaitMinutes, st.totalServiceMinutes, st.averageServiceMinutes,
        st.kind === 'DELAY' ? '' : st.waitingNow]))
    } else {
      downloadCsv(name, [...contextHeader, 'area', 'patients', 'waiting_min', 'served_min', 'results_or_bed_min', 'total_min'],
        summary.areas.map((ar) => [...context, ar.area, ar.patients, ar.waitMinutes, ar.serviceMinutes, ar.resultOrBedMinutes,
          ar.waitMinutes + ar.serviceMinutes + ar.resultOrBedMinutes]))
    }
  }
}

// ---------------------------------------------------------------------------------------------- two runs

function signed(v: number | null, unit = '') {
  if (v == null) return '—'
  const t = Number.isInteger(v) ? String(Math.abs(v)) : Math.abs(v).toFixed(1)
  return `${v > 0 ? '+' : v < 0 ? '−' : '±'}${t}${unit ? ' ' + unit : ''}`
}

function deltaClass(v: number | null, lowerIsBetter: boolean | null) {
  if (v == null || v === 0 || lowerIsBetter == null) return ''
  return (lowerIsBetter ? v < 0 : v > 0) ? 'delta-good' : 'delta-bad'
}

function MeasureTable({ title, measures, pair, note }: { title: string; measures: PairMeasure[]; pair: RunPair; note?: string }) {
  if (measures.length === 0) return null
  return (
    <section className="card" aria-label={title}>
      <h2>{title}</h2>
      <table className="table">
        <thead><tr><th>Measure</th><th className="num">Run A #{pair.a.runId}</th><th className="num">Run B #{pair.b.runId}</th>
          <th className="num">Difference (B − A)</th></tr></thead>
        <tbody>
          {measures.map((m) => (
            <tr key={m.label}><td>{m.label}</td>
              <td className="num">{fmt(m.a, m.unit)}</td>
              <td className="num">{fmt(m.b, m.unit)}</td>
              <td className={`num ${deltaClass(m.difference, m.lowerIsBetter)}`}>{signed(m.difference, m.unit)}</td></tr>
          ))}
        </tbody>
      </table>
      {note && <p className="muted small">{note}</p>}
    </section>
  )
}

function ActionList({ actions }: { actions: PairAction[] }) {
  if (actions.length === 0) return <p className="muted small">No actions by a manager, the agent or the advisor.</p>
  return (
    <ul className="pair-actions">
      {actions.map((x, i) => (
        <li key={i}><span className="muted">{x.at.clock}</span> <strong>{x.actor}</strong> · {x.type.toLowerCase().replace(/_/g, ' ')}
          {x.resourceId ? ` · ${x.resourceId}` : ''}<div className="small">{x.detail}</div></li>
      ))}
    </ul>
  )
}

/** Two runs side by side. Same seed, traffic and configuration means identical patients. */
function PairView({ token, status, guard, onPatient }: {
  token: string; status: EdStatus | null; guard: Guard; onPatient: (runId: number, patientId: string) => void
}) {
  const [runs, setRuns] = useState<RunSummary[]>([])
  const [a, setA] = useState<number | null>(null)
  const [b, setB] = useState<number | null>(null)
  const [pair, setPair] = useState<RunPair | null>(null)
  const [onlyDiffering, setOnlyDiffering] = useState(true)

  useEffect(() => {
    guard(() => edApi.runs(token)).then((r) => {
      if (!r) return
      setRuns(r)
      if (r.length >= 2) {
        // Default: the newest run against the newest earlier run with the same patients, if there is one.
        const newest = r[0]
        const same = r.slice(1).filter((x) => x.seed === newest.seed && x.traffic === newest.traffic)
        const twin = same.find((x) => x.mode === 'LIVE') ?? same[0] ?? r[1]
        setB((v) => v ?? newest.id)
        setA((v) => v ?? twin.id)
      }
    })
  }, [guard, token, status?.runId])

  const live = status?.running && (status.runId === a || status.runId === b)
  useEffect(() => {
    if (a == null || b == null || a === b) { setPair(null); return }
    const load = () => guard(() => edApi.pair(token, a, b)).then((p) => p && setPair(p))
    load()
    if (!live) return
    const timer = setInterval(load, REFRESH_MS * 2)
    return () => clearInterval(timer)
  }, [guard, token, a, b, live])

  const label = (r: RunSummary) =>
    `#${r.id} · ${r.mode === 'LIVE' ? 'live' : `comparison ${r.comparisonId}`} · seed ${r.seed} · ${r.traffic}× · ${policyLabel(r.policy)} · ${r.status.toLowerCase()}`
  const patients = pair ? pair.patients.filter((p) => !onlyDiffering || p.differs) : []
  const outcome = (o: string | null, still: boolean, t: number | null) =>
    o == null ? 'not arrived yet' : `${OUTCOME[o]} · ${minutes(t)}${still ? ' so far' : ''}`

  return (
    <>
      <section className="card simulation" aria-label="Choose two runs">
        <h2>Two runs side by side</h2>
        <div className="simulation-controls journey-filters">
          <label>Run A (baseline)
            <select value={a ?? ''} onChange={(e) => setA(Number(e.target.value))}>
              <option value="" disabled>Choose a run…</option>
              {runs.map((r) => <option key={r.id} value={r.id}>{label(r)}</option>)}
            </select>
          </label>
          <label>Run B (compared with A)
            <select value={b ?? ''} onChange={(e) => setB(Number(e.target.value))}>
              <option value="" disabled>Choose a run…</option>
              {runs.map((r) => <option key={r.id} value={r.id}>{label(r)}</option>)}
            </select>
          </label>
        </div>
        <p className="muted small">Pick two runs with the same seed and traffic to compare the same patients, e.g. one with
          the agent acting and one with the advisor off. Differences are run B minus run A.</p>
      </section>

      {runs.length < 2 ? <p className="muted center">Store at least two runs first (start a run and stop it, twice).</p>
        : a === b ? <p className="muted center">Choose two different runs.</p>
        : !pair ? <p className="muted center">Loading…</p> : (
        <>
          <section className="card" aria-label="Are they comparable">
            <h2>{pair.sameInputs ? 'Same patients in both runs' : 'Different patients'}{' '}
              <span className={`badge ${pair.sameInputs ? 'status-normal' : 'status-warning'}`}>{pair.sameInputs ? 'paired' : 'not paired'}</span></h2>
            <p className="small">Run A: #{pair.a.runId} · seed {pair.a.seed} · {pair.a.traffic}× · {policyLabel(pair.a.policy)} · at {pair.a.now?.clock}
              <br />Run B: #{pair.b.runId} · seed {pair.b.seed} · {pair.b.traffic}× · {policyLabel(pair.b.policy)} · at {pair.b.now?.clock}</p>
            <p className="small"><strong>What differs in the settings:</strong>{' '}
              {pair.differences.length === 0 ? 'nothing; any difference below comes from actions taken during the runs.' : pair.differences.join(' · ')}</p>
            {pair.warnings.map((w) => <p key={w} className="error small">{w}</p>)}
          </section>

          <section className="card" aria-label="Totals">
            <h2>Totals</h2>
            <table className="table">
              <thead><tr><th>Measure</th><th className="num">Run A #{pair.a.runId}</th><th className="num">Run B #{pair.b.runId}</th>
                <th className="num">Difference (B − A)</th></tr></thead>
              <tbody>
                {pair.measures.map((m) => (
                  <tr key={m.label}><td>{m.label}</td>
                    <td className="num">{m.a == null ? '—' : `${m.a}${m.unit ? ' ' + m.unit : ''}`}</td>
                    <td className="num">{m.b == null ? '—' : `${m.b}${m.unit ? ' ' + m.unit : ''}`}</td>
                    <td className={`num ${deltaClass(m.difference, m.lowerIsBetter)}`}>{signed(m.difference, m.unit)}</td></tr>
                ))}
              </tbody>
            </table>
            <p className="muted small">Green: better in run B. Red: worse in run B. Uncoloured: neither better nor worse.</p>
          </section>

          <MeasureTable title="Patients completed through the day" measures={pair.throughput} pair={pair} />
          <MeasureTable title="Staff and rooms used" measures={pair.resources} pair={pair}
            note="On duty: available to work (shift changes and availability actions included). Busy: with a patient. Fewer hours on duty for the same or better results means fewer resources." />

          <section className="card" aria-label="Stages">
            <h2>Per stage</h2>
            <table className="table">
              <thead><tr><th>Stage</th><th className="num">Patients A / B</th><th className="num">Avg wait A</th><th className="num">Avg wait B</th>
                <th className="num">Difference</th><th className="num">Longest wait A / B</th><th className="num">Waiting now A / B</th></tr></thead>
              <tbody>
                {pair.stages.map((s) => {
                  const d = s.averageWaitA != null && s.averageWaitB != null ? Math.round((s.averageWaitB - s.averageWaitA) * 10) / 10 : null
                  return (
                    <tr key={s.stage}><td>{s.label}<div className="muted small">{s.area}</div></td>
                      <td className="num">{s.patientsA} / {s.patientsB}</td>
                      <td className="num">{minutes(s.averageWaitA)}</td><td className="num">{minutes(s.averageWaitB)}</td>
                      <td className={`num ${deltaClass(d, true)}`}>{s.averageWaitA == null ? '—' : signed(d, 'min')}</td>
                      <td className="num">{s.longestWaitA == null ? '—' : `${minutes(s.longestWaitA)} / ${minutes(s.longestWaitB)}`}</td>
                      <td className="num">{s.averageWaitA == null ? '—' : `${s.waitingNowA} / ${s.waitingNowB}`}</td></tr>
                  )
                })}
              </tbody>
            </table>
          </section>

          <div className="columns">
            <section className="card" aria-label="Actions in run A"><h2>Actions in run A #{pair.a.runId}</h2><ActionList actions={pair.actionsA} /></section>
            <section className="card" aria-label="Actions in run B"><h2>Actions in run B #{pair.b.runId}</h2><ActionList actions={pair.actionsB} /></section>
          </div>

          {pair.sameInputs && (
            <section className="card" aria-label="Per patient">
              <h2>Per patient <span className="muted small">{pair.patients.filter((p) => p.differs).length} of {pair.patients.length} patients
                went differently</span></h2>
              <label className="inline small"><input type="checkbox" checked={onlyDiffering} onChange={(e) => setOnlyDiffering(e.target.checked)} />
                {' '}Only patients whose journey differs</label>
              {patients.length === 0 ? <p className="muted small">Every patient went exactly the same way in both runs.</p> : (
                <div className="table-scroll">
                  <table className="table">
                    <thead><tr><th>Patient</th><th>Severity</th><th>Run A</th><th>Run B</th><th className="num">Waiting A</th>
                      <th className="num">Waiting B</th><th className="num">Difference</th><th className="num">To first clinician A / B</th></tr></thead>
                    <tbody>
                      {patients.map((p) => (
                        <tr key={p.patientId}>
                          <td>{p.patientId}<div className="small">
                            {pair.a.runId != null && p.outcomeA && <button className="link" onClick={() => onPatient(pair.a.runId!, p.patientId)}>journey A</button>}
                            {' '}{pair.b.runId != null && p.outcomeB && <button className="link" onClick={() => onPatient(pair.b.runId!, p.patientId)}>journey B</button>}
                          </div></td>
                          <td><LevelBadge level={p.priorityLevel} /></td>
                          <td className="small">{outcome(p.outcomeA, p.stillInEdA, p.timeInEdA)}</td>
                          <td className="small">{outcome(p.outcomeB, p.stillInEdB, p.timeInEdB)}</td>
                          <td className="num">{minutes(p.waitA)}</td><td className="num">{minutes(p.waitB)}</td>
                          <td className={`num ${deltaClass(p.waitDifference, true)}`}>{signed(p.waitDifference, 'min')}</td>
                          <td className="num">{minutes(p.toFirstClinicianA)} / {minutes(p.toFirstClinicianB)}</td>
                        </tr>
                      ))}
                    </tbody>
                  </table>
                </div>
              )}
            </section>
          )}
          <p className="muted small">{pair.note}</p>
        </>
      )}
    </>
  )
}

// ---------------------------------------------------------------------------------------------- comparison

function CompareView({ token, isManager, guard }: { token: string; isManager: boolean; guard: Guard }) {
  const [seedCount, setSeedCount] = useState(10)
  const [firstSeed, setFirstSeed] = useState(1)
  const [levels, setLevels] = useState<number[]>([1.0, 1.4])
  const [baseline, setBaseline] = useState<{ d: Diagnostics; a: AdvisorMode }>({ d: 'SEQUENTIAL', a: 'OFF' })
  const [candidate, setCandidate] = useState<{ d: Diagnostics; a: AdvisorMode }>({ d: 'PARALLEL', a: 'OFF' })
  const [result, setResult] = useState<StoredComparison | null>(null)
  const [past, setPast] = useState<ListedComparison[]>([])
  const [busy, setBusy] = useState(false)

  useEffect(() => { guard(() => edApi.comparisons(token)).then((r) => r && setPast(r)) }, [guard, token, result?.id])

  async function run() {
    setBusy(true)
    const r = await guard(() => edApi.compare(token, { seedCount, firstSeed, trafficLevels: levels,
      baselineDiagnostics: baseline.d, baselineAdvisor: baseline.a, candidateDiagnostics: candidate.d, candidateAdvisor: candidate.a }))
    if (r) setResult(r)
    setBusy(false)
  }

  const toggle = (l: number) => setLevels(levels.includes(l) ? levels.filter((x) => x !== l) : [...levels, l].sort())
  const policyPicker = (value: { d: Diagnostics; a: AdvisorMode }, set: (v: { d: Diagnostics; a: AdvisorMode }) => void) => (
    <>
      <select value={value.d} onChange={(e) => set({ ...value, d: e.target.value as Diagnostics })}>
        {(Object.keys(POLICY_LABEL) as Diagnostics[]).map((d) => <option key={d} value={d}>{POLICY_LABEL[d]}</option>)}
      </select>
      <select value={value.a} onChange={(e) => set({ ...value, a: e.target.value as AdvisorMode })}>
        {(Object.keys(ADVISOR_LABEL) as AdvisorMode[]).map((a) => <option key={a} value={a}>{ADVISOR_LABEL[a]}</option>)}
      </select>
    </>
  )

  return (
    <>
      <section className="card simulation" aria-label="Comparison setup">
        <h2>Paired comparison of two operational policies</h2>
        <p className="small">Both policies run on <strong>identical synthetic inputs</strong> (same patients, arrival times, priority levels,
          routes and durations, generated once per seed). Only the policy differs. Deterministic: no AI model or network is used.</p>
        {isManager ? (
          <div className="simulation-controls">
            <label>Baseline policy{policyPicker(baseline, setBaseline)}</label>
            <label>Changed policy{policyPicker(candidate, setCandidate)}</label>
            <label>Seeds
              <input type="number" min={1} max={30} value={seedCount} onChange={(e) => setSeedCount(Number(e.target.value))} />
            </label>
            <label>First seed
              <input type="number" min={1} value={firstSeed} onChange={(e) => setFirstSeed(Number(e.target.value))} />
            </label>
            <fieldset className="levels"><legend className="small muted">Traffic</legend>
              {[1.0, 1.4, 1.8].map((l) => (
                <label key={l} className="inline"><input type="checkbox" checked={levels.includes(l)} onChange={() => toggle(l)} />
                  {l === 1 ? 'Normal 1.0×' : l === 1.4 ? 'Congested 1.4×' : 'Heavy 1.8×'}</label>
              ))}
            </fieldset>
            <button className="primary" disabled={busy || levels.length === 0} onClick={run}>{busy ? 'Running…' : 'Run comparison'}</button>
          </div>
        ) : <p className="muted small">Only the clinic manager can run comparisons; earlier ones are listed below.</p>}
        {past.length > 0 && (
          <p className="small">Earlier: {past.slice(0, 10).map((c) => (
            <button key={c.id} className="link" onClick={() => guard(() => edApi.comparison(token, c.id)).then((r) => r && setResult(r))}>
              #{c.id}
            </button>)).reduce<ReactNode[]>((acc, el, i) => i ? [...acc, ' · ', el] : [el], [])}</p>
        )}
      </section>
      {result && <ComparisonResult stored={result} />}
      {result && <Findings token={token} comparisonId={result.id} guard={guard} />}
    </>
  )
}

function ComparisonResult({ stored }: { stored: StoredComparison }) {
  const r: ComparisonReport = stored.report
  return (
    <>
      <section className="card" aria-label="Comparison summary">
        <h2>Comparison #{stored.id}: {policyLabel(r.baseline)} <span className="muted">vs</span> {policyLabel(r.candidate)}</h2>
        <p className="small muted">Seeds {r.seeds.join(', ')} · config {r.configVersion} ({r.configHash}) ·
          {` ${stored.runIds.length} runs (#${stored.runIds[0]}–#${stored.runIds[stored.runIds.length - 1]}). Only their seeds and settings are saved; opening one in Patient journey replays it exactly from its seed and config.`}</p>
        {r.worseSubgroups.length > 0 ? (
          <div className="worse"><strong>Got worse under the changed policy:</strong>
            <ul className="small">{r.worseSubgroups.map((w) => <li key={w}>{w}</li>)}</ul></div>
        ) : <p className="small">No subgroup's median got worse.</p>}
      </section>
      {r.scenarios.map((s) => (
        <section key={s.traffic} className="card" aria-label={`${s.label} traffic`}>
          <h2>{s.label} traffic ({s.traffic}×) <span className="muted small">{s.arrivalsPerRunMin}–{s.arrivalsPerRunMax} arrivals per run ·
            inputs identical in both arms: {s.inputsIdentical ? 'yes' : 'NO'}</span></h2>
          <table className="table">
            <thead><tr><th /><th>Baseline</th><th>Changed</th></tr></thead>
            <tbody>
              <tr><td>Runs</td><td>{s.baseline.runs}</td><td>{s.candidate.runs}</td></tr>
              <tr><td>Arrivals</td><td>{s.baseline.counts.arrived}</td><td>{s.candidate.counts.arrived}</td></tr>
              <tr><td>Completed visits (throughput)</td><td>{s.baseline.counts.completed} ({s.baseline.completedPerRun} per run)</td>
                <td>{s.candidate.counts.completed} ({s.candidate.completedPerRun} per run)</td></tr>
              <tr><td>Walkouts (not completed)</td><td>{s.baseline.walkoutRate}</td><td>{s.candidate.walkoutRate}</td></tr>
              <tr><td>Still in the ED at the horizon</td><td>{s.baseline.counts.inProgress}</td><td>{s.candidate.counts.inProgress}</td></tr>
              <tr><td>Operational actions executed</td><td>{s.baseline.actionsExecuted}</td><td>{s.candidate.actionsExecuted}</td></tr>
              {s.baseline.targets.map((t, i) => (
                <tr key={t.name}><td>Synthetic target: {t.name} &gt; {t.syntheticMinutes} min</td>
                  <td>{t.violations} of {t.denominator}</td><td>{s.candidate.targets[i]?.violations} of {s.candidate.targets[i]?.denominator}</td></tr>
              ))}
            </tbody>
          </table>
          <h2 className="spaced">Medians and p90, by route and priority level <span className="muted small">minutes; — = too few values</span></h2>
          <table className="table">
            <thead><tr><th>Measure</th><th>Patients</th><th>Baseline</th><th>Changed</th><th className="num">Δ median</th><th>Verdict</th></tr></thead>
            <tbody>
              {s.slices.map((x) => (
                <tr key={x.metric + x.slice} className={x.verdict === 'worse' ? 'row-warn' : ''}>
                  <td className="small">{x.metric}</td><td className="small">{x.slice}</td>
                  <td className="small">{stat(x.baseline)}</td><td className="small">{stat(x.candidate)}</td>
                  <td className="num">{x.medianDelta == null ? '—' : `${x.medianDelta > 0 ? '+' : ''}${x.medianDelta.toFixed(1)}`}</td>
                  <td className={`verdict verdict-${x.verdict.replace(' ', '-')}`}>{x.verdict}</td>
                </tr>
              ))}
            </tbody>
          </table>
          <h2 className="spaced">Paired: the same patient under both policies</h2>
          <table className="table">
            <thead><tr><th>Measure</th><th>Patients</th><th className="num">Paired n</th><th className="num">Median change</th>
              <th className="num">Better</th><th className="num">Worse</th><th className="num">Same</th></tr></thead>
            <tbody>
              {s.paired.map((p) => (
                <tr key={p.metric + p.slice}>
                  <td className="small">{p.metric}</td><td className="small">{p.slice}</td><td className="num">{p.pairedPatients}</td>
                  <td className="num">{p.medianDifference == null ? '—' : `${p.medianDifference > 0 ? '+' : ''}${p.medianDifference}`}</td>
                  <td className="num">{p.improved}</td><td className="num">{p.worsened}</td><td className="num">{p.unchanged}</td>
                </tr>
              ))}
            </tbody>
          </table>
        </section>
      ))}
      <section className="card sources">
        <h2>Limitations</h2>
        <ul className="small">{r.limitations.map((l) => <li key={l}>{l}</li>)}</ul>
      </section>
    </>
  )
}
