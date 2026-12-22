import { useState } from 'react'
import { Icon } from './Design'

const source='https://www.rambam.org.il/emergency_room/'
const map='https://www.openstreetmap.org/?mlat=32.83338&mlon=34.98584#map=16/32.83338/34.98584'

function Location(){
  return <section className="case-location">
    <div><span className="case-label">Case study · Northern Israel</span>
      <h2>Rambam Health Care Campus</h2>
      <p>In Haifa, Rambam’s emergency department serves the north around the clock. As a regional trauma center, it handles urgent arrivals alongside everyday visits.</p>
      <a href={map} target="_blank" rel="noreferrer">Open location in OpenStreetMap ↗</a>
    </div>
    <a className="case-map" href={map} target="_blank" rel="noreferrer" aria-label="View Rambam in Haifa on OpenStreetMap">
      <svg viewBox="0 0 480 210" role="img" aria-label="Illustrated location on the Haifa coastline">
        <defs><pattern id="streets" width="55" height="38" patternUnits="userSpaceOnUse" patternTransform="rotate(-24)"><rect width="55" height="38" fill="#254962"/><path d="M0 0h55v38H0zM24 0v38" stroke="#40637a" strokeWidth="2" fill="none"/></pattern></defs>
        <rect width="480" height="210" fill="#105769"/>
        <path d="M-5 168L45 128 124 105 174 76 215 90 247 121 290 142 380 172 480 172V220H-5Z" fill="url(#streets)" stroke="#7bc9ca" strokeWidth="3"/>
        <path d="M0 199L121 145 205 128 302 167 380 192H480M165 210L240 139 280 178" fill="none" stroke="#7293a7" strokeWidth="5"/>
        <circle cx="190" cy="94" r="17" fill="#67e8d3" opacity=".28" className="locator-ring"/>
        <circle cx="190" cy="94" r="7" fill="#55efd5" stroke="white" strokeWidth="3"/>
        <g fill="white" fontWeight="700" fontSize="16"><text x="160" y="62">Rambam</text><text x="260" y="198">Haifa</text></g>
        <g fill="#b5e7eb" fontSize="13"><text x="326" y="100">Haifa Bay</text><text x="15" y="24">Location sketch</text></g>
      </svg>
    </a>
  </section>
}

const steps=[
  ['Reception','Register the visit','A patient arrives and the team opens a visit record. The simulation uses synthetic patient IDs.'],
  ['Triage','Who needs attention first?','Staff assess urgency. A patient with a more urgent problem can be seen before someone who arrived earlier.'],
  ['Care area','Different needs, different spaces','Rambam describes ambulatory care for mobile patients, bed-based care for people who need a bed, and critical care for patients who need intensive treatment.'],
  ['Tests','What information is missing?','A clinician may request lab work or imaging. A patient can be waiting for a result without physically occupying the lab.'],
  ['Outcome','Home or a hospital ward?','The team reviews the findings and decides whether to discharge the patient or admit them. An admitted patient may wait for a ward bed.']
]
const ai=[
  ['Observe','A queue starts to grow','Three patients are waiting for their first assessment. The agent reviews the queue and available resources.'],
  ['Decide','Request another doctor','The agent proposes paging an on-call doctor to help with assessments. A request alone adds no capacity.'],
  ['Validate','Check the request','The simulator checks whether the action is allowed and the resource is available. If a check fails, the request is blocked.'],
  ['Act','Page the doctor','An approved page goes out. The doctor can start treating patients only after arriving. A shorter wait is possible, never guaranteed.']
]

function Walkthrough({agent=false}:{agent?:boolean}){
  const [step,choose]=useState(0)
  const [blocked,block]=useState(false)
  const list=agent?ai:steps
  const [,headline,body]=list[step]
  const stopped=agent&&blocked&&step===3
  return <section className="case-tour">
    <div className="case-track" aria-label={agent?'Decision stages':'Patient journey'}>
      {list.map(([title],i)=><button key={title} aria-pressed={i===step} onClick={()=>choose(i)}><b>0{i+1}</b>{title}</button>)}
    </div>
    <div className="case-detail" aria-live="polite">
      <div><span className="case-label">{agent?'Illustrative AI decision':'Example patient journey'} · {step+1} of {list.length}</span>
        <h2>{stopped?'No page sent':headline}</h2>
        <p>{stopped?'The doctor was unavailable. The simulator rejected the request, so the current staff continue to handle the queue.':body}</p>
        {agent&&step>=2&&<label><input type="checkbox" checked={blocked} onChange={e=>block(e.target.checked)}/> Try an unavailable doctor</label>}
        <button className="case-next" onClick={()=>choose((step+1)%list.length)}>{step===list.length-1?'Start again':'Next · '+list[step+1][0]} →</button>
      </div>
      <div className="case-visual" aria-hidden="true">
        <span>{agent?'Assessment queue':'Patient visit'}</span>
        <svg viewBox="0 0 300 108">
          <path d="M30 54H264" stroke="#7293ab" strokeWidth="2" strokeDasharray="5 5"/>
          {(agent?[36,74,112]:[40+step*38]).map((x,i)=><g key={i} style={{transform:'translate('+x+'px,54px)'}}><circle cy="-12" r="10" fill="#ffc288"/><rect x="-13" y="1" width="26" height="24" rx="9" fill="#48dbc5"/></g>)}
          <rect x="214" y="20" width="66" height="68" rx="17" fill={stopped?'#ad4058':'#336086'}/>
          <path d={stopped?'M234 41l26 26m0-26-26 26':'M247 37v34M230 54h34'} stroke="white" strokeWidth="8"/>
        </svg>
        <strong>{agent?(stopped?'Request blocked':['3 waiting','Page proposed',blocked?'Doctor unavailable':'Doctor available','Page sent'][step]):list[step][0]}</strong>
      </div>
    </div>
  </section>
}

export default function Discover({page,running}:{page:string;running:boolean}){
  const start=<a className="case-go" href="#ed"><Icon name="play"/>{running?'Return to simulation':'Set up simulation'}</a>
  return <div className="case-study">
    {page==='overview'?<>
      <section className="case-hero">
        <span className="case-label">ClinicFlow AI · Braude College of Engineering</span>
        <h1>Can AI shorten the wait for care?</h1>
        <p>Follow a simulated emergency department through a busy day. See what the agent changes and compare patient outcomes with and without its help.</p>
        <div><a href="#department" className="case-go">Explore the department →</a>{start}</div>
      </section>
      <Location/>
      <a className="case-forward" href="#how-ai"><Icon name="ai"/> See how the AI responds to a growing queue →</a>
    </>:page==='department'?<>
      <header><span className="case-label">Rambam Health Care Campus · Haifa</span><h1>Emergency Department</h1>
        <p>In Israel, the emergency department is often called the Malrad. Explore how patients move through it and where delays can occur.</p></header>
      <div className="case-stats">{[['~95,000','Visits per year'],['64','Treatment beds'],['~70%','Discharged after initial care'],['24/7','Emergency care']].map(([n,t])=><div key={t}><strong>{n}</strong>{t}</div>)}</div>
      <details><summary>Hospital staffing and source</summary><p>Rambam lists 20 physicians and 68 nurses in its staffing complement. These figures describe the department as a whole. They do not indicate how many people are on a shift or set the simulator’s capacity.</p>
      <a href={source} target="_blank" rel="noreferrer">Rambam’s department profile (Hebrew) ↗</a></details>
      <Walkthrough/>
      <div className="case-links"><a href="#how-ai">How AI Works →</a>{start}</div>
    </>:<>
      <header><span className="case-label">ClinicFlow AI · Operations</span><h1>How AI Works</h1>
        <p>The agent helps manage queues and staff. Clinical decisions stay with clinicians. Try a staffing decision below without making a paid AI call.</p></header>
      <Walkthrough agent/>
      <details><summary>How do we know if the agent helped?</summary><p>Enable AI during setup to compare the same simulated arrivals with and without the agent. Check average waiting time, completed visits, patients who left before care, and staff hours. Faster care may require more staffing, and some days may show no improvement.</p></details>
      <div className="case-links"><a href="#department">Explore the patient journey</a>{start}</div>
    </>}
    <footer>Academic case study inspired by <a href={source} target="_blank" rel="noreferrer">Rambam’s Emergency Department</a>. All patients are synthetic. ClinicFlow AI is independent of Rambam. Hospital figures and the illustrated layout are for context only.</footer>
  </div>
}
