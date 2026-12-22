const paths = {
  hospital:'M4 21V3h16v18H4Zm5 0v-6h6v6M9 9h6m-3-3v6',
  settings:'M3 6h4m4 0h10M3 18h10m4 0h4M7 6a2 2 0 1 0 4 0 2 2 0 1 0-4 0m6 12a2 2 0 1 0 4 0 2 2 0 1 0-4 0',
  home: 'M3 3h7v7H3zM14 3h7v7h-7zM3 14h7v7H3zM14 14h7v7h-7z',
  flow: 'M2 12h5l3-8 4 16 3-8h5',
  ai: 'M10 3q0 9 9 9-9 0-9 9 0-9-9-9 9 0 9-9ZM19 2v6m-3-3h6',
  oncall: 'M5 17h14l-2-4V9a5 5 0 0 0-10 0v4l-2 4Zm5 3q2 2 4 0M12 2v2',
  journey: 'M3 6a3 3 0 1 0 6 0 3 3 0 1 0-6 0M9 6h8a3 3 0 0 1 0 6H7a3 3 0 0 0 0 6h8m0 0a3 3 0 1 0 6 0 3 3 0 1 0-6 0',
  summary: 'M4 3v18h17M9 16v-5m5 5V5m5 11V8',
  compare: 'M3 6h15l-3-3m3 3-3 3m6 9H6l3 3m-3-3 3-3',
  staff: 'M3 20v-2a5 5 0 0 1 5-5h2a5 5 0 0 1 5 5v2M5 7a4 4 0 1 0 8 0 4 4 0 1 0-8 0m12-3q5 3 0 6m1 4q4 1 3 6',
  play: 'M6 4v16l13-8Z',
}
export function Icon({ name }: { name: keyof typeof paths }) {
  return <svg aria-hidden="true" width="18" height="18" viewBox="0 0 24 24" fill={name === 'play' ? 'currentColor' : 'none'}
    stroke="currentColor" strokeWidth="1.8" strokeLinecap="round" strokeLinejoin="round"><path d={paths[name]} /></svg>
}

export function Brand() {
  return <div className="brand"><img alt="" width="38" height="38" src="/clinic.svg" />ClinicFlow AI</div>
}
/** Illustrative time bands for the simulated day, independent of the viewer's timezone. */
export function DayClock({ clock, running }: { clock: string; running: boolean }) {
  const [hour, minute] = clock.split(':').map(Number)
  const t = hour + minute / 60
  const phase = t >= 20 || t < 6 ? 'Night' : t >= 17 ? 'Evening' : t >= 12 ? 'Afternoon' : 'Morning'
  const progress = Math.max(0, Math.min(1, (t - 6) / 14))
  const moon = t < 6 ? t + 4 : Math.max(0, t - 20)
  return (
    <span className={'day-clock ' + phase.toLowerCase() + (running ? ' ticking' : '')}
          title={'Simulation time · ' + clock + ' · ' + phase}>
      <svg viewBox="0 0 52 32" width="52" height="32" aria-hidden="true">
        <g className="clock-stars" fill="currentColor">
          <circle cx="5" cy="9" r="1"/><circle cx="22" cy="5" r="1.1"/><circle cx="43" cy="15" r="1"/>
          <path d="m34 3 1 3 3 1-3 1-1 3-1-3-3-1 3-1Z"/>
        </g>
        <g className="clock-sun" style={{transform:`translate(${9+34*progress}px,${23-12*Math.sin(progress*Math.PI)}px)`}}>
          <circle r="6" fill="#ffac18"/>
          <g className="rays" stroke="#ed8500" strokeWidth="1.6" strokeLinecap="round">
            {Array.from({length:8},(_,i)=><path key={i} d="M0-8v-2" transform={`rotate(${45*i})`}/>)}
          </g>
        </g>
        <path className="clock-moon" fill="#fff2bc" d="M4-8a8.6 8.6 0 1 0 5 11A7.7 7.7 0 0 1 4-8Z"
              style={{transform:`translate(${10+3*moon}px,${19-9*Math.sin(moon*Math.PI/10)}px)`}}/>
        <path fill="currentColor" opacity=".25" d="M0 26Q12 14 25 24T52 20V32H0Z"/>
        <path fill="currentColor" opacity=".48" d="M0 27Q11 31 28 24T52 26V32H0Z"/>
      </svg>
      <span><b>{clock}</b><small>{phase}</small></span>
    </span>
  )
}
