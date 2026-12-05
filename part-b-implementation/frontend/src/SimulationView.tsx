import { useEffect, useRef, useState } from 'react'
import { api, ApiError, SCENARIOS, scenarioLabel, type Scenario, type SimulationStatus } from './api'

const SCENARIO_KEYS = Object.keys(SCENARIOS) as Scenario[]
const SPEEDS = [
  { seconds: 5, label: '12× (1 sim-minute every 5 s)' },
  { seconds: 2, label: '30× (every 2 s)' },
  { seconds: 1, label: '60× (every second)' },
]
const MAX_TRAFFIC = 6
const TRAFFIC_MARKS = [1, 2, 3, 4, 5, 6]

const STOP_REASON: Record<NonNullable<SimulationStatus['stopReason']>, string> = {
  STOPPED: 'stopped',
  COMPLETED: 'finished its day',
  INTERRUPTED: 'interrupted by a server restart',
  ERROR: 'stopped after an error',
}

/** One line for the header of every tab: running or not, clock, scenario, traffic, mass-casualty event. */
export function SimulationPill({ status, onClick }: { status: SimulationStatus | null; onClick: () => void }) {
  const running = status?.running ?? false
  return (
    <button className="sim-pill" onClick={onClick} title="Open the Simulation tab">
      <span className={`dot ${running ? 'dot-live' : ''}`} aria-hidden />
      {status?.runId ? (
        <span>
          {running ? `Day ${status.simDay}, ${status.simClock}` : 'Simulation stopped'}
          {running && <> · {scenarioLabel(status.scenario)} · {formatTraffic(status.trafficMultiplier)}</>}
        </span>
      ) : <span>No simulation</span>}
      {status?.massCasualty && <span className="badge severity-critical">Mass-casualty event</span>}
    </button>
  )
}

function formatTraffic(value: number | null) {
  return value == null ? '' : `${Number.isInteger(value) ? value : value.toFixed(1)}× traffic`
}

/** Status, scenario, traffic bar and mass-casualty button. Controls for the clinic manager only. */
export default function SimulationView({ token, status, isManager, onChange, onUnauthorized }: {
  token: string
  status: SimulationStatus | null
  isManager: boolean
  onChange: () => void
  onUnauthorized: () => void
}) {
  const [scenario, setScenario] = useState<Scenario>('NORMAL')
  const [traffic, setTraffic] = useState(1)
  const [speed, setSpeed] = useState(5)
  const [seed, setSeed] = useState('')
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState<string | null>(null)
  const editingTraffic = useRef(false)
  const pendingTraffic = useRef<ReturnType<typeof setTimeout> | null>(null)

  const running = status?.running ?? false
  const liveTraffic = status?.trafficMultiplier ?? null

  // While a run goes, the bar shows the run's traffic (someone else may change it too).
  useEffect(() => {
    if (running && liveTraffic != null && !editingTraffic.current) setTraffic(liveTraffic)
  }, [running, liveTraffic])

  useEffect(() => () => { if (pendingTraffic.current) clearTimeout(pendingTraffic.current) }, [])

  async function run(action: () => Promise<unknown>) {
    setBusy(true)
    setError(null)
    try {
      await action()
      onChange()
    } catch (e) {
      if (e instanceof ApiError && e.status === 401) onUnauthorized()
      else setError(e instanceof Error ? e.message : String(e))
    } finally {
      setBusy(false)
    }
  }

  function chooseScenario(next: Scenario) {
    setScenario(next)
    setTraffic(SCENARIOS[next].defaultTraffic)
  }

  function moveTraffic(value: number) {
    setTraffic(value)
    if (!running) return
    // Apply to the running simulation shortly after the bar stops moving.
    editingTraffic.current = true
    if (pendingTraffic.current) clearTimeout(pendingTraffic.current)
    pendingTraffic.current = setTimeout(async () => {
      await run(() => api.setTraffic(token, value))
      editingTraffic.current = false
    }, 350)
  }

  const progress = status?.maxTicks ? Math.min(100, Math.round((status.tick / status.maxTicks) * 100)) : 0
  const shown = running && status?.scenario ? (status.scenario as Scenario) : scenario
  const info = SCENARIOS[shown]

  return (
    <>
      <section className="card simulation" aria-label="Simulation status">
        <div className="simulation-status">
          <span className={`dot ${running ? 'dot-live' : ''}`} aria-hidden />
          {status?.runId ? (
            <span>
              <strong>{running ? 'Simulation running' : `Simulation ${STOP_REASON[status.stopReason ?? 'STOPPED']}`}</strong>
              {' · '}Day {status.simDay}, {status.simClock}
              {' · '}{scenarioLabel(status.scenario)}
              {running && <> · {formatTraffic(status.trafficMultiplier)}</>}
              <span className="muted small"> · seed {status.seed} · run #{status.runId}</span>
            </span>
          ) : (
            <span><strong>No simulation yet.</strong> <span className="muted">The clinic is empty until a run starts.</span></span>
          )}
        </div>
        {status?.runId && status.maxTicks ? (
          <div className="bar thin" title={`${status.tick} of ${status.maxTicks} simulated minutes`}>
            <div className="bar-fill" style={{ width: `${progress}%` }} />
          </div>
        ) : null}
        {status?.massCasualty && (
          <p className="mass-casualty">
            <strong>Mass-casualty event</strong> since {status.massCasualty.startedClock}
            {status.massCasualty.manual ? ' (started by the clinic manager)' : ' (War scenario)'}:
            Emergency and Orthopedics flooded with injured patients until about {status.massCasualty.endsClock}.
          </p>
        )}
      </section>

      <section className="card simulation" aria-label="Traffic">
        <h2>Traffic</h2>
        <label className="traffic">
          <span>
            <strong className="traffic-value">{traffic.toFixed(1)}×</strong>
            {' '}{traffic === 1 ? 'a regular day' : `${Math.round(traffic * 373)} arrivals a day instead of 373`}
          </span>
          <input type="range" min={1} max={MAX_TRAFFIC} step={0.5} value={traffic} list="traffic-marks"
                 disabled={!isManager}
                 onChange={(e) => moveTraffic(Number(e.target.value))} aria-label="Traffic multiplier" />
          <datalist id="traffic-marks">{TRAFFIC_MARKS.map((m) => <option key={m} value={m} />)}</datalist>
          <span className="traffic-scale muted small">{TRAFFIC_MARKS.map((m) => <span key={m}>{m}×</span>)}</span>
        </label>
        <p className="muted small">
          1× is Rambam Health Care Campus's 2022 average day, about 373 emergency visits (292 adults, 81 children),
          busiest late morning. {running ? 'Changes apply to the running simulation within a few seconds.' : 'The run starts at this level; you can change it while it runs.'}
          {' '}Mass-casualty events come on top and are not scaled by this bar.
        </p>
        {isManager && running && (
          <div>
            <button className="danger" disabled={busy || !!status?.massCasualty}
                    onClick={() => run(() => api.triggerMassCasualty(token))}>
              Start a mass-casualty event now
            </button>
            <span className="muted small"> Floods Emergency (up to 6×) and Orthopedics (4×) for about two simulated hours, mostly urgent patients.</span>
          </div>
        )}
      </section>

      <section className="card simulation" aria-label="Scenario">
        <h2>Scenario</h2>
        {isManager && !running ? (
          <div className="simulation-controls">
            <label>Scenario
              <select value={scenario} onChange={(e) => chooseScenario(e.target.value as Scenario)}>
                {SCENARIO_KEYS.map((s) => <option key={s} value={s}>{SCENARIOS[s].label}</option>)}
              </select>
            </label>
            <label>Speed
              <select value={speed} onChange={(e) => setSpeed(Number(e.target.value))}>
                {SPEEDS.map((s) => <option key={s.seconds} value={s.seconds}>{s.label}</option>)}
              </select>
            </label>
            <label>Seed (optional)
              <input inputMode="numeric" placeholder="random" value={seed}
                     onChange={(e) => setSeed(e.target.value.replace(/[^0-9]/g, ''))} />
            </label>
            <button className="primary" disabled={busy} onClick={() => run(() => api.startSimulation(token, {
              scenario, tickIntervalSeconds: speed, trafficMultiplier: traffic, ...(seed ? { seed: Number(seed) } : {}),
            }))}>
              Start simulation
            </button>
          </div>
        ) : null}
        {info && <p><strong>{info.label}.</strong> {info.description}</p>}
        {isManager && running && (
          <button className="danger" disabled={busy} onClick={() => run(() => api.stopSimulation(token))}>Stop simulation</button>
        )}
        {isManager && !running && <p className="muted small">Starting a run resets the clinic: patients cleared, rooms, doctors and stock back to their starting values.</p>}
        {!isManager && <p className="muted small">Only the clinic manager can start or stop the simulation.</p>}
        {error && <p className="error">{error}</p>}
      </section>

      <section className="card sources">
        <h2>Where the numbers come from</h2>
        <ul className="small">
          <li>Regular day: Rambam 2022, 106,641 adult emergency patients and 29,550 pediatric emergency visits (AFORAM, "Rambam HCC 2022 in numbers").</li>
          <li>War: adult visits −13.5%, children −19.5%, more level 1–3 cases at a Gaza-border hospital, Oct 2023 – Nov 2024 (BMC Emergency Medicine, 2026); Clalit, first month of the war: general ED −12%, pediatric −30%.</li>
          <li>COVID-19: Sheba ED visits −18.5%, March–October 2020; Shaare Zedek pediatric ED −45%, March–April 2020.</li>
          <li>Mass-casualty size and timing, doctors in isolation and longer COVID treatments are assumptions, not measured values.</li>
        </ul>
      </section>
    </>
  )
}
