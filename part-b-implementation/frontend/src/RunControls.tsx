import { useEffect, useRef, useState } from 'react'
import { api, ApiError, type SimulationStatus } from './api'

export const MAX_TRAFFIC = 6
/** Traffic levels the slider offers, in half steps. */
const TRAFFIC_LEVELS = Array.from({ length: (MAX_TRAFFIC - 1) * 2 + 1 }, (_, i) => 1 + i / 2)
/** Speeds the slider offers: 1 is real time. */
export const SPEEDS = [1, 2, 5, 10, 20, 30, 60]
const REGULAR_DAY = 373

export interface StartValues { traffic: number; speed: number }

function formatX(value: number) {
  return `${Number.isInteger(value) ? value : value.toFixed(1)}×`
}

export function describeSpeed(speed: number) {
  if (speed === 1) return 'real time: a simulated minute takes a real minute'
  const minutes = Math.round((24 * 60) / speed)
  const day = minutes >= 60 ? `${Math.floor(minutes / 60)} h ${minutes % 60 ? `${minutes % 60} min` : ''}` : `${minutes} min`
  return `${speed} simulated minutes per real minute; a day takes ${day.trim()}`
}

export function describeTraffic(traffic: number) {
  return traffic === 1 ? 'a regular day (≈373 arrivals)' : `≈${Math.round(traffic * REGULAR_DAY)} arrivals a day instead of 373`
}

/**
 * A slider for a run setting. While a run goes it shows the run's value and sends a change shortly
 * after the slider stops moving; before a run it edits the value the next run starts with.
 */
function Setting({ label, liveValue, startValue, onStartValue, values, describe, disabled, commit, compact }: {
  label: string
  /** The values the slider steps through, in order. */
  values: number[]
  liveValue: number | null
  startValue: number
  onStartValue: (v: number) => void
  describe: (v: number) => string
  disabled: boolean
  commit: (v: number) => Promise<void>
  compact?: boolean
}) {
  const running = liveValue != null
  const [value, setValue] = useState(running ? liveValue : startValue)
  const editing = useRef(false)
  const pending = useRef<ReturnType<typeof setTimeout> | null>(null)

  useEffect(() => {
    if (editing.current) return
    setValue(running ? liveValue : startValue)
  }, [running, liveValue, startValue])
  useEffect(() => () => { if (pending.current) clearTimeout(pending.current) }, [])

  function move(v: number) {
    setValue(v)
    if (!running) {
      onStartValue(v)
      return
    }
    editing.current = true
    if (pending.current) clearTimeout(pending.current)
    pending.current = setTimeout(async () => {
      try {
        await commit(v)
      } finally {
        editing.current = false
      }
    }, 350)
  }

  // The slider moves over positions; each position is one of the values.
  const nearest = (v: number) => values.reduce((best, x, i) => Math.abs(x - v) < Math.abs(values[best] - v) ? i : best, 0)
  return (
    <label className={`setting ${compact ? 'compact' : ''}`}>
      <span><span className="setting-label">{label}</span> <strong className="setting-value">{formatX(value)}</strong>{' '}
        <span className="muted small">{describe(value)}</span></span>
      <input type="range" min={0} max={values.length - 1} step={1} value={nearest(value)} disabled={disabled}
             onChange={(e) => move(values[Number(e.target.value)])} aria-label={label} />
      {!compact && <span className="setting-scale muted small">{values.map((m) => <span key={m}>{Number.isInteger(m) ? formatX(m) : ""}</span>)}</span>}
    </label>
  )
}

/** Speed and traffic sliders; on the Overview while a run goes, and on the Simulation tab. */
export default function RunControls({ token, status, isManager, start, onStart, onChange, onUnauthorized, compact }: {
  token: string
  status: SimulationStatus | null
  isManager: boolean
  start: StartValues
  onStart: (values: StartValues) => void
  onChange: () => void
  onUnauthorized: () => void
  compact?: boolean
}) {
  const [error, setError] = useState<string | null>(null)
  const running = status?.running ?? false

  async function send(action: () => Promise<unknown>) {
    setError(null)
    try {
      await action()
      onChange()
    } catch (e) {
      if (e instanceof ApiError && e.status === 401) onUnauthorized()
      else setError(e instanceof Error ? e.message : String(e))
    }
  }

  return (
    <div className={`run-controls ${compact ? 'compact' : ''}`}>
      <Setting label="Speed" values={SPEEDS} compact={compact}
               liveValue={running ? status?.speed ?? 1 : null}
               startValue={start.speed} onStartValue={(speed) => onStart({ ...start, speed })}
               describe={describeSpeed} disabled={!isManager}
               commit={(v) => send(() => api.setSpeed(token, v))} />
      <Setting label="Traffic" values={TRAFFIC_LEVELS} compact={compact}
               liveValue={running ? status?.trafficMultiplier ?? 1 : null}
               startValue={start.traffic} onStartValue={(traffic) => onStart({ ...start, traffic })}
               describe={describeTraffic} disabled={!isManager}
               commit={(v) => send(() => api.setTraffic(token, v))} />
      {error && <p className="error">{error}</p>}
    </div>
  )
}
