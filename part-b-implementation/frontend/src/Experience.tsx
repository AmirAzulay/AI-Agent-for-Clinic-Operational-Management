import { useEffect, useState } from 'react'
import { minutes, type Flow, type PatientRow, type RunSummaryView } from './edApi'

const rooms = [
  ['Registration','REGISTRATION','M6 5h12v16H6zM9 3h6v4H9zM9 12h6m-6 4h4'],
  ['Triage','TRIAGE VITALS','M2 12h5l3-9 4 18 3-9h5'],
  ['Assessment','FIRST_ASSESSMENT','M4 3v6a5 5 0 0 0 10 0V3M9 14v2a5 5 0 0 0 10 0v-4m-2-2a2 2 0 1 0 4 0 2 2 0 1 0-4 0'],
  ['Lab','LAB_DRAW LAB_RESULT','M8 3h8m-6 0v7L4 20h16l-6-10V3m-6 12h8'],
  ['X-ray','TRANSFER_TO_IMAGING IMAGING IMAGING_REPORT','M4 3h16v18H4zM12 6v12m-4-9 4-2 4 2m-8 4 4-2 4 2m-8 4 4-2 4 2'],
  ['Reassessment','REASSESSMENT','M4 10a8 8 0 1 1 2 8M4 4v6h6m-1 3 2 2 5-6'],
  ['Discharge','DISCHARGE','M12 4H4v16h8m-2-8h11m-5-5 5 5-5 5'],
  ['Bed wait','BED_WAIT','M3 5v15m0-4h18v4m0-4v-6h-9v6M6 11a2 2 0 1 0 4 0 2 2 0 1 0-4 0'],
  ['Ward transfer','TRANSFER_TO_WARD','M3 21V5h12v16M7 9h4M9 7v4m5 4h8l-3-3m3 3-3 3'],
]
const includes = (i:number,stage:string) => rooms[i][1].split(' ').includes(stage)

export function HospitalMap({flow, patients, open}: {flow:Flow; patients:PatientRow[]; open:(id:string)=>void}) {
  const [selected,select] = useState<number|null>(null)
  const [big,setBig]=useState(false)
  useEffect(()=>{
    if(!big)return
    const close=(e:KeyboardEvent)=>{if(e.key==='Escape')setBig(false)}
    window.addEventListener('keydown',close)
    return ()=>window.removeEventListener('keydown',close)
  },[big])
  const [still,setStill] = useState(false)
  const stations = rooms.map(([name,,path],i)=>{
    const stages=flow.stages.filter(s=>includes(i,s.stage))
    const people=patients.filter(p=>p.outcome==='IN_PROGRESS' && stages.some(s=>p.currentStage?.includes(s.label)))
    const waiting=stages.reduce((n,s)=>n+s.waiting,0)
    const active=stages.reduce((n,s)=>n+s.inProgress,0)
    const hot=stages.some(s=>s.stage===flow.bottleneck?.stage)
    return {name,path,stages,people,waiting,active,hot}
  })
  const index=selected ?? Math.max(0,stations.findIndex(s=>s.hot))
  const focus=stations[index]
  const staff=flow.resources.filter(r=>r.kind==='STAFF' && r.qualifications.some(q=>includes(index,q)))
  const drawn=new Set<string>()
  return <section className={big?"ward card expanded-map":"ward card"} onKeyDown={e=>{if(e.key==="Escape")setBig(false)}}>
    <div className="board-heading"><h2>Hospital map</h2><button onClick={()=>setBig(!big)}>{big?"Exit fullscreen":"Fullscreen"}</button><button onClick={()=>setStill(!still)}>{still?'Animate':'Freeze motion'}</button></div>
    <div className="map-key"><span>● In progress</span><span>● Waiting</span><span>◆ Bottleneck</span></div>
    <div className={'floor'+(still?' still':'')}>
      {stations.map(({name,path,waiting,active,hot},i)=>
        <button key={name} className={'room'+(hot?' hot':'')} aria-pressed={i===index && (selected!==null || hot)} onClick={()=>select(selected===i?null:i)}>
          <svg aria-hidden="true" viewBox="0 0 24 24"><path d={path}/></svg>
          <strong>{name}</strong><span>{waiting} waiting · {active} active</span>
        </button>)}
      {stations.flatMap(({people,stages},i)=>people.map((p,j)=>{
        const id=p.patientId
        const key=drawn.has(id)?id+'-'+i:id
        drawn.add(id)
        if(j>=8)return null
        const waits=stages.some(s=>p.currentStage?.includes(s.label+' (waiting)'))
        return <span key={key} aria-hidden="true" className={'person'+(waits?' waits':'')}
          style={{left:((i%3)+(j+1)/9)*100/3+'%',top:(Math.floor(i/3)+.83)*100/3+'%'}}/>
      }))}
    </div>
    <p className="muted small">Select a station to inspect it. Icons follow up to eight patients per station between updates. Tests may overlap.</p>
    <div className="inspect">
      <div className="board-heading"><h2>{selected===null&&!focus.hot?"No bottleneck reported":focus.name}</h2>{selected!==null && <button onClick={()=>select(null)}>Follow bottleneck</button>}</div>
      {selected===null && focus.hot && <p>{focus.waiting} waiting here · Longest wait {minutes(Math.max(...focus.stages.map(s=>s.oldestWaitMinutes??0)))} · Select the station for details</p>}
      {(selected!==null || big) && <>
      {focus.stages.map(s=><p key={s.stage}>{s.label} · {s.waiting} waiting · {s.inProgress} {s.kind==='DELAY'?'pending':'in care'}{s.waiting>0?' · Longest wait '+minutes(s.oldestWaitMinutes):''}</p>)}
      {focus.hot && <p className="warning-text">{flow.bottleneck?.explanation}</p>}
      {staff.length>0 && <p>{staff.filter(r=>r.state==='FREE').length} of {staff.length} qualified staff free</p>}
      {focus.people.map(p=><button className="patient-pill" key={p.patientId} onClick={()=>open(p.patientId)}>Patient {p.patientId} · P{p.priorityLevel} ↗</button>)}
      </>}
    </div>
    {flow.openExceptions.map(x=><p className="error" key={x}>{x} · No qualified staff available.</p>)}
  </section>
}

export function WaitChart({data}:{data:RunSummaryView}) {
  const bins=[0,15,30,60,120]
  const values=bins.map((v,i)=>data.rows.filter(r=>r.waitMinutes>=v && r.waitMinutes<(bins[i+1]??Infinity)).length)
  return <section className="card wait-chart"><h2>How long have patients waited?</h2>
    <p className="muted small">Total queue time per patient, in minutes. Ongoing visits include time so far.</p>
    <div>{values.map((n,i)=><div key={i}><b>{n}</b><i style={{height:4+74*n/Math.max(1,...values)}}/><span>{bins[i]}{i===4?'+':'–'+(bins[i+1]-1)}</span></div>)}</div>
  </section>
}

type Sample = { minute:number; clock:string; count:number }
const historyByRun = new Map<number,Sample[]>()
export function recordQueues(id:number, flow:Flow) {
  const series=historyByRun.get(id)??[]
  const point={...flow.now,count:flow.stages.reduce((n,s)=>n+s.waiting,0)}
  if(series.length && point.minute<series[series.length-1].minute)return
  if(series.length && point.minute===series[series.length-1].minute)series.pop()
  series.push(point)
  historyByRun.set(id,series)
  if(historyByRun.size>12)historyByRun.delete(historyByRun.keys().next().value!)
}

export function QueueTrend({id}:{id:number}) {
  const samples=historyByRun.get(id)??[]
  const [hover,setHover]=useState<number|null>(null)
  if(samples.length<2)return <p className="muted small">Queue history appears after two observed simulation minutes in this tab.</p>
  const start=samples[0], end=samples[samples.length-1], peak=Math.max(1,...samples.map(s=>s.count))
  const current=samples.find(s=>s.minute===hover)??end
  const x=(s:Sample)=>600*(s.minute-start.minute)/(end.minute-start.minute)
  const y=(s:Sample)=>100-95*s.count/peak
  return <section className="card trend">
    <div className="board-heading"><h2>Queue trend</h2><b>{current.clock} · {current.count} waiting</b></div>
    <svg viewBox="0 0 600 110" preserveAspectRatio="none" role="img" aria-label={`Observed queue from ${start.count} to ${end.count}`}
      onPointerLeave={()=>setHover(null)} onPointerMove={e=>{
        const rect=e.currentTarget.getBoundingClientRect()
        const t=600*(e.clientX-rect.left)/rect.width
        setHover(samples.reduce((a,b)=>Math.abs(x(a)-t)<Math.abs(x(b)-t)?a:b).minute)
      }}>
      <path d="M0 5H600M0 52H600M0 100H600" stroke="#e5e9f3"/>
      <polyline fill="none" stroke="#445be0" strokeWidth="2.5" vectorEffect="non-scaling-stroke" points={samples.map(s=>x(s)+','+y(s)).join(' ')}/>
      <path d={`M${x(current)} 0V105`} stroke="#087e7b" strokeDasharray="4 3"/>
    </svg>
    <div className="board-heading"><span>{start.clock}</span><span>{end.clock}</span></div>
    <p className="small muted">Observed service queues in this browser tab. Lines connect samples and may span skipped minutes. A patient can wait at multiple stages.</p>
  </section>
}
