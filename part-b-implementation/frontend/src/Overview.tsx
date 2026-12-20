import { useState } from 'react'
import { Icon } from './Design'


function Wing({ x, y, floors, sign = false }: { x: number; y: number; floors: number; sign?: boolean }) {
  const h = 23 * floors + 18
  return <g transform={`translate(${x} ${y})`}>
    <path d={`M0 0l112 48v${h}L0 ${h}Z`} fill="#edf5ff"/>
    <path d={`M112 48l86-37v${h}l-86 37Z`} fill="#89a6f2"/>
    {Array.from({length:floors},(_,i) => <g key={i} transform={`translate(0 ${i*23+10})`}>
      <g transform="matrix(1 .428 0 1 0 0)">
        <rect x="8" width="96" height="14" fill="#3453be"/>
        {[0,1,2,3,4,5].map(j=><rect key={j} x={10+j*16} y="2" width="13" height="12" fill={(j+i)%4===0?'#8edaf8':'#5d8ae3'}/>)}
      </g>
      <g transform="matrix(1 -.43 0 1 112 48)">
        {[0,1,2,3,4].map(j=><rect key={j} x={5+j*16} width="12" height="14" fill="#3b55b1"/>)}
      </g>
    </g>)}
    <path d="M-4 0 86-39 202 11 112 50Z" fill="#fff" stroke="#d8e6ff" strokeWidth="3"/>
    <path d="M14 0 86-30 181 11 112 40Z" fill="#d3e4ff"/>
    {sign ? <g transform="matrix(1 .428 -1 .428 99 6)">
      <circle r="33" fill="#3955db"/><path d="M-21 0h42M0-21v42" stroke="white" strokeWidth="12"/>
    </g> : <path d="m56-3 35-15 43 18-35 15Z" fill="#a9c2f8" stroke="#fff" strokeWidth="3"/>}
  </g>
}

export function Campus() {
  return <svg className="campus" viewBox="0 0 570 350" aria-hidden="true">
    <path d="M4 201 265 90 565 218 299 335Z" fill="#b4c7fb" opacity=".52"/>
    <path d="M4 188 265 77 565 205 299 322Z" fill="#f8fbff" stroke="#cbdafa" strokeWidth="2"/>
    <path d="m44 195 245 105 232-100" fill="none" stroke="#bdcff9" strokeWidth="25" strokeLinejoin="round"/>
    <path d="m44 195 245 105 232-100" fill="none" stroke="white" strokeWidth="2" strokeDasharray="9 8" className="traffic-line"/>
    <Wing x={313} y={112} floors={3}/>
    <Wing x={169} y={48} floors={6} sign/>
    <Wing x={65} y={118} floors={2}/>
    <Wing x={224} y={172} floors={2}/>
    <g transform="matrix(1 .428 0 1 239 208)">
      <rect width="74" height="22" fill="#3052a4"/>
      <path d="M37 0v22" stroke="white" strokeWidth="2"/>
      <rect x="-8" y="-9" width="90" height="15" rx="2" fill="#e64b68"/>
      <text x="37" y="2" textAnchor="middle" fill="white" fontWeight="800" fontSize="9" letterSpacing="1">EMERGENCY</text>
    </g>
    {[[61,177],[105,203],[180,237],[405,225],[441,210],[480,195],[354,275]].map(([x,y],i)=>
      <g key={i} transform={`translate(${x} ${y})`}><ellipse rx="14" ry="6" fill="#a6bedf"/>
        <path d="M0 0v-28" stroke="#20578a" strokeWidth="4"/><ellipse cy="-30" rx="13" ry="21" fill={i%2?'#14ac99':'#37c8b1'}/>
        <path d="M0-9Q-24-26 0-51Z" fill="#087985" opacity=".35"/></g>)}
    <g transform="translate(208 259)">
      <path d="m0 0 44 19 22-10-44-19Z" fill="#899fda"/>
      <path d="M0-22 20-31 52-17 32-8Z" fill="white"/>
      <path d="M0-22 32-8 37 2 44 5v12L0-2Z" fill="#f9fcff"/>
      <path d="M32-8 52-17 65-3V8L44 17V5L37 2Z" fill="#81a1eb"/>
      <path d="m36-6 15-7 9 10-16 7Z" fill="#283e82"/>
      <path d="M12-11l10 4m-5-7v10" stroke="#ec4963" strokeWidth="3"/>
      <path d="m26-17 9-4" stroke="#e94168" strokeWidth="5"/>
      <circle cx="8" cy="1" r="5" fill="#24355e"/><circle cx="35" cy="12" r="5" fill="#24355e"/>
    </g>
  </svg>
}

const routes = [
  ['Arrival','Registration','The department records each simulated arrival.','journey'],
  ['Triage','Priority & vitals','Urgency determines who needs attention first.','flow'],
  ['Assessment','Doctor review','Patients may need lab work, imaging or both.','staff'],
  ['Next steps','Discharge or ward','Track completed visits and those who leave early.','summary'],
] as const
const architecture = [
  ['Dashboard','React + TypeScript','Managers start runs and inspect individual journeys.','summary'],
  ['Simulator','Spring Boot','The engine advances time, queues and staff shifts.','flow'],
  ['Decisions','Rules + optional AI','The backend validates proposed actions before applying them.','ai'],
  ['History','PostgreSQL','Saved events let you compare runs and review outcomes.','compare'],
] as const

export default function Overview() {
  const [system, setSystem] = useState(false)
  const [paused, setPaused] = useState(false)
  return <div className={paused ? 'overview paused' : 'overview'}>
    <section className="welcome">
      <div>
        <span className="eyebrow">Emergency department simulator</span>
        <h1>Can AI help patients<br/><em>wait less?</em></h1>
        <p>Follow patients through a simulated clinic, then compare the same day with and without AI assistance.</p>
        <a className="launch" href="#ed">Open simulation <span>→</span></a>
        <a className="discover" href="#ed-ai">Compare AI results →</a>
      </div>
    </section>
    <div className="shortcuts">
      <a href="#ed-journey"><Icon name="journey"/>Find a patient <span>↗</span></a>
      <a href="#ed-summary"><Icon name="summary"/>Review results <span>↗</span></a>
      <a href="#resources"><Icon name="staff"/>Staff and rooms <span>↗</span></a>
    </div>
    <details className="card"><summary>Explore the architecture and patient flow</summary>
    <section className={'explainer'+(paused?' paused':'')}>
      <div className="explain-top">
        <h2>How it works</h2>
        <div className="diagram-options">
          <button aria-pressed={!system} onClick={()=>setSystem(false)}>Patient flow</button>
          <button aria-pressed={system} onClick={()=>setSystem(true)}>Architecture</button>
        </div>
        <button className="pause-path" onClick={()=>setPaused(!paused)}>{paused?'Play':'Pause'} animation</button>
      </div>
      <ol key={String(system)} className="diagram">
        {(system?architecture:routes).map(([name,subtitle,copy,icon],i)=><li key={name}>
          <div className="waypoint"><Icon name={icon}/></div>
          <small>0{i+1} / {subtitle}</small><h3>{name}</h3><p>{copy}</p>
        </li>)}
      </ol>
    </section>

    </details>
    <details className="card"><summary>How we measure success</summary><section className="research">
      <div><span className="eyebrow">Research question</span><h2>Can we reduce waits without increasing walkouts?</h2>
      <p>Both runs start with the same patients and scheduled staff. The agent can change the order of tests or call for extra help. Check the results for each priority level to see who benefits.</p></div>
      <dl><div><dt>01</dt><dd><b>Waiting time</b>How long until a clinician sees the patient?</dd></div>
        <div><dt>02</dt><dd><b>Completed visits</b>How many patients finish their visit?</dd></div>
        <div><dt>03</dt><dd><b>Walkouts</b>How many leave before seeing a clinician?</dd></div></dl>
    </section></details>
    <a href="#about">Meet the team at Braude College →</a>
    <p className="small muted">All patient data is synthetic. This simulator is for learning and research.</p>
  </div>
}
