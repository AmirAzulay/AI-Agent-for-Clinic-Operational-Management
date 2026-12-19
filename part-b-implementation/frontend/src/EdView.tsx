import { useCallback, useEffect, useRef, useState, type ReactNode } from 'react'
import { ApiError } from './api'
import { Stat as StatCard } from './common'
import {
  edApi, minutes, policyLabel, RUN_A_ABOUT, RUN_A_NAME, RUN_A_POLICY, RUN_B_ABOUT, RUN_B_NAME, RUN_B_POLICY, runName, stat, TRAFFIC_WORD,
  type ComparisonReport, type EdEvent, type EdStatus, type Flow, type Journey,
  type AgentStatus, type RuleProposal, type RulesView, type ComparisonScenario, type Policy, type Finding, type ListedComparison, type RunPair, type PairAction, type PairMeasure, type PatientTotals, type RunSummaryView, type MetricsView, type PatientRow, type RunSummary, type StoredComparison,
} from './edApi'

/** Conclusions the agent wrote about one run or comparison (via its write_ed_finding tool). */
function Findings({ token, runId, comparisonId, guard }: { token: string; runId?: number; comparisonId?: number; guard: Guard }) {
  const [list, setList] = useState<Finding[]>([])
  useEffect(() => {
    guard(() => edApi.findings(token, { runId, comparisonId })).then((f) => f && setList(f))
  }, [guard, token, runId, comparisonId])
  return (
    <section className="card" aria-label="Agent findings">
      <h2>Agent findings <span className="muted small">written by the AI agent about this {runId ? 'day' : 'comparison'}. Synthetic data, not clinical advice</span></h2>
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

export type EdSection = 'flow' | 'ai' | 'oncall' | 'journey' | 'summary' | 'compare'

const REFRESH_MS = 2000

export const SECTION_LABEL: Record<EdSection, string> = {
  flow: 'Live flow', ai: 'AI engine', oncall: 'On call', journey: 'Patient journey', summary: 'Run summary',
  compare: 'Policy comparison',
}

export const ED_SECTIONS: EdSection[] = ['flow', 'ai', 'oncall', 'journey', 'summary', 'compare']

/** Polls the ED run status every couple of seconds; the page title and every ED view read it. */
/**
 * Polls the ED status. If the server cannot be reached (it restarts on every rebuild), it says so and
 * keeps trying; once the server answers again it reloads the page, so it runs the newest version.
 */
export function useEdStatus(token: string, onUnauthorized: () => void) {
  const [status, setStatus] = useState<EdStatus | null>(null)
  const [offline, setOffline] = useState(false)
  const lost = useRef(false)
  const reload = useCallback(async () => {
    try {
      const s = await edApi.status(token)
      if (lost.current) { window.location.reload(); return }
      setStatus(s)
    } catch (e) {
      if (e instanceof ApiError && e.status === 401) onUnauthorized()
      else if (!(e instanceof ApiError) || e.status >= 502) { lost.current = true; setOffline(true) }
    }
  }, [token, onUnauthorized])
  useEffect(() => {
    reload()
    const timer = setInterval(reload, REFRESH_MS)
    return () => clearInterval(timer)
  }, [reload])
  return { status, reload, offline }
}

/** Shown while the server cannot be reached. */
export function ReconnectBanner() {
  return (
    <div className="reconnect-banner" role="status">
      <span className="spinner" aria-hidden /> Lost connection to the server (it may be restarting). Reconnecting… the page reloads by itself.
    </div>
  )
}

/** The page title: which day is playing or finished, its clock and run numbers, plus the synthetic-data note. */
export function EdTitle({ status }: { status: EdStatus | null }) {
  const state = !status?.runId ? 'No day yet' : status.running ? 'Playing'
    : status.status === 'COMPLETED' ? 'Day finished' : status.status === 'INTERRUPTED' ? 'Day interrupted' : 'Day stopped'
  const traffic = status?.traffic == null ? null : TRAFFIC_WORD[String(status.traffic)] ?? `${status.traffic}× traffic`
  const meta = status?.runId ? [
    traffic && traffic.charAt(0).toUpperCase() + traffic.slice(1),
    `Day #${status.seed}`,
    status.running && status.speed ? `${status.speed}×` : null,
    status.mirrorRunId ? `runs #${status.runId} / #${status.mirrorRunId}` : `run #${status.runId}`,
  ].filter(Boolean).join(' · ') : null
  const notice = `Synthetic emergency-department workflow (${status?.configVersion}, config ${status?.configHash}). ${status?.notice ?? ''} `
    + 'Patient IDs, priority levels, routes, durations and targets are generated or configured for the demonstration.'
  return (
    <div className="page-title" aria-label="ED run">
      <div className="title-row">
        <h1>
          <span className={`dot ${status?.running ? 'dot-live' : ''}`} aria-hidden />
          {state}{status?.now && status.runId ? <span className="title-clock">{status.now.clock}</span> : null}
        </h1>
        <div className="title-meta muted small">
          {meta && <span>{meta}</span>}
          <span className="synthetic-tag" title={notice}>Simulated data, not clinical advice</span>
        </div>
      </div>
      {status?.status === 'INTERRUPTED' && !status.running && (
        <p className="muted small">The server restarted, so this day stopped. Start it again below (same day # gives the same patients).</p>
      )}
    </div>
  )
}

/** The ED workflow pages: live flow, patient journey and run comparison. Synthetic data only. */
export default function EdView({ token, isManager, section, status, reloadStatus, onUnauthorized, journeyLink }: {
  token: string
  isManager: boolean
  section: EdSection
  status: EdStatus | null
  reloadStatus: () => void
  onUnauthorized: () => void
  /** From the URL: #ed-journey/<run>/<patient> opens that journey. */
  journeyLink: { runId: number; patientId: string } | null
}) {
  const [error, setError] = useState<string | null>(null)

  const guard = useCallback(async <T,>(action: () => Promise<T>): Promise<T | undefined> => {
    try {
      setError(null)
      return await action()
    } catch (e) {
      if (e instanceof ApiError && e.status === 401) onUnauthorized()
      // A network failure (server restarting) is shown by the reconnect banner, not as an error here.
      else if (!(e instanceof TypeError)) setError(e instanceof Error ? e.message : String(e))
      return undefined
    }
  }, [onUnauthorized])

  const openJourney = (runId: number, patientId: string) => {
    window.location.hash = `#ed-journey/${runId}/${patientId}`
  }

  return (
    <>
      {error && <p className="error">{error}</p>}
      {section === 'flow' && <FlowView token={token} isManager={isManager} status={status} guard={guard}
                                         reload={reloadStatus} onPatient={openJourney} />}
      {section === 'ai' && (
        <div className="columns agent-roles">
          <RulesPanel token={token} isManager={isManager} guard={guard} />
          {status?.runId && status.mirrorRunId
            ? <AgentDay token={token} status={status} running={!!status.running} isManager={isManager} guard={guard} onPatient={openJourney} />
            : <section className="card agent-day" aria-label="AI advisor"><h2>AI advisor</h2>
                <p className="muted">Start a day: during it the advisor watches the {RUN_B_NAME} and writes suggestions here. It never acts.</p></section>}
        </div>
      )}
      {section === 'ai' && (status?.runId
        ? <FlowPanel key={`ai-${status.mirrorRunId ?? status.runId}`} token={token} runId={status.mirrorRunId ?? status.runId} side="B" view="ai"
                     isManager={isManager} running={!!status.running} status={status} guard={guard} reload={reloadStatus} onPatient={openJourney} />
        : <p className="muted center">Start a day to see what the AI engine does.</p>)}
      {section === 'oncall' && (status?.mirrorRunId || status?.runId
        ? <EscalationPanel token={token} runId={status.mirrorRunId ?? status.runId!} running={!!status.running} status={status} wide />
        : <p className="muted center">Start a day to see on-call alerts.</p>)}
      {section === 'journey' && <JourneyView token={token} status={status} guard={guard} link={journeyLink} onPatient={openJourney} />}
      {section === 'summary' && <SummaryView token={token} status={status} guard={guard} onPatient={openJourney} />}
      {section === 'compare' && <CompareView token={token} isManager={isManager} guard={guard} configHash={status?.configHash ?? null} />}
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

  const panel = (id: number, side: 'A' | 'B' | null, compact = false) => (
    <FlowPanel key={`${id}-${tick}`} token={token} runId={id} side={side} compact={compact} isManager={isManager}
               running={!!status?.running} status={status} guard={guard} reload={() => { reload(); setTick((t) => t + 1) }}
               onPatient={onPatient} />
  )

  return (
    <>
      {isManager && <StartPanel token={token} status={status} busy={busy} act={act} />}
      {runId == null ? <p className="muted center">Start an ED run to see the flow.</p>
        : mirrorId == null ? panel(runId, null) : (
          <>
            <ImprovementBar token={token} a={runId} b={mirrorId} running={!!status?.running} guard={guard} onPatient={onPatient} />
            <nav className="subtabs run-switch" aria-label="Which run to show">
              {([['A', RUN_A_NAME], ['B', RUN_B_NAME], ['BOTH', 'Both side by side']] as const).map(([k, label]) => (
                <button key={k} className={show === k ? 'subtab active' : 'subtab'} onClick={() => setShow(k)}>{label}</button>
              ))}
            </nav>
            {show === 'BOTH' ? (
              <div className="mirror-grid">
                {panel(runId, 'A', true)}
                {panel(mirrorId, 'B', true)}
              </div>
            ) : show === 'A' ? panel(runId, 'A') : panel(mirrorId, 'B')}
          </>
        )}
    </>
  )
}

/** Plain-words verdict of a mirrored day so far, then four numbers; the rest behind "More numbers". */
function ImprovementBar({ token, a, b, running, guard, onPatient }: {
  token: string; a: number; b: number; running: boolean; guard: Guard; onPatient: (runId: number, patientId: string) => void
}) {
  const [pair, setPair] = useState<RunPair | null>(null)
  const load = useCallback(() => { guard(() => edApi.pair(token, a, b)).then((p) => p && setPair(p)) }, [guard, token, a, b])
  useEffect(() => {
    load()
    if (!running) return
    const timer = setInterval(load, REFRESH_MS * 2)
    return () => clearInterval(timer)
  }, [load, running])
  if (!pair) return null
  const all = [...pair.measures, ...pair.resources]
  const find = (l: string) => all.find((m) => m.label === l)
  const headline: [string, PairMeasure | undefined][] = [
    ['Patients completed', find('Completed (discharged or admitted)')],
    ['Walked out', find('Walked out before a clinician')],
    ['Average wait per patient', find('Average waiting per patient')],
    ['Wait to see a doctor', find('Average time to first clinician')],
  ]
  const more = [find('Still in the ED'), find('Average time in the ED, completed patients'), find('All staff: hours on duty'),
    find('All staff: busy share of duty'), find('Staff hours on duty per completed patient')].filter((m): m is PairMeasure => !!m)
  return (
    <section className="card improvement" aria-label="Improved process compared with today's process">
      <h2>{RUN_B_NAME} vs {RUN_A_NAME.toLowerCase()} <span className="muted small">same patients · at {pair.a.now?.clock}</span></h2>
      <p className="verdict">{verdict(headline)}</p>
      <div className="improvement-grid">
        {headline.map(([label, m]) => m && <ImprovementTile key={label} label={label} m={m} />)}
      </div>
      <details className="more">
        <summary>More numbers</summary>
        <div className="improvement-grid">{more.map((m) => <ImprovementTile key={m.label} label={m.label} m={m} />)}</div>
        <PairDetails pair={pair} onPatient={onPatient} />
      </details>
    </section>
  )
}

function ImprovementTile({ label, m }: { label: string; m: PairMeasure }) {
  const cls = deltaClass(m.difference, m.lowerIsBetter)
  const word = cls === 'delta-good' ? 'better' : cls === 'delta-bad' ? 'worse' : m.difference ? '' : 'same'
  return (
    <div className="improvement-item">
      <div className="muted small">{label}</div>
      <div className="tile-values">{fmt(m.a, m.unit)} → <strong>{fmt(m.b, m.unit)}</strong></div>
      <div className={cls}>{m.difference ? signed(m.difference, m.unit) : ''} {word}</div>
    </div>
  )
}

/** "So far: 2 more patients completed, but waits are 8 min longer and 1 more walked out." */
function verdict(items: [string, PairMeasure | undefined][]) {
  const good: string[] = [], bad: string[] = []
  for (const [label, m] of items) {
    if (!m || !m.difference) continue
    const n = Math.abs(m.difference)
    const better = deltaClass(m.difference, m.lowerIsBetter) === 'delta-good'
    const text = label === 'Patients completed' ? `${n} ${m.difference > 0 ? 'more' : 'fewer'} patients completed`
      : label === 'Walked out' ? `${n} ${m.difference > 0 ? 'more' : 'fewer'} walked out`
        : `${label.toLowerCase()} ${n} min ${m.difference > 0 ? 'longer' : 'shorter'}`
    ;(better ? good : bad).push(text)
  }
  if (good.length === 0 && bad.length === 0) return 'So far both days look the same.'
  const lead = bad.length === 0 ? 'Better so far: ' : good.length === 0 ? 'Worse so far: ' : 'Mixed so far: '
  return lead + [good.join(', '), bad.join(', ')].filter(Boolean).join(', but ') + '.'
}

/** The AI assistant on the improved run: one line; cost and caps behind "details". */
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
    if (on && !window.confirm(`Turn on the AI agent (${agent!.model}) for this day?\n\n` + (agent!.mode === 'ACTOR'
      ? 'It plays its own copy of the day (same patients) and acts on it. '
      : 'It advises: it watches the AI-improved day and writes suggestions, and never acts. ') + `It calls an AI model API (Claude or Gemini), which COSTS MONEY on the server's API key. It wakes when a queue forms, a patient waits long `
      + `for a doctor, or every hour, at most ${agent!.maxWakes} times, and stops at $${agent!.runCapUsd.toFixed(2)} for this day and `
      + `$${agent!.dayCapUsd.toFixed(2)} a calendar day.`)) return
    setBusy(true)
    const r = await guard(() => edApi.setAgent(token, on, on))
    if (r) setAgent(r)
    setBusy(false)
  }
  return (
    <div className={`agent-line ${agent.on ? 'agent-on' : ''}`} aria-label="AI assistant">
      <strong>AI agent ({agent.model}):</strong>{' '}
      {agent.on ? <>on{agent.thinking ? ', thinking…' : ''} · woke {agent.wakes} of {agent.maxWakes} · spent ${agent.costUsd.toFixed(3)}</>
        : agent.available ? 'off' : 'off (not enabled on this server)'}
      {isManager && agent.available && (agent.on
        ? <button disabled={busy} onClick={() => turn(false)}>Turn off</button>
        : <button className="primary" disabled={busy} onClick={() => turn(true)}>Turn on (costs money)…</button>)}
      <details className="more inline-details">
        <summary>details</summary>
        <p className="muted small">Model {agent.model}. Spent this day ${agent.costUsd.toFixed(4)} of ${agent.runCapUsd.toFixed(2)},
          today ${agent.costTodayUsd.toFixed(4)} of ${agent.dayCapUsd.toFixed(2)}, woke {agent.wakes} of {agent.maxWakes} times.
          {!agent.available && <> {agent.unavailableReason}</>}</p>
      </details>
    </div>
  )
}

const AGENT_EVENT_TYPES = ['AGENT_WAKE', 'ACTION_EXECUTED', 'ACTION_REJECTED', 'SUGGESTION', 'FOCUS_ENDED']
const AGENT_EVENT_LABEL: Record<string, string> = {
  AGENT_WAKE: 'Woke up', ACTION_EXECUTED: 'Did', ACTION_REJECTED: 'Refused by the server', SUGGESTION: 'Suggested', FOCUS_ENDED: 'Ended',
}

/** "Woke (3 waiting for Discharge): Kept N-3 on discharges · 1 tool call · $0.0021" → its parts. */
function wakeParts(detail: string) {
  const m = /^Woke \((.*?)\): (.*) · (\d+) tool calls? · \$([\d.]+)$/.exec(detail)
  return m ? { why: m[1], said: m[2], calls: Number(m[3]), cost: m[4] } : null
}

/**
 * The AI agent: its own day, the same patients and rules as the AI-improved day plus the agent,
 * the difference it made so far, and every wake and action with its reason.
 */
function AgentDay({ token, status, running, isManager, guard, onPatient }: {
  token: string; status: EdStatus; running: boolean; isManager: boolean; guard: Guard
  onPatient: (runId: number, patientId: string) => void
}) {
  const [b, setB] = useState<MetricsView | null>(null)
  const [c, setC] = useState<MetricsView | null>(null)
  const [events, setEvents] = useState<EdEvent[]>([])
  const [all, setAll] = useState(false)
  const agentRun = status.agentRunId
  // The advisor writes on the AI-improved day itself; an acting agent (ED_AGENT_MODE=ACTOR) on its own copy of it.
  const eventRun = agentRun ?? status.mirrorRunId
  const load = useCallback(() => {
    if (!eventRun) return
    if (agentRun && status.mirrorRunId) {
      guard(() => edApi.metrics(token, status.mirrorRunId!)).then((m) => m && setB(m))
      guard(() => edApi.metrics(token, agentRun)).then((m) => m && setC(m))
    }
    guard(() => edApi.events(token, eventRun, AGENT_EVENT_TYPES, 500)).then((e) => e && setEvents(e.filter((x) => x.actor === 'AGENT')))
  }, [guard, token, agentRun, eventRun, status.mirrorRunId])
  useEffect(() => {
    load()
    if (!running) return
    const timer = setInterval(load, REFRESH_MS)
    return () => clearInterval(timer)
  }, [load, running])

  const rows: { label: string; b: number | null; c: number | null; lowerIsBetter: boolean; unit: string }[] = b && c ? [
    { label: 'Walked out', b: b.all.counts.walkedOut, c: c.all.counts.walkedOut, lowerIsBetter: true, unit: '' },
    { label: 'Completed', b: b.all.counts.completed, c: c.all.counts.completed, lowerIsBetter: false, unit: '' },
    { label: 'Still in the ED', b: b.all.counts.inProgress, c: c.all.counts.inProgress, lowerIsBetter: true, unit: '' },
    { label: 'Wait to see a doctor (median)', b: b.all.arrivalToFirstClinician.median, c: c.all.arrivalToFirstClinician.median, lowerIsBetter: true, unit: 'min' },
    { label: 'Time in the ED (median)', b: b.all.lengthOfStay.median, c: c.all.lengthOfStay.median, lowerIsBetter: true, unit: 'min' },
  ] : []
  const newest = [...events].reverse()
  const shown = all ? newest : newest.slice(0, 8)
  const acted = events.filter((e) => e.type === 'ACTION_EXECUTED').length
  const refused = events.filter((e) => e.type === 'ACTION_REJECTED').length
  const wakes = events.filter((e) => e.type === 'AGENT_WAKE').length
  const suggestions = events.filter((e) => e.type === 'SUGGESTION')

  if (!agentRun) {
    const newestTips = [...suggestions].reverse()
    // A wake whose model call failed (rate limit, used-up daily quota) is shown, never counted as "looked".
    const wakeEvents = events.filter((e) => e.type === 'AGENT_WAKE')
    const failed = wakeEvents.filter((e) => (e.detail ?? '').includes('The agent call failed'))
    const lastFailed = failed.length ? wakeParts(failed[failed.length - 1].detail ?? '')?.said ?? failed[failed.length - 1].detail : null
    const looked = wakes - failed.length
    const tips = all ? newestTips : newestTips.slice(0, 8)
    return (
      <section className="card agent-day" aria-label="AI advisor">
        <h2>AI advisor <span className="muted small">watches the {RUN_B_NAME} and suggests. It never acts, so it cannot make the day worse</span></h2>
        {running && <AgentPanel token={token} isManager={isManager} guard={guard} />}
        {wakes === 0 ? (
          <p className="muted small">It has not run on this day. It wakes when a queue forms, a patient waits long for a doctor, or every hour.
            To have it run on every new day, set ED_AGENT_LLM_ENABLED=true and the model's key (GEMINI_API_KEY with
            ED_AGENT_MODEL=gemini-3.1-flash-lite, or ANTHROPIC_API_KEY) in .env and restart the app. Its cost is capped per day.</p>
        ) : (
          <>
            <h3 className="spaced">Suggestions for the manager <span className="muted small">looked {looked} time{looked === 1 ? '' : 's'}
              {failed.length > 0 && <> · {failed.length} failed</>} · {suggestions.length} suggestion{suggestions.length === 1 ? '' : 's'} · newest first</span></h3>
            {lastFailed && <p className="error small">{failed.length === wakes ? 'Every call to the model failed' : 'The latest failed call'}: {lastFailed}</p>}
            {tips.length === 0 ? <p className="muted">{looked > 0 ? 'Nothing stood out yet.' : 'No suggestions: the model could not be reached.'}</p> : (
              <ol className="decisions agent-log">
                {tips.map((e, i) => (
                  <li key={`${e.minute}-${i}`} className="decision type-suggestion">
                    <span className="feed-time">{clockOf(status, e.minute)}</span>
                    <span className="badge">Suggests</span>
                    <span>{(e.detail ?? '').replace(/^AI agent[^:]*:\s*/, '')}</span>
                  </li>
                ))}
              </ol>
            )}
            {newestTips.length > 8 && <button className="link" onClick={() => setAll(!all)}>{all ? 'Show only the latest' : `Show all ${newestTips.length}`}</button>}
          </>
        )}
      </section>
    )
  }

  return (
    <section className="card agent-day" aria-label="AI agent">
      <h2>AI agent (acting) <span className="muted small">its own copy of the day, the same patients and rules plus the agent</span></h2>
      {running && <AgentPanel token={token} isManager={isManager} guard={guard} />}
      {(
        <>
          <h3 className="spaced">What it changed so far <span className="muted small">{RUN_B_NAME} vs the same day with the agent</span></h3>
          {rows.length === 0 ? <p className="muted">Loading…</p> : (
            <table className="table agent-effect">
              <thead><tr><th></th><th className="num">{RUN_B_NAME}</th><th className="num">+ AI agent</th><th className="num">Difference</th></tr></thead>
              <tbody>
                {rows.map((r) => {
                  const d = r.b == null || r.c == null ? null : r.c - r.b
                  const good = d == null || d === 0 ? '' : (d < 0) === r.lowerIsBetter ? 'better' : 'worse'
                  return (
                    <tr key={r.label}>
                      <td>{r.label}</td><td className="num">{fmt(r.b, r.unit)}</td><td className="num">{fmt(r.c, r.unit)}</td>
                      <td className={`num delta-${good}`}>{d == null ? '—' : d === 0 ? 'same' : `${d > 0 ? '+' : ''}${d}${r.unit ? ' ' + r.unit : ''}`}</td>
                    </tr>
                  )
                })}
              </tbody>
            </table>
          )}
          <h3 className="spaced">What it did <span className="muted small">woke {wakes} times · {acted} action{acted === 1 ? '' : 's'} done
            · {refused} refused by the server · newest first</span></h3>
          {shown.length === 0 ? <p className="muted">Nothing yet. It wakes when a queue forms, a patient waits long for a doctor, or every hour.</p> : (
            <ol className="decisions agent-log">
              {shown.map((e, i) => {
                const w = e.type === 'AGENT_WAKE' ? wakeParts(e.detail ?? '') : null
                return (
                  <li key={`${e.minute}-${i}`} className={`decision type-${e.type.toLowerCase()}`}>
                    <span className="feed-time">{clockOf(status, e.minute)}</span>
                    <span className="badge">{AGENT_EVENT_LABEL[e.type] ?? e.type}</span>
                    {w ? <span>Because {w.why}. <strong>{w.said}</strong> <span className="muted small">{w.calls} tool
                      call{w.calls === 1 ? '' : 's'} · ${w.cost}</span></span> : <span>{e.detail}</span>}
                    {e.patientId && agentRun && <button className="link" onClick={() => onPatient(agentRun, e.patientId!)}>journey</button>}
                  </li>
                )
              })}
            </ol>
          )}
          {newest.length > 8 && <button className="link" onClick={() => setAll(!all)}>{all ? 'Show only the latest' : `Show all ${newest.length}`}</button>}
        </>
      )}
    </section>
  )
}

const VERDICT: Record<RuleProposal['verdict'], string> = {
  BETTER: 'better: fewer walk-outs or more completed, nothing worse', WORSE: 'worse', MIXED: 'mixed: one measure better, one worse',
  SAME: 'no difference',
}

function ruleValue(v: number, key: string) {
  return key === 'dischargeFirst' ? (v >= 1 ? 'on' : 'off') : key === 'nearWalkoutShare' ? `${Math.round(v * 100)}%` : String(v)
}

/**
 * The AI engine's rules now, and the AI agent as rule designer: after a day it proposes one change, the app tests it
 * on many days with the same patients (no model calls), and a manager approves or rejects it.
 */
function RulesPanel({ token, isManager, guard }: { token: string; isManager: boolean; guard: Guard }) {
  const [view, setView] = useState<RulesView | null>(null)
  const [busy, setBusy] = useState<string | null>(null)
  const [note, setNote] = useState<string | null>(null)
  const [setting, setSetting] = useState('')
  const [value, setValue] = useState('')
  const [why, setWhy] = useState('')
  const [allProposals, setAllProposals] = useState(false)
  const load = useCallback(() => { guard(() => edApi.rules(token)).then((v) => v && setView(v)) }, [guard, token])
  useEffect(() => { load() }, [load])
  if (!view) return <section className="card rules-card"><h2>AI engine rules</h2><p className="muted">Loading…</p></section>

  async function run<T>(label: string, action: () => Promise<T>, done: (r: T) => void) {
    setBusy(label)
    setNote(null)
    const r = await guard(action)
    if (r !== undefined) done(r)
    setBusy(null)
    load()
  }
  const chosen = view.rules.find((r) => r.key === setting)
  const shown = allProposals ? view.proposals : view.proposals.slice(0, 5)
  const pending = view.proposals.filter((p) => p.status === 'TESTED').length

  return (
    <section className="card rules-card" aria-label="AI engine rules">
      <h2>AI engine rules <span className="muted small">what the {RUN_B_NAME} does by itself. {RUN_A_NAME} has none of them</span></h2>
      <table className="table rules-table">
        <thead><tr><th>Rule</th><th>Setting</th><th className="num">Now</th><th className="num">Default</th></tr></thead>
        <tbody>
          <tr><td>Smart test order</td><td className="small">The patient goes to the free test (lab or X-ray) that finishes soonest</td>
            <td className="num">always</td><td className="num">—</td></tr>
          <tr><td>Triage nurses kept free</td><td className="small">Routine nursing goes first to the nurse who cannot triage (RN-3)</td>
            <td className="num">always</td><td className="num">—</td></tr>
          {view.rules.map((r) => (
            <tr key={r.key} className={r.value !== r.defaultValue ? 'rule-changed' : ''} title={r.description}>
              <td>{r.rule}</td><td className="small">{r.label}</td>
              <td className="num"><strong>{ruleValue(r.value, r.key)}</strong>{r.value !== r.defaultValue && <span className="badge">changed</span>}</td>
              <td className="num">{ruleValue(r.defaultValue, r.key)}</td>
            </tr>
          ))}
        </tbody>
      </table>
      <p className="muted small">The on-call doctor also needs an overflow room free and is released after 30 quiet minutes and at least 2 hours.
        Hover a row for what it does.</p>

      <h3 className="spaced">AI rule designer <span className="muted small">proposes one change from a finished day; the app tests it on
        {' '}{view.testDays} days × {view.testTraffic.length} traffic levels with the same patients, no AI calls; you decide</span></h3>
      {isManager && (
        <div className="ed-run-buttons">
          <button className="primary" disabled={!!busy || !view.designerAvailable || !view.lastAiDay}
                  title={!view.designerAvailable ? view.designerUnavailableReason ?? '' : !view.lastAiDay ? 'Play a day to the end first' : ''}
                  onClick={() => run('design', () => edApi.designRule(token), (r) => setNote(r.proposal
                    ? `The AI agent proposed: ${r.proposal.rule}, ${ruleValue(r.proposal.oldValue, r.proposal.setting)} → `
                      + `${ruleValue(r.proposal.newValue, r.proposal.setting)}. Tested: ${VERDICT[r.proposal.verdict]}. Cost $${r.costUsd.toFixed(4)}.`
                    : `No proposal: ${r.note}`))}>
            {busy === 'design' ? 'The AI agent is reading the day and testing…' : `Ask the AI agent for a rule change (${view.model ?? 'model'})`}
          </button>
          <span className="muted small">{!view.designerAvailable ? view.designerUnavailableReason
            : view.lastAiDay ? `reads the last finished day (run ${view.lastAiDay}) · one or two AI calls, within the daily cap`
            : 'play a day to the end first'}</span>
        </div>
      )}
      {note && <p className="notice">{note}</p>}
      {isManager && (
        <details className="more">
          <summary>Propose a change yourself</summary>
          <div className="form-row rule-form">
            <label>Setting
              <select value={setting} onChange={(e) => { setSetting(e.target.value); setValue('') }}>
                <option value="">choose…</option>
                {view.rules.map((r) => <option key={r.key} value={r.key}>{r.label}</option>)}
              </select>
            </label>
            <label>New value {chosen && <span className="muted small">({chosen.min}–{chosen.max})</span>}
              <input type="number" value={value} min={chosen?.min} max={chosen?.max} step={chosen?.step} onChange={(e) => setValue(e.target.value)} />
            </label>
            <label>Why <input value={why} onChange={(e) => setWhy(e.target.value)} placeholder="what you saw on the day" /></label>
            <button disabled={!!busy || !setting || value === '' || why.trim().length < 10}
                    onClick={() => run('propose', () => edApi.proposeRule(token, setting, Number(value), why),
                      (p) => { setNote(`Tested: ${p.result.summary}`); setWhy('') })}>
              {busy === 'propose' ? 'Testing…' : 'Test it'}
            </button>
          </div>
        </details>
      )}
      {view.proposals.length === 0 ? <p className="muted small">No proposals yet.</p> : (
        <ol className="decisions proposals">
          {shown.map((p) => (
            <li key={p.id} className={`proposal status-${p.status.toLowerCase()}`}>
              <div>
                <span className={`badge verdict-${p.verdict.toLowerCase()}`}>{p.verdict.toLowerCase()}</span>{' '}
                <strong>{p.rule}: {p.label.toLowerCase()} {ruleValue(p.oldValue, p.setting)} → {ruleValue(p.newValue, p.setting)}</strong>
                <span className="muted small"> · {p.proposedBy.startsWith('AI agent') ? p.proposedBy : `by ${p.proposedBy}`}
                  {p.basedOnRun ? ` from run ${p.basedOnRun}` : ''} · {p.status === 'TESTED' ? 'waiting for your decision' : p.status.toLowerCase()}
                  {p.decidedBy ? ` by ${p.decidedBy}` : ''}</span>
              </div>
              <div className="small">Why: {p.why}</div>
              <div className="small">Test, {p.result.days} days at each traffic level: walk-outs <strong>{p.result.now.walkedOut} → {p.result.changed.walkedOut}</strong>,
                completed <strong>{p.result.now.completed} → {p.result.changed.completed}</strong>, still in the ED at midnight {p.result.now.stillInEd} → {p.result.changed.stillInEd}.
                <span className="muted"> By traffic: {p.result.levels.map((l) => `${l.traffic}× ${l.now.walkedOut}→${l.changed.walkedOut} walk-outs`).join(', ')}</span>
              </div>
              {isManager && p.status === 'TESTED' && (
                <div className="ed-run-buttons">
                  <button className={p.verdict === 'BETTER' ? 'primary' : ''} disabled={!!busy}
                          onClick={() => (p.verdict === 'BETTER' || window.confirm('This change did not test better. Approve it anyway?'))
                            && run('decide', () => edApi.decideRule(token, p.id, 'approve'), () => setNote('Approved: new days use it.'))}>Approve</button>
                  <button disabled={!!busy} onClick={() => run('decide', () => edApi.decideRule(token, p.id, 'reject'), () => setNote('Rejected.'))}>Reject</button>
                </div>
              )}
              {isManager && p.status === 'APPROVED' && (
                <button className="link" disabled={!!busy} onClick={() => run('decide', () => edApi.decideRule(token, p.id, 'undo'),
                  () => setNote('Undone: the rule is back to what it was without this change.'))}>Undo</button>
              )}
            </li>
          ))}
        </ol>
      )}
      {view.proposals.length > 5 && <button className="link" onClick={() => setAllProposals(!allProposals)}>
        {allProposals ? 'Show only the latest' : `Show all ${view.proposals.length}`}</button>}
      {pending > 0 && <p className="muted small">{pending} change{pending === 1 ? '' : 's'} waiting for a decision. Approved changes apply to days started after that.</p>}
    </section>
  )
}

function fmt(v: number | null, unit: string) {
  return v == null ? '—' : `${v}${unit ? (unit === '%' ? '%' : ' ' + unit) : ''}`
}

function FlowPanel({ token, runId, side, compact = false, view = 'flow', isManager, running, status, guard, reload, onPatient }: {
  token: string; runId: number; side: 'A' | 'B' | null; compact?: boolean; view?: 'flow' | 'ai'; isManager: boolean; running: boolean
  status: EdStatus | null; guard: Guard; reload: () => void; onPatient: (runId: number, patientId: string) => void
}) {
  const [flow, setFlow] = useState<Flow | null>(null)
  const [runStatus, setRunStatus] = useState<EdStatus | null>(null)
  const [busy, setBusy] = useState(false)
  const [notice, setNotice] = useState<string | null>(null)
  const [allStages, setAllStages] = useState(false)
  const [allEvents, setAllEvents] = useState(false)
  // On a mirrored day, today's process is never touched: actions go to the improved run.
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
      'Manager applies the suggestion: ' + (e.detail ?? '').slice(0, 120))
    if (!reason || !e.resourceId) return
    act(() => edApi.openStation(token, e.resourceId!, reason), (r) => {
      const outcome = r as { executed: boolean; message: string }
      setNotice(outcome.executed ? outcome.message : 'Not executed: ' + outcome.message)
    })
  }

  const busyStages = flow ? flow.stages.filter((s) => s.kind !== 'DELAY' && (s.waiting > 0 || s.inProgress > 0))
    .sort((x, y) => (y.oldestWaitMinutes ?? -1) - (x.oldestWaitMinutes ?? -1)) : []
  const waitingForResults = flow ? flow.stages.filter((s) => s.kind === 'DELAY').reduce((n, s) => n + s.inProgress, 0) : 0
  const shownStages = allStages ? (flow?.stages ?? []) : busyStages
  const worst = flow?.bottleneck ? flow.stages.find((s) => s.stage === flow.bottleneck!.stage) : undefined
  const events = flow ? flow.decisions.filter((e) => allEvents || (e.actor !== 'SCHEDULE' && e.actor !== 'SYSTEM')) : []

  if (view === 'ai') return (
    <div>
      <section className="card side-title side-title-b">
        <h2>AI engine (fixed rules) on the {RUN_B_NAME}
          {flow && <span className="muted small"> · {flow.now.clock}{flow.finished ? ' (day over)' : ''}</span>}</h2>
        <p className="small muted">What the rules decided by themselves. {RUN_A_NAME} has none of this.</p>
      </section>
      {!flow ? <p className="muted center">Loading…</p> : (
        <>
          <AiEngineLog token={token} runId={runId} running={running} status={status} compact={false} onPatient={onPatient} />
            <section className="card" aria-label="Actions and suggestions">
              <h2>Actions and suggestions</h2>
              {notice && <p className="notice">{notice}</p>}
              {events.length === 0 ? <p className="muted">None yet.</p> : (
                <ol className="decisions">
                  {events.slice(0, allEvents ? undefined : 3).map((e, i) => (
                    <li key={`${e.minute}-${i}`} className={`decision type-${e.type.toLowerCase()}`}>
                      <span className="feed-time">{clockOf(status, e.minute)}</span>
                      <span className="badge">{DECISION_LABEL[e.type] ?? e.type}</span>
                      <span className="muted small">{ACTOR_LABEL[e.actor ?? ''] ?? e.actor ?? ''}</span>
                      <span>{e.detail}</span>
                      {canAct && e.type === 'SUGGESTION' && e.resourceId && (
                        <button disabled={busy} onClick={() => applySuggestion(e)}>Apply (checked again)</button>
                      )}
                    </li>
                  ))}
                </ol>
              )}
              <button className="link" onClick={() => setAllEvents(!allEvents)}>{allEvents ? 'Show only the latest actions' : 'Show all events, shift changes included'}</button>
            </section>
        </>
      )}
    </div>
  )

  return (
    <div className={side ? `mirror-side side-${side.toLowerCase()}` : undefined}>
      {side && (
        <section className={`card side-title side-title-${side.toLowerCase()}`}>
          <h2>{side === 'A' ? RUN_A_NAME : RUN_B_NAME}{runStatus?.agentUsed ? ' + AI assistant' : ''}
            {flow && <span className="muted small"> · {flow.now.clock}{flow.finished ? ' (day over)' : ''}</span>}</h2>
          <p className="small muted">{side === 'A' ? RUN_A_ABOUT : RUN_B_ABOUT}</p>
        </section>
      )}
      {!flow ? <p className="muted center">Loading…</p> : (
        <>
          <div className="stats-row">
            <StatCard label="In the ED now" value={flow.counts.inProgress} color="yellow" />
            <StatCard label="Completed" value={flow.counts.completed} color="green"
                      hint={`${flow.counts.discharged} went home, ${flow.counts.admitted} admitted to a ward`} />
            <StatCard label="Walked out" value={flow.counts.walkedOut} color="red"
                      hint="Left before seeing a doctor" />
            <StatCard label="Arrived today" value={flow.counts.arrived} />
          </div>

          <section className={`card bottleneck ${flow.bottleneck ? 'has' : ''}`} aria-label="Main problem now">
            <h2>Main problem now</h2>
            {flow.bottleneck && worst
              ? <p><strong>{worst.label}</strong>: {worst.waiting} waiting, longest {minutes(worst.oldestWaitMinutes)}.{' '}
                  <span className="muted">{plainCause(flow, worst.stage)}</span>
                  <details className="more inline-details"><summary>why</summary><p className="muted small">{flow.bottleneck.explanation}</p></details></p>
              : <p className="muted">Nobody is waiting right now.</p>}
            {flow.openExceptions.length > 0 && (
              <p className="error">Stuck: {flow.openExceptions.join(', ')}. Nobody qualified is available, so the queue is kept.</p>
            )}
          </section>

          <section className="card" aria-label="Where patients are">
            <h2>{allStages ? 'All stages' : 'Where patients are'} <span className="muted small">{flow.now.clock}</span></h2>
            {shownStages.length === 0 ? <p className="muted">Nobody is waiting or being seen.</p> : (
              <table className="table">
                <thead><tr><th>Stage</th><th className="num">Waiting</th><th className="num">Being seen</th>
                  <th className="num">Longest wait</th></tr></thead>
                <tbody>
                  {shownStages.map((s) => (
                    <tr key={s.stage} className={s.waiting > 0 && s.stage === flow.bottleneck?.stage ? 'row-warn' : ''}
                        title={s.mainReason ?? undefined}>
                      <td>{s.label}{s.kind === 'DELAY' && <span className="muted small"> · waiting for a result, no staff needed</span>}</td>
                      <td className="num">{s.kind === 'DELAY' ? '—' : s.waiting}</td>
                      <td className="num">{s.inProgress}</td>
                      <td className="num">{minutes(s.oldestWaitMinutes)}</td>
                    </tr>
                  ))}
                </tbody>
              </table>
            )}
            {!allStages && waitingForResults > 0 && <p className="muted small">{waitingForResults} more waiting for lab or imaging results or a bed (no staff needed).</p>}
            <button className="link" onClick={() => setAllStages(!allStages)}>{allStages ? 'Show only busy stages' : 'Show all stages'}</button>
          </section>

          {!compact && (
            <section className="card" aria-label="Staff and rooms">
              <h2>Staff and rooms</h2>
              {flow.resources.length === 0 && <p className="muted">Shown while a run is going.</p>}
              {groupByRole(flow.resources).map(([role, list]) => (
                <div key={role} className="chip-row">
                  <span className="chip-role">{plural(role, list.length)}</span>
                  {list.map((r) => (
                    <span key={r.id} className={`chip state-${r.state.toLowerCase()}`}
                          title={`${r.name} (${r.id}) · ${RESOURCE_STATE[r.state]}${r.busyStageLabel ? ' · ' + r.busyStageLabel : ''} · busy ${r.utilisationPercent}% of the day so far`}>
                      {shortName(r.name)} <span className="chip-state">{r.busyPatient ? `busy · ${r.busyPatient}`
                        : r.standby && r.kind === 'STAFF' && r.state === 'OFF_SHIFT' ? 'on call' : RESOURCE_STATE[r.state].toLowerCase()}</span>
                    </span>
                  ))}
                </div>
              ))}
              <p className="muted small">Hover a name for details.</p>
              {canAct && (
                <details className="more"><summary>Change who is available</summary>
                  <AvailabilityControl flow={flow} busy={busy}
                    onChange={(id, available, reason) => act(() => edApi.availability(token, id, available, reason),
                      (r) => setNotice((r as { message: string }).message))} />
                  {side === 'B' && <p className="muted small">This happens to the department, so it is applied to both days and the comparison stays fair.</p>}
                </details>
              )}
            </section>
          )}

          {!compact && <RecentPatients token={token} runId={runId} guard={guard} live={running} onPatient={onPatient} />}
        </>
      )}
    </div>
  )
}

const AI_EVENT_TYPES = ['ROUTED', 'ACTION_EXECUTED', 'SUGGESTION_BLOCKED', 'AGENT_WAKE', 'PRIORITY_RAISED', 'PAGE_SENT', 'PAGE_ESCALATED']
const AI_ACTORS = new Set(['SMART_ORDER', 'ADVISOR', 'AGENT'])

/**
 * What the AI engine did on the improved day, in plain words: which patients it sent to a different test
 * first (and the finish times it compared), and when it opened the standby X-ray room and why.
 */
function AiEngineLog({ token, runId, running, status, compact, onPatient }: {
  token: string; runId: number; running: boolean; status: EdStatus | null; compact: boolean
  onPatient: (runId: number, patientId: string) => void
}) {
  const [events, setEvents] = useState<EdEvent[] | null>(null)
  const [all, setAll] = useState(false)
  useEffect(() => {
    let live = true
    const load = () => edApi.events(token, runId, AI_EVENT_TYPES).then((e) => live && setEvents(e)).catch(() => {})
    load()
    if (!running) return () => { live = false }
    const timer = setInterval(load, REFRESH_MS * 2)
    return () => { live = false; clearInterval(timer) }
  }, [token, runId, running])
  if (!events) return null
  const mine = events.filter((e) => e.actor && AI_ACTORS.has(e.actor))
  const orders = mine.filter((e) => e.type === 'ROUTED' && e.actor === 'SMART_ORDER')
  const rooms = mine.filter((e) => e.type === 'ACTION_EXECUTED' && /^Opened /.test(e.detail ?? ''))
  const raised = mine.filter((e) => e.type === 'PRIORITY_RAISED')
  const pages = mine.filter((e) => e.type === 'PAGE_SENT' || e.type === 'PAGE_ESCALATED')
  const changed = orders.filter((e) => orderSaving(e) > 0)
  const saved = changed.reduce((n, e) => n + orderSaving(e), 0)
  const shown = all ? mine : mine.slice(0, compact ? 3 : 6)
  return (
    <section className="card ai-log" aria-label="What the AI engine did">
      <h2>What the AI engine did <span className="muted small">on the {RUN_B_NAME}, so far</span></h2>
      {mine.length === 0 ? <p className="muted">Nothing yet: no patient has had two tests free at once, and the X-ray queue has stayed short.</p> : (
        <>
          <ul className="ai-summary">
            <li><strong>Test order:</strong> checked {orders.length} patient{orders.length === 1 ? '' : 's'} who could start either test.{' '}
              {changed.length === 0 ? 'Every time both orders finished at about the same time, so it kept the usual order.'
                : `Sent ${changed.length} to the test that finishes sooner, about ${saved} min saved in all. The others had no time to gain.`}{' '}
              <span className="muted small">Today's process always sends them to the lab first, then X-ray.</span></li>
            <li><strong>Walk-outs:</strong> {raised.length === 0 ? 'nobody was close to walking out yet.'
              : `saw ${raised.length} patient${raised.length === 1 ? '' : 's'} close to walking out ahead of less urgent waits.`}{' '}
              <span className="muted small">Today's process serves strictly by priority level.</span></li>
            <li><strong>On-call doctors:</strong> {pages.length === 0 ? 'nobody needed to be paged yet.'
              : `paged ${pages.length} time${pages.length === 1 ? '' : 's'} (${pages.filter((e) => e.type === 'PAGE_ESCALATED').length} escalation${pages.filter((e) => e.type === 'PAGE_ESCALATED').length === 1 ? '' : 's'}). See the On call tab.`}{' '}
              <span className="muted small">Today's process never calls anyone in.</span></li>
            <li><strong>X-ray room:</strong> {rooms.length === 0 ? 'the standby room was not needed yet.'
              : rooms.map((e) => `opened at ${clockOf(status, e.minute)}`).join(', ') + '. Today\'s process keeps it closed all day.'}</li>
          </ul>
          <ol className="decisions">
            {shown.map((e, i) => (
              <li key={`${e.minute}-${i}`} className="decision">
                <span className="feed-time">{clockOf(status, e.minute)}</span>
                <span className="badge">{e.type === 'ROUTED' ? 'Test order' : e.type === 'ACTION_EXECUTED' ? 'Opened room'
                  : e.type === 'PAGE_SENT' ? 'Paged on-call' : e.type === 'PAGE_ESCALATED' ? 'Escalated'
                  : e.type === 'PRIORITY_RAISED' ? 'Seen first' : e.type === 'AGENT_WAKE' ? 'AI assistant' : 'Could not act'}</span>
                <span>{aiSentence(e)}</span>
                {e.patientId && <button className="link" onClick={() => onPatient(runId, e.patientId!)}>journey</button>}
              </li>
            ))}
          </ol>
          {mine.length > shown.length || all
            ? <button className="link" onClick={() => setAll(!all)}>{all ? 'Show only the latest' : `Show all ${mine.length}`}</button> : null}
        </>
      )}
    </section>
  )
}

/** The smart-order choice in an event: the test chosen and every option with its estimated finish. */
function parseOrder(e: EdEvent) {
  const m = /^(.+?) first \((.*) · all free now\)$/.exec(e.detail ?? '')
  if (!m) return null
  const toMin = (c: string) => { const [h, mm] = c.split(':').map(Number); return h * 60 + mm }
  const options = m[2].split(' · ').map((o) => /^(.+?) first: done ≈ (\d\d:\d\d)(.*)$/.exec(o))
    .filter((x): x is RegExpExecArray => !!x).map((o) => ({ label: o[1], clock: o[2], minute: toMin(o[2]), note: o[3] }))
  return { chosen: options.find((o) => o.label === m[1]) ?? null, others: options.filter((o) => o.label !== m[1]) }
}

/** Minutes the chosen order saves over the best other order (0 when they tie). */
function orderSaving(e: EdEvent) {
  const o = parseOrder(e)
  if (!o?.chosen || o.others.length === 0) return 0
  return Math.max(0, Math.min(...o.others.map((x) => x.minute)) - o.chosen.minute)
}

const PAGE_TYPES = ['PAGE_ALERT', 'PAGE_SENT', 'PAGE_ACKED', 'PAGE_ARRIVED', 'PAGE_ESCALATED', 'PAGE_RELEASED', 'PAGE_CLOSED']
const PAGE_LABEL: Record<string, string> = {
  PAGE_ALERT: 'Alert opened', PAGE_SENT: 'Paged', PAGE_ACKED: 'Acknowledged', PAGE_ARRIVED: 'Arrived',
  PAGE_ESCALATED: 'Escalated', PAGE_RELEASED: 'Released', PAGE_CLOSED: 'Alert closed',
}

/**
 * The on-call escalation log, like an on-call tool's alert view: one card per alert (open or closed),
 * each with the pushes the AI engine sent ("Dr. Cohen, go to Exam bay 4 to help…") and what followed.
 * These are the events a pager integration (e.g. Opsgenie) would receive; here they are only shown.
 */
function EscalationPanel({ token, runId, running, status, wide = false }: {
  token: string; runId: number; running: boolean; status: EdStatus | null; wide?: boolean
}) {
  const [events, setEvents] = useState<EdEvent[]>([])
  const [flow, setFlow] = useState<Flow | null>(null)
  useEffect(() => {
    let live = true
    const load = () => {
      edApi.events(token, runId, PAGE_TYPES).then((e) => live && setEvents(e)).catch(() => {})
      if (wide) edApi.flow(token, runId).then((f) => live && setFlow(f)).catch(() => {})
    }
    load()
    if (!running) return () => { live = false }
    const timer = setInterval(load, REFRESH_MS)
    return () => { live = false; clearInterval(timer) }
  }, [token, runId, running, wide])
  const alerts: { no: number; open: boolean; acked: boolean; items: EdEvent[] }[] = []
  for (const e of [...events].sort((a, b) => a.minute - b.minute)) {
    if (e.type === 'PAGE_ALERT') {
      alerts.push({ no: Number(/#(\d+)/.exec(e.detail ?? '')?.[1] ?? alerts.length + 1), open: true, acked: false, items: [] })
    }
    const current = alerts[alerts.length - 1]
    if (!current) continue
    current.items.push(e)
    if (e.type === 'PAGE_ACKED') current.acked = true
    if (e.type === 'PAGE_CLOSED') current.open = false
  }
  alerts.reverse()
  return (
    <aside className={`card escalations ${wide ? 'escalations-wide' : ''}`} aria-label="On-call escalations">
      <div className="oncall-head">
        <h2>On-call escalations <span className="muted small">pushes to on-call doctors{wide ? ` · ${RUN_B_NAME}` : ''}</span></h2>
        {wide && <div className="oncall-note" title="Who is paged, which room, acknowledgements, escalations. For now the pushes are only shown and logged.">
          <strong>Note:</strong> needs a managed on-call app (like Opsgenie) for the phone calls and this data</div>}
      </div>
      {wide && flow && <OnCallStatus flow={flow} events={events} status={status} />}
      {wide && alerts.length > 0 && (
        <p className="small">{alerts.length} alert{alerts.length === 1 ? '' : 's'} ({alerts.filter((a) => a.open).length} open) ·{' '}
          {events.filter((e) => e.type === 'PAGE_SENT').length} page{events.filter((e) => e.type === 'PAGE_SENT').length === 1 ? '' : 's'} ·{' '}
          {events.filter((e) => e.type === 'PAGE_ESCALATED').length} escalation{events.filter((e) => e.type === 'PAGE_ESCALATED').length === 1 ? '' : 's'}</p>
      )}
      {alerts.length === 0 ? <p className="muted small">No alerts yet. The AI engine pages an on-call doctor when 4 or more wait for a
        first doctor, or someone has waited 45 min.</p> : alerts.map((a) => (
        <div key={a.no} className={`alert-card ${a.open ? 'alert-open' : 'alert-closed'}`}>
          <div className="alert-head">
            <strong>#{a.no}</strong> <span className="badge">P2</span>{' '}
            <span className={`alert-status ${a.open ? (a.acked ? 'acked' : 'open') : 'closed'}`}>{a.open ? (a.acked ? 'Acknowledged' : 'Open') : 'Closed'}</span>
          </div>
          <ol className="alert-timeline">
            {a.items.map((e, i) => (
              <li key={i} className={`page-${e.type.toLowerCase()}`}>
                <span className="feed-time">{clockOf(status, e.minute)}</span>
                <span className="page-label">{PAGE_LABEL[e.type] ?? e.type}</span>
                <span className="page-text">{(e.type === 'PAGE_SENT' || e.type === 'PAGE_ESCALATED') ? `📟 ${e.detail}` : e.detail}</span>
              </li>
            ))}
          </ol>
        </div>
      ))}
      <p className="muted small">Shown here only. A pager integration (e.g. Opsgenie) can receive the same pushes.</p>
    </aside>
  )
}

/** One card per on-call doctor: where they are in the page flow, their room, and what they are doing now. */
function OnCallStatus({ flow, events, status }: { flow: Flow; events: EdEvent[]; status: EdStatus | null }) {
  const doctors = flow.resources.filter((r) => r.kind === 'STAFF' && r.standby)
  if (doctors.length === 0) return null
  return (
    <div className="oncall-status">
      {doctors.map((d) => {
        const mine = events.filter((e) => e.resourceId === d.id).sort((a, b) => a.minute - b.minute)
        const last = mine[mine.length - 1]
        const paged = [...mine].reverse().find((e) => e.type === 'PAGE_SENT' || e.type === 'PAGE_ESCALATED')
        const room = paged ? /go to (.+?) to help/.exec(paged.detail ?? '')?.[1] ?? null : null
        const arrives = last?.type === 'PAGE_ACKED' ? /arrives at (\d\d:\d\d)/.exec(last.detail ?? '')?.[1] : null
        const [label, tone, now] = !last || last.type === 'PAGE_RELEASED'
          ? [last ? 'Released' : 'On call', 'idle', last ? `went home at ${clockOf(status, last.minute)}` : 'at home, not paged']
          : last.type === 'PAGE_SENT' || last.type === 'PAGE_ESCALATED' ? ['Paged', 'paged', `paged at ${clockOf(status, last.minute)}, waiting for an answer`]
          : last.type === 'PAGE_ACKED' ? ['On the way', 'paged', `arrives at ${arrives ?? '…'}`]
          : d.busyPatient ? ['Seeing a patient', 'busy', `${d.busyPatient} · ${d.busyStageLabel ?? ''}`]
          : ['On site, free', 'free', 'ready for the next patient']
        return (
          <div key={d.id} className={`oncall-doc oncall-${tone}`}>
            <div className="oncall-doc-head"><strong>{d.name}</strong> <span className={`oncall-pill oncall-${tone}`}>{label}</span></div>
            <div className="small">{now}</div>
            <div className="muted small">{room && last?.type !== 'PAGE_RELEASED' ? `Room: ${room} · ` : ''}{d.patientsSeen} patient{d.patientsSeen === 1 ? '' : 's'} seen today</div>
          </div>
        )
      })}
    </div>
  )
}

/** "Told patient 14 to go to X-ray first: done ≈ 10:40, 15 min sooner than ≈ 10:55 with the lab first." */
function aiSentence(e: EdEvent) {
  const d = e.detail ?? ''
  if (e.type === 'ROUTED' && e.actor === 'SMART_ORDER') {
    const o = parseOrder(e)
    if (!o?.chosen) return `Told patient ${e.patientId} the order: ${d}`
    const saving = orderSaving(e)
    const other = o.others.map((x) => `≈ ${x.clock} with ${x.label} first${x.note}`).join(' or ')
    return saving > 0
      ? `Told patient ${e.patientId} to go to ${o.chosen.label} first: done ≈ ${o.chosen.clock}, ${saving} min sooner than ${other}.`
      : `Checked patient ${e.patientId}: ${o.chosen.label} first, done ≈ ${o.chosen.clock}. The other order (${other}) gains nothing.`
  }
  if (e.type === 'ROUTED') return `Told patient ${e.patientId}: ${d}`
  return d.replace('Synthetic advisor: ', 'because ')
}

/** One plain sentence on why a stage is stuck, from the staff and room states. */
function plainCause(flow: Flow, stage: string) {
  const s = flow.stages.find((x) => x.stage === stage)
  const r = s?.mainReason ?? ''
  if (/XRAY_ROOM|X-ray room/.test(r)) {
    const open = flow.resources.filter((x) => x.type === 'XRAY_ROOM' && x.state !== 'CLOSED').length
    return `Only ${open} X-ray room${open === 1 ? '' : 's'} open${flow.resources.some((x) => x.type === 'XRAY_ROOM' && x.state === 'CLOSED') ? ', and the standby room is closed' : ''}.`
  }
  if (/PHYSICIAN/.test(r)) return 'All doctors are busy.'
  if (/TRIAGE/.test(r)) return 'All triage nurses are busy.'
  if (/NURSING/.test(r)) return 'All nurses are busy.'
  if (/RADIOGRAPHY/.test(r)) return 'All radiographers are busy.'
  if (/TRANSPORT/.test(r)) return 'The porter is busy.'
  if (/REGISTRATION/.test(r)) return 'The clerk is busy.'
  if (/EXAM_BAY/.test(r)) return 'All exam bays are in use.'
  return ''
}

/** "Dr. Omar Haddad" → "Dr. Haddad", "Maya Rosen" → "Maya R.", rooms unchanged. */
function shortName(name: string) {
  if (/room|bay/i.test(name)) return name.replace(' (standby)', '')
  const parts = name.split(' ')
  if (parts[0] === 'Dr.') return `Dr. ${parts[parts.length - 1]}`
  return parts.length > 1 ? `${parts[0]} ${parts[parts.length - 1][0]}.` : name
}

const ACTOR_LABEL: Record<string, string> = {
  AGENT: 'AI agent', MANAGER: 'manager', ADVISOR: 'rule', SCHEDULE: 'shift', SYSTEM: 'system', SMART_ORDER: 'smart order',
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
  const [speed, setSpeed] = useState(30)
  const running = status?.running ?? false
  return (
    <section className="card simulation" aria-label="ED run controls">
      <h2>{running ? 'Playback' : 'Start a day'}</h2>
      {!running ? (
        <div className="simulation-controls">
          <label>Traffic
            <select value={traffic} onChange={(e) => setTraffic(Number(e.target.value))}>
              <option value={1.0}>Normal (1.0×)</option>
              <option value={1.4}>Congested (1.4×)</option>
              <option value={1.8}>Heavy (1.8×)</option>
            </select>
          </label>
          <SpeedSlider value={speed} onChange={setSpeed} />
          <label>Day # (optional)
            <input inputMode="numeric" placeholder="random" value={seed} onChange={(e) => setSeed(e.target.value.replace(/[^0-9]/g, ''))} />
          </label>
          <button className="primary" disabled={busy} onClick={() => act(() => edApi.start(token,
            { traffic, speed, ...(seed ? { seed: Number(seed) } : {}),
              diagnostics: RUN_A_POLICY.diagnostics, advisor: RUN_A_POLICY.advisor,
              mirrorDiagnostics: RUN_B_POLICY.diagnostics, mirrorAdvisor: RUN_B_POLICY.advisor }))}>Start both days</button>
          <button className="danger" disabled={busy} onClick={() => {
            if (window.confirm('Delete all stored ED runs that have ended, with their patients, stages and events? '
              + 'Comparisons are kept. This cannot be undone.')) act(() => edApi.deleteStoredRuns(token))
          }}>Delete saved days</button>
        </div>
      ) : null}
      {!running ? (
        <div className="two-days">
          <div className="day-card day-a">
            <strong>{RUN_A_NAME}</strong> <span className="muted small">the baseline, never changed</span>
            <ul className="small">
              <li>Tests one at a time: lab first, then X-ray</li>
              <li>The standby X-ray room stays closed</li>
              <li>Strictly by priority level, even when someone is about to walk out</li>
              <li>Nobody steps in, nobody is called in</li>
            </ul>
          </div>
          <div className="day-card day-b">
            <strong>{RUN_B_NAME}</strong> <span className="muted small">same patients, every improvement on</span>
            <ul className="small">
              <li>The AI engine sends each patient to the free test that finishes soonest</li>
              <li>The AI engine opens the standby X-ray room by itself when 3 or more wait for an X-ray</li>
              <li>The AI engine sees patients close to walking out before less urgent waits (never before levels 1–2)</li>
              <li>The AI engine keeps the triage nurses free: routine nursing goes to the nurse who cannot triage first</li>
              <li>The AI engine pages an on-call doctor to an overflow room when the doctor queue gets long, and escalates to a second</li>
              <li>The manager can also act during the day; the AI advisor suggests. Current rule settings: AI engine tab</li>
            </ul>
          </div>
        </div>
      ) : (
        <div className="ed-run-buttons">
          <button disabled={busy} onClick={() => act(() => edApi.step(token, 30))}>+30 min</button>
          <button disabled={busy} onClick={() => act(() => edApi.step(token, 120))}>+2 h</button>
          <LiveSpeed speed={status?.speed ?? 30} onCommit={(v) => act(() => edApi.speed(token, v))} />
          <button disabled={busy} onClick={() => {
            if (window.confirm('Throw this run away (nothing is stored) and start again from 08:00 with the same settings?'))
              act(() => edApi.restart(token))
          }}>Restart from 08:00</button>
          <button className="danger" disabled={busy} onClick={() => act(() => edApi.stop(token))}>Stop and save</button>
        </div>
      )}
      {!running && <details className="more"><summary className="muted small">How this works</summary>
        <p className="muted small">Day runs 08:00–24:00, arrivals stop at 20:00. Same day # = same patients. Both days have the same
          staff: doctors on overlapping shifts (2 at 08–16, 1 at 12–20, 1 at 16–24).</p>
      </details>}
    </section>
  )
}

const SPEED_MIN = 1
const SPEED_MAX = 120
const DAY_MINUTES = 16 * 60

/** "a full day takes 32 min" at 30×; the day runs 08:00–24:00 simulated. */
function dayTakes(speed: number) {
  const m = DAY_MINUTES / speed
  return m >= 60 ? `${Math.floor(m / 60)} h ${Math.round(m % 60)} min` : `${Math.round(m)} min`
}

/** Any speed from 1× to 120×: a slider plus a number box, with how long a whole day takes at that speed. */
function SpeedSlider({ value, onChange, onCommit, inline = false }: {
  value: number; onChange: (v: number) => void; onCommit?: () => void; inline?: boolean
}) {
  const clamp = (v: number) => Math.min(SPEED_MAX, Math.max(SPEED_MIN, Math.round(v) || SPEED_MIN))
  return (
    <label className={inline ? 'inline speed-slider' : 'speed-slider'}>
      <span>Speed: <strong>{value}×</strong> <span className="muted small">sim min per real min · a full day (08:00–24:00) takes {dayTakes(value)}</span></span>
      <span className="speed-row">
        <input type="range" min={SPEED_MIN} max={SPEED_MAX} step={1} value={value}
               onChange={(e) => onChange(Number(e.target.value))}
               onPointerUp={onCommit} onKeyUp={onCommit} aria-label="Simulated minutes per real minute" />
        <input type="number" min={SPEED_MIN} max={SPEED_MAX} value={value} className="speed-number"
               onChange={(e) => onChange(clamp(Number(e.target.value)))} onBlur={onCommit}
               onKeyDown={(e) => { if (e.key === 'Enter') onCommit?.() }} aria-label="Speed" />
      </span>
    </label>
  )
}

/** The speed of the day playing: changes as you drag, sent to the server when you let go. */
function LiveSpeed({ speed, onCommit }: { speed: number; onCommit: (v: number) => void }) {
  const [value, setValue] = useState(speed)
  const editing = useRef(false)
  useEffect(() => { if (!editing.current) setValue(speed) }, [speed])
  const commit = () => {
    editing.current = false
    if (value !== speed) onCommit(value)
  }
  return <SpeedSlider inline value={value} onChange={(v) => { editing.current = true; setValue(v) }} onCommit={commit} />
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
  const [all, setAll] = useState(false)
  const everyone = rows.filter((r) => r.outcome === 'IN_PROGRESS').sort((a, b) => (b.minutesInEd ?? 0) - (a.minutesInEd ?? 0))
  const inEd = all ? everyone : everyone.slice(0, 3)
  return (
    <section className="card" aria-label="Patients in the ED">
      <h2>Top 3 longest in the ED <span className="muted small">click a patient to see their journey</span></h2>
      {inEd.length === 0 ? <p className="muted">Nobody in the ED.</p> : (
        <table className="table">
          <thead><tr><th>Patient</th><th>Came in with</th><th>Priority</th><th>Arrived</th><th>Now</th><th className="num">Time in ED</th></tr></thead>
          <tbody>
            {inEd.map((p) => (
              <tr key={p.patientId} title={p.story ?? undefined}>
                <td><button className="link" onClick={() => onPatient(runId, p.patientId)}>{p.patientId}</button></td>
                <td className="small">{p.reason ?? '—'}</td>
                <td><LevelBadge level={p.priorityLevel} /></td><td>{p.arrivedAt.clock}</td><td>{p.currentStage ?? '—'}</td>
                <td className="num">{minutes(p.minutesInEd)}</td>
              </tr>
            ))}
          </tbody>
        </table>
      )}
      {everyone.length > 3 && <button className="link" onClick={() => setAll(!all)}>{all ? 'Show the top 3' : `Show all ${everyone.length}`}</button>}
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
  useEffect(() => {
    if (status?.runId && runId !== status.runId && runId !== status.mirrorRunId) setRunId(status.runId)
  }, [runId, status?.runId, status?.mirrorRunId])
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
      policy: status.policy!, status: 'RUNNING', startedAt: '', stoppedAt: null, patients: 0,
      mirrorOf: status.mirrorOf, mirrorRunId: status.mirrorRunId, agentUsed: status.agentUsed })
  }
  const chosenShown = patientId != null && filtered.some((p) => p.patientId === patientId)

  /** Opens the typed patient number. "26", "026" and "patient 26" all mean 26. */
  function openTyped() {
    if (runId == null) return
    const raw = query.trim().toUpperCase()
    if (!raw) return
    const id = raw.replace(/^(ED-?|PATIENT\s*)/, '').replace(/^0+(?=\d)/, '')
    const found = patients.find((p) => p.patientId === id)
    if (!found) { setNotFound(`No patient ${id} on this day (yet).`); return }
    setNotFound(null)
    setQuery(found.patientId)
    onPatient(runId, found.patientId)
  }

  return (
    <>
      <section className="card simulation" aria-label="Find a patient">
        <h2>Find a patient journey</h2>
        <div className="simulation-controls journey-filters">
          <CurrentRunSwitch status={status} runId={runId} onChange={(id) => { setRunId(id); setJourney(null) }} />
          <label>Priority
            <select value={severity} onChange={(e) => setSeverity(e.target.value as SeverityFilter)}>
              {(Object.keys(SEVERITY_LABEL) as SeverityFilter[]).map((k) => <option key={k} value={k}>{SEVERITY_LABEL[k]}</option>)}
            </select>
          </label>
          <label>Status
            <select value={state} onChange={(e) => setState(e.target.value as StateFilter)}>
              {(Object.keys(STATE_LABEL) as StateFilter[]).map((k) => <option key={k} value={k}>{STATE_LABEL[k]}</option>)}
            </select>
          </label>
          <label className="patient-select">Patient number ({filtered.length} of {patients.length} match the filters)
            <span className="id-entry">
              <input value={query} placeholder="Type a patient number, e.g. 26, then Enter" list="ed-patient-ids"
                     onFocus={() => { choosing.current = true }} onBlur={() => { choosing.current = false }}
                     onChange={(e) => { setQuery(e.target.value); setNotFound(null) }}
                     onKeyDown={(e) => { if (e.key === 'Enter') openTyped() }} />
              <button className="primary" disabled={runId == null || !query.trim()} onClick={openTyped}>Open</button>
            </span>
            <datalist id="ed-patient-ids">
              {filtered.map((p) => <option key={p.patientId} value={p.patientId} label={p.reason ?? undefined} />)}
            </datalist>
          </label>
        </div>
        {notFound && <p className="error small">{notFound}</p>}
        {patientId && !chosenShown && filtered.length > 0 && (
          <p className="muted small">Patient {patientId}, shown below, is outside these filters.</p>
        )}
      </section>

      {journey && patientId ? <JourneyDetail journey={journey} /> : <p className="muted center">Pick a patient to see their journey.</p>}
      <details className="card more-card">
        <summary><h2>Whole-day numbers for this run</h2></summary>
        {metrics && <RunMetricsPanel metrics={metrics} />}
        {runId != null && <Findings token={token} runId={runId} guard={guard} />}
      </details>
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
        <h2>Patient {j.patientId} <span className={`badge outcome-${j.outcome.toLowerCase()}`}>{OUTCOME[j.outcome]}</span>
           <LevelBadge level={j.priorityLevel} />
          <span className="muted small"> · {j.pathwayLabel}</span></h2>
        <p className="verdict">{j.story ?? journeySentence(j)}</p>
        <div className="stats-row">
          <StatCard label={j.lengthOfStayMinutes != null ? 'Total time in the ED' : j.outcome === 'WALKED_OUT' ? 'Time before walking out' : 'Time in the ED so far'}
                    value={minutes(j.lengthOfStayMinutes ?? j.minutesInEdSoFar)} />
          <StatCard label="Wait to see a doctor" value={minutes(j.arrivalToFirstClinicianMinutes)} />
          <StatCard label="Waiting for staff or rooms" value={minutes(j.totalWaitMinutes)} tone={j.totalWaitMinutes > 60 ? 'warn' : undefined} />
          <StatCard label="Waiting for results or a bed" value={minutes(j.totalResultOrBedMinutes)} />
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

      <section className="card" aria-label="Next step">
        <h2>Next step</h2>
        <p className={j.next.known ? '' : 'uncertain'}>{j.next.known ? '' : 'Not known yet. '}{j.next.note}</p>
        {j.next.stages.length > 0 && <ul className="small">{j.next.stages.map((s) => <li key={s}>{s}</li>)}</ul>}
      </section>

      <details className="card more-card">
        <summary><h2>Show details: every stage, time per area, log</h2></summary>
        <section className="plain" aria-label="Time per area">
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

      <section className="plain" aria-label="Stages">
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
                <td className="small">{plainReason(s.delayReason)}</td>
              </tr>
            ))}
          </tbody>
        </table>
        {j.events.length > 0 && (
          <ul className="small journey-events">{j.events.map((e, i) => <li key={i}><strong>{e.type.replace(/_/g, ' ').toLowerCase()}</strong> · {plainReason(e.detail)}</li>)}</ul>
        )}
      </section>
      </details>
    </>
  )
}

/** "Patient 5 has been in the ED 381 min; the longest wait was 233 min for reassessment. Both doctors were busy." */
function journeySentence(j: Journey) {
  const total = j.lengthOfStayMinutes ?? j.minutesInEdSoFar
  const head = j.outcome === 'IN_PROGRESS' ? `Patient ${j.patientId} has been in the ED ${minutes(total)}`
    : j.outcome === 'WALKED_OUT' ? `Patient ${j.patientId} waited ${minutes(total)} and walked out`
      : `Patient ${j.patientId} spent ${minutes(total)} in the ED`
  const worst = [...j.stages].filter((s) => s.kind !== 'DELAY' && (s.waitMinutes ?? 0) > 0)
    .sort((a, b) => (b.waitMinutes ?? 0) - (a.waitMinutes ?? 0))[0]
  if (!worst || (worst.waitMinutes ?? 0) < 10) return `${head}, with little waiting.`
  const why = plainReason(worst.delayReason).split(/[:;]/)[0].trim()
  return `${head}. The longest wait was ${minutes(worst.waitMinutes)} for ${worst.label.toLowerCase()}.${why ? ' ' + why + '.' : ''}`
}

/** Engine wording to plain words: "all 2 PHYSICIAN-qualified staff busy" → "Both doctors were busy". */
const ROLE_WORD: Record<string, [string, string]> = {
  PHYSICIAN: ['doctor', 'doctors'], TRIAGE: ['triage nurse', 'triage nurses'], NURSING: ['nurse', 'nurses'],
  RADIOGRAPHY: ['radiographer', 'radiographers'], TRANSPORT: ['porter', 'porters'], REGISTRATION: ['clerk', 'clerks'],
  PHLEBOTOMY: ['lab tech', 'lab techs'],
}
function plainReason(text: string | null | undefined) {
  if (!text) return ''
  return text
    .replace(/all (\d+) ([A-Z_]+)-qualified staff busy/g, (_m, n: string, role: string) => {
      const w = ROLE_WORD[role] ?? [role.toLowerCase(), role.toLowerCase() + 's']
      return n === '1' ? `The only ${w[0]} was busy` : n === '2' ? `Both ${w[1]} were busy` : `All ${n} ${w[1]} were busy`
    })
    .replace(/\b[A-Z]+(?:_[A-Z]+)+\b/g, (m) => m.replace(/_/g, ' ').toLowerCase())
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
        `${t.name} > ${t.syntheticMinutes} min: ${t.violations} of ${t.denominator}`).join(', ')}. A median needs 5 values and a p90 20.</p>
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
  const [allColumns, setAllColumns] = useState(false)
  const [runs, setRuns] = useState<RunSummary[]>([])
  const [runId, setRunId] = useState<number | null>(status?.runId ?? null)
  const [severity, setSeverity] = useState<SeverityFilter>('ALL')
  const [state, setState] = useState<StateFilter>('ALL')
  const [summary, setSummary] = useState<RunSummaryView | null>(null)
  const [sort, setSort] = useState<{ key: SortKey; desc: boolean }>({ key: 'waitMinutes', desc: true })
  const liveRun = status?.running && status.runId === runId

  useEffect(() => { guard(() => edApi.runs(token)).then((r) => r && setRuns(r)) }, [guard, token, status?.runId])
  useEffect(() => {
    if (status?.runId && runId !== status.runId && runId !== status.mirrorRunId) setRunId(status.runId)
  }, [runId, status?.runId, status?.mirrorRunId])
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
      policy: status.policy!, status: 'RUNNING', startedAt: '', stoppedAt: null, patients: 0,
      mirrorOf: status.mirrorOf, mirrorRunId: status.mirrorRunId, agentUsed: status.agentUsed })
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
  return (
    <>
      <section className="card simulation" aria-label="Summary filters">
        <h2>Run summary {summary && <span className="muted small">at {summary.at.clock}{liveRun ? ' (live, updating)' : ''}</span>}</h2>
        <div className="simulation-controls journey-filters">
          <CurrentRunSwitch status={status} runId={runId} onChange={setRunId} />
          <label>Priority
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
            <StatCard label="Patients" value={summary.patients}
                      hint={`${summary.completed} completed · ${summary.walkedOut} walked out · ${summary.stillInEd} still in the ED`} />
            <StatCard label="Average time in the ED" value={minutes(summary.averageTimeInEdMinutes)} />
            <StatCard label="Average wait for staff or rooms" value={minutes(summary.averageWaitMinutes)}
                      tone={(summary.averageWaitMinutes ?? 0) > 30 ? 'warn' : undefined} />
            <StatCard label="Walked out" value={summary.walkedOut} tone={summary.walkedOut ? 'warn' : undefined} />
          </div>
          <p className="verdict center">{longestWaits(summary.stages)}</p>

          <details className="card more-card">
            <summary><h2>Show details: per stage and per area</h2></summary>
          <div className="stack">
            <section className="plain" aria-label="Per stage">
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
            <section className="plain" aria-label="Per area">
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
          </details>

          <section className="card" aria-label="Per patient">
            <h2>Every patient: what happened <span className="muted small">click a column to sort · click an ID for the full journey</span></h2>
            <label className="inline small"><input type="checkbox" checked={allColumns} onChange={(e) => setAllColumns(e.target.checked)} />
              {' '}Show every time column</label>
            <div className="table-scroll">
              <table className="table patient-stories">
                <thead><tr>
                  {th('patientId', 'Patient', false)}<th>Came in with</th>{th('priorityLevel', 'Priority', false)}{th('outcome', 'Status', false)}
                  {allColumns && <>{th('arrived', 'Arrived', false)}<th>Left</th></>}
                  {th('timeInEdMinutes', 'Time in ED')}{th('waitMinutes', 'Waiting')}
                  {allColumns ? <>{th('serviceMinutes', 'Served')}
                    {th('resultOrBedMinutes', 'Results / bed')}{th('arrivalToTriageMinutes', 'To triage')}
                    {th('arrivalToFirstClinicianMinutes', 'To first clinician')}</> : <th>What happened</th>}
                </tr></thead>
                <tbody>
                  {rows.map((r) => (
                    <tr key={r.patientId}>
                      <td><button className="link" onClick={() => runId != null && onPatient(runId, r.patientId)}>{r.patientId}</button></td>
                      <td className="small">{r.reason ?? '—'}</td>
                      <td><LevelBadge level={r.priorityLevel} /></td>
                      <td className="small">{OUTCOME[r.outcome]}{r.stillInEd && r.currentStage ? <div className="muted">{r.currentStage}</div> : null}</td>
                      {allColumns && <><td>{r.arrivedAt.clock}</td><td>{r.departedAt?.clock ?? '—'}</td></>}
                      <td className="num">{minutes(r.timeInEdMinutes)}{r.stillInEd ? ' so far' : ''}</td>
                      <td className="num">{minutes(r.waitMinutes)}</td>
                      {allColumns ? <>
                        <td className="num">{minutes(r.serviceMinutes)}</td>
                        <td className="num">{minutes(r.resultOrBedMinutes)}</td>
                        <td className="num">{minutes(r.arrivalToTriageMinutes)}</td>
                        <td className="num">{minutes(r.arrivalToFirstClinicianMinutes)}</td>
                      </> : <td className="small story">{r.story}</td>}
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
            <div className="export-buttons">
              <span className="muted small">Download as CSV (synthetic data, with the filters above):</span>
              <button onClick={() => exportCsv('patients')}>Per patient</button>
              <button onClick={() => exportCsv('stages')}>Per stage</button>
              <button onClick={() => exportCsv('areas')}>Per area</button>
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
        'arrival_to_first_clinician_min', 'what_happened'],
      rows.map((r) => [...context, r.patientId, r.priorityLevel, OUTCOME[r.outcome], r.currentStage, r.arrivedAt.clock,
        r.departedAt?.clock, r.timeInEdMinutes, r.stillInEd ? 'yes' : 'no', r.waitMinutes, r.serviceMinutes,
        r.resultOrBedMinutes, r.arrivalToTriageMinutes, r.arrivalToFirstClinicianMinutes, r.story]))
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

/** "Longest waits: First clinician assessment (avg 23 min, 10 waiting now), X-ray (avg 38 min)." */
function longestWaits(stages: { label: string; kind: string; averageWaitMinutes: number | null; waitingNow: number }[]) {
  const top = stages.filter((s) => s.kind !== 'DELAY' && (s.averageWaitMinutes ?? 0) >= 5)
    .sort((a, b) => (b.averageWaitMinutes ?? 0) - (a.averageWaitMinutes ?? 0)).slice(0, 3)
  if (top.length === 0) return 'No stage had a real wait.'
  return 'Longest waits: ' + top.map((s) => `${s.label} (avg ${minutes(s.averageWaitMinutes)}${s.waitingNow ? `, ${s.waitingNow} waiting now` : ''})`).join(', ') + '.'
}

function signed(v: number | null, unit = '') {
  if (v == null) return '—'
  const t = Number.isInteger(v) ? String(Math.abs(v)) : Math.abs(v).toFixed(1)
  return `${v > 0 ? '+' : v < 0 ? '−' : '±'}${t}${unit ? ' ' + unit : ''}`
}

function deltaClass(v: number | null, lowerIsBetter: boolean | null) {
  if (v == null || v === 0 || lowerIsBetter == null) return ''
  return (lowerIsBetter ? v < 0 : v > 0) ? 'delta-good' : 'delta-bad'
}

/** The current day only: a switch between its two runs (no list of older runs). */
function CurrentRunSwitch({ status, runId, onChange }: { status: EdStatus | null; runId: number | null; onChange: (id: number) => void }) {
  if (!status?.runId) return <span className="muted small">Start a day first.</span>
  const a = status.runId, b = status.mirrorRunId
  if (!b) return null
  return (
    <div className="subtabs" role="tablist" aria-label="Which run of the current day">
      {[[a, RUN_A_NAME], [b, RUN_B_NAME]].map(([id, name]) => (
        <button key={id} role="tab" aria-selected={runId === id} className={`subtab ${runId === id ? 'active' : ''}`}
                onClick={() => onChange(id as number)}>{name}</button>
      ))}
    </div>
  )
}

function MeasureTable({ title, measures, pair, note }: { title: string; measures: PairMeasure[]; pair: RunPair; note?: string }) {
  if (measures.length === 0) return null
  return (
    <section className={title ? 'card' : 'plain'} aria-label={title || 'Staff and rooms'}>
      {title && <h2>{title}</h2>}
      <table className="table">
        <thead><tr><th>Measure</th><th className="num" title={runName(pair.a)}>A · {runName(pair.a).split(' · ')[0]}</th><th className="num" title={runName(pair.b)}>B · {runName(pair.b).split(' · ')[0]}</th>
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

/** The full comparison of the current day's two runs, shown folded under "More numbers" in Live flow. */
function PairDetails({ pair, onPatient }: { pair: RunPair; onPatient: (runId: number, patientId: string) => void }) {
  const [onlyDiffering, setOnlyDiffering] = useState(true)
  const patients = pair.patients.filter((p) => !onlyDiffering || p.differs)
  const outcome = (o: string | null, still: boolean, t: number | null) =>
    o == null ? 'not arrived yet' : `${OUTCOME[o]} · ${minutes(t)}${still ? ' so far' : ''}`
  return (
    <div className="pair-details">
          <details className="card more-card" aria-label="Totals">
            <summary><h2>All totals</h2></summary>
            <table className="table">
              <thead><tr><th>Measure</th><th className="num" title={runName(pair.a)}>A · {runName(pair.a).split(' · ')[0]}</th><th className="num" title={runName(pair.b)}>B · {runName(pair.b).split(' · ')[0]}</th>
                <th className="num">Difference (B − A)</th></tr></thead>
              <tbody>
                {pair.measures.filter((m) => m.label !== 'Total time in the ED').map((m) => (
                  <tr key={m.label}><td>{m.label}</td>
                    <td className="num">{m.a == null ? '—' : `${m.a}${m.unit ? ' ' + m.unit : ''}`}</td>
                    <td className="num">{m.b == null ? '—' : `${m.b}${m.unit ? ' ' + m.unit : ''}`}</td>
                    <td className={`num ${deltaClass(m.difference, m.lowerIsBetter)}`}>{signed(m.difference, m.unit)}</td></tr>
                ))}
              </tbody>
            </table>
            <p className="muted small">Green: better in B. Red: worse in B.</p>
          </details>

          <MeasureTable title="Patients finished through the day" measures={pair.throughput.filter((m) => m.label.startsWith('Completed'))} pair={pair} />
          <details className="card more-card"><summary><h2>Staff and rooms used</h2></summary>
            <MeasureTable title="" measures={pair.resources} pair={pair}
              note="On duty: available to work. Busy: with a patient. Fewer hours on duty for the same or better results means fewer resources." />
          </details>

          <details className="card more-card" aria-label="Stages">
            <summary><h2>Per stage</h2></summary>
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
          </details>

          {pair.actionsA.length + pair.actionsB.length === 0
            ? <p className="muted small center">Nobody stepped in during either day.</p> : (
            <div className="columns">
              {pair.actionsA.length > 0 && <details className="card more-card" aria-label="Actions in A"><summary><h2>Actions in A</h2></summary><ActionList actions={pair.actionsA} /></details>}
              {pair.actionsB.length > 0 && <details className="card more-card" aria-label="Actions in B"><summary><h2>Actions in B <span className="muted small">{pair.actionsB.length}</span></h2></summary><ActionList actions={pair.actionsB} /></details>}
            </div>
          )}

          {pair.sameInputs && (
            <details className="card more-card" aria-label="Per patient">
              <summary><h2>Per patient <span className="muted small">{pair.patients.filter((p) => p.differs).length} of {pair.patients.length} patients
                went differently</span></h2></summary>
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
            </details>
          )}
    </div>
  )
}

// ---------------------------------------------------------------------------------------------- comparison

const isAiComparison = (b?: Policy, c?: Policy) => !!b && !!c && b.diagnostics === RUN_A_POLICY.diagnostics
  && b.advisor === RUN_A_POLICY.advisor && c.diagnostics === RUN_B_POLICY.diagnostics && c.advisor === RUN_B_POLICY.advisor
const TRAFFIC_CHOICES: [number, string][] = [[1.0, 'Normal day'], [1.4, 'Busy day'], [1.8, 'Very busy day']]

/**
 * Today's process vs the AI-improved day over many days: the same two fixed ways as "Start a day",
 * each day played both ways with the same patients. Only traffic and the number of days are chosen.
 */
function CompareView({ token, isManager, guard, configHash }: { token: string; isManager: boolean; guard: Guard; configHash: string | null }) {
  const [days, setDays] = useState(10)
  const [levels, setLevels] = useState<number[]>([1.0, 1.4, 1.8])
  const [result, setResult] = useState<StoredComparison | null>(null)
  const [past, setPast] = useState<ListedComparison[]>([])
  const [busy, setBusy] = useState(false)

  useEffect(() => { guard(() => edApi.comparisons(token)).then((r) => r && setPast(r)) }, [guard, token, result?.id])

  async function run() {
    setBusy(true)
    const r = await guard(() => edApi.compare(token, { seedCount: days, firstSeed: 1, trafficLevels: levels,
      baselineDiagnostics: RUN_A_POLICY.diagnostics, baselineAdvisor: RUN_A_POLICY.advisor,
      candidateDiagnostics: RUN_B_POLICY.diagnostics, candidateAdvisor: RUN_B_POLICY.advisor }))
    if (r) setResult(r)
    setBusy(false)
  }

  const toggle = (l: number) => setLevels(levels.includes(l) ? levels.filter((x) => x !== l) : [...levels, l].sort())
  const mine = past.filter((c) => {
    const q = c.request as { baseline?: Policy; candidate?: Policy }
    return isAiComparison(q.baseline, q.candidate)
  }).slice(0, 5)

  return (
    <>
      <section className="card simulation" aria-label="Comparison setup">
        <h2>{RUN_A_NAME} vs {RUN_B_NAME}, over many days</h2>
        <p className="small">Plays many days, each one twice with the same patients: {RUN_A_NAME.toLowerCase()} and the {RUN_B_NAME}.
          Takes a few seconds and costs nothing (no AI assistant).</p>
        {isManager ? (
          <div className="simulation-controls">
            <fieldset className="levels"><legend className="small muted">Traffic</legend>
              {TRAFFIC_CHOICES.map(([l, name]) => (
                <label key={l} className="inline"><input type="checkbox" checked={levels.includes(l)} onChange={() => toggle(l)} /> {name}</label>
              ))}
            </fieldset>
            <label>How many days
              <input type="number" min={1} max={30} value={days} onChange={(e) => setDays(Math.max(1, Math.min(30, Number(e.target.value))))} />
            </label>
            <button className="primary" disabled={busy || levels.length === 0} onClick={run}>{busy ? 'Running…' : 'Run comparison'}</button>
          </div>
        ) : <p className="muted small">Only the clinic manager can run comparisons. Earlier ones are listed below.</p>}
        {mine.length > 0 && (
          <div className="small">Saved results:
            <ul className="past-list">{mine.map((c) => (
              <li key={c.id}><button className="link" onClick={() => guard(() => edApi.comparison(token, c.id)).then((r) => r && setResult(r))}>
                #{c.id}</button>{pastLabel(c)} · {new Date(c.createdAt).toLocaleString([], { dateStyle: 'medium', timeStyle: 'short' })}</li>))}</ul></div>
        )}
      </section>
      {result && <ComparisonResult stored={result} configHash={configHash} />}
      {result && <Findings token={token} comparisonId={result.id} guard={guard} />}
    </>
  )
}

function trafficDay(t: number) {
  return t <= 1.1 ? 'Normal day' : t < 1.6 ? `Busy day (${t}× patients)` : `Very busy day (${t}× patients)`
}

/** "Patients needing tests left 55 min sooner; 1.2 more finished a day; walkouts 5.9% → 7.2%." */
function scenarioSentence(s: ComparisonScenario) {
  const parts: string[] = []
  const los = s.slices.filter((x) => /length of stay|time in the ED/i.test(x.metric) && x.medianDelta != null)
    .sort((a, b) => Math.abs(b.medianDelta!) - Math.abs(a.medianDelta!))[0]
  if (los && Math.abs(los.medianDelta!) >= 5)
    parts.push(`${/^all/i.test(los.slice) ? 'patients' : 'patients at ' + los.slice.toLowerCase()} typically left ${Math.abs(Math.round(los.medianDelta!))} min ${los.medianDelta! < 0 ? 'sooner' : 'later'}`)
  const done = Math.round((s.candidate.completedPerRun - s.baseline.completedPerRun) * 10) / 10
  if (Math.abs(done) >= 1) parts.push(`${Math.abs(done)} ${done > 0 ? 'more' : 'fewer'} patients finished a day`)
  if (s.baseline.walkoutRate !== s.candidate.walkoutRate) parts.push(`walkouts ${s.baseline.walkoutRate} → ${s.candidate.walkoutRate}`)
  return parts.length ? parts.join(', ') + '.' : 'No real difference.'
}

function pastLabel(item: ListedComparison) {
  const c = item.request as { baseline?: Policy; candidate?: Policy; seeds?: number[]; trafficLevels?: number[] }
  if (!c.baseline || !c.candidate) return ''
  return `${c.seeds ? ` · ${c.seeds.length} days` : ''}`
    + (c.trafficLevels ? ` · ${c.trafficLevels.map((t) => trafficDay(t).split(' (')[0].toLowerCase()).join(' + ')}` : '')
}

function ComparisonResult({ stored, configHash }: { stored: StoredComparison; configHash: string | null }) {
  const r: ComparisonReport = stored.report
  const older = configHash != null && r.configHash !== configHash
  return (
    <>
      <section className="card" aria-label="Comparison summary">
        <h2>Result #{stored.id}: {isAiComparison(r.baseline, r.candidate) ? `${RUN_A_NAME} vs ${RUN_B_NAME}`
          : `${policyLabel(r.baseline)} vs ${policyLabel(r.candidate)}`} <span className="muted small">{r.seeds.length} days per traffic level</span></h2>
        {older && <p className="older-note small">Made with older rules, before later changes. Run it again for today's numbers.</p>}
        <ul className="headline-list">
          {r.scenarios.map((s) => <li key={s.traffic}><strong>{trafficDay(s.traffic)}:</strong> {scenarioSentence(s)}</li>)}
        </ul>
        <details className="more"><summary>Every group that got a little worse ({r.worseSubgroups.length})</summary>
          {r.worseSubgroups.length > 0 ? <ul className="small">{r.worseSubgroups.map((w) => <li key={w}>{w}</li>)}</ul>
            : <p className="small">None.</p>}
          <p className="small muted">{stored.runIds.length} test days played.
            Only their settings are saved, and opening one in Patient journey replays it exactly.</p>
        </details>
      </section>
      {r.scenarios.map((s) => (
        <section key={s.traffic} className="card" aria-label={`${s.label} traffic`}>
          <h2>{trafficDay(s.traffic)} <span className="muted small">{s.arrivalsPerRunMin}–{s.arrivalsPerRunMax} patients a day</span></h2>
          {!s.inputsIdentical && <p className="error small">Warning: the two ways did not get identical patients here.</p>}
          <p className="verdict">{scenarioSentence(s)}</p>
          <table className="table">
            <thead><tr><th /><th>{RUN_A_NAME}</th><th>{RUN_B_NAME}</th></tr></thead>
            <tbody>
              <tr><td>Patients completed</td><td>{s.baseline.counts.completed} ({s.baseline.completedPerRun} per run)</td>
                <td>{s.candidate.counts.completed} ({s.candidate.completedPerRun} per run)</td></tr>
              <tr><td>Walked out</td><td>{s.baseline.walkoutRate}</td><td>{s.candidate.walkoutRate}</td></tr>
              <tr><td>Still in the ED at midnight</td><td>{s.baseline.counts.inProgress}</td><td>{s.candidate.counts.inProgress}</td></tr>
              {s.baseline.targets.map((t, i) => (
                <tr key={t.name}><td>{t.name} over {t.syntheticMinutes} min (synthetic target)</td>
                  <td>{t.violations} of {t.denominator}</td><td>{s.candidate.targets[i]?.violations} of {s.candidate.targets[i]?.denominator}</td></tr>
              ))}
            </tbody>
          </table>
          <details className="more"><summary>Show details: typical and slowest-10% times per group, and patient by patient</summary>
          <h2 className="spaced">Typical (median) and slowest 10% (p90), by route and priority <span className="muted small">minutes, — = too few patients</span></h2>
          <table className="table">
            <thead><tr><th>Measure</th><th>Patients</th><th>{RUN_A_NAME}</th><th>{RUN_B_NAME}</th><th className="num">Change (typical)</th><th>Verdict</th></tr></thead>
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
          <h2 className="spaced">The same patient both ways</h2>
          <table className="table">
            <thead><tr><th>Measure</th><th>Patients</th><th className="num">Patients compared</th><th className="num">Median change</th>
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
          </details>
        </section>
      ))}
      <section className="card sources">
        <h2>Limitations</h2>
        <ul className="small">{r.limitations.map((l) => <li key={l}>{l}</li>)}</ul>
      </section>
    </>
  )
}
