import { Malrad } from './Malrad'
import { useEffect, useState } from 'react'
import { minutes, type Flow, type PatientRow, type RunSummaryView } from './edApi'

const rooms = [
  ['Registration','REGISTRATION'],
  ['Triage','TRIAGE VITALS'],
  ['Assessment','FIRST_ASSESSMENT'],
  ['Lab','LAB_DRAW LAB_RESULT'],
  ['X-ray','TRANSFER_TO_IMAGING IMAGING IMAGING_REPORT'],
  ['Reassessment','REASSESSMENT'],
  ['Discharge','DISCHARGE'],
  ['Bed wait','BED_WAIT'],
  ['Ward transfer','TRANSFER_TO_WARD'],
]
const includes = (i:number,stage:string) => rooms[i][1].split(' ').includes(stage)

export function HospitalMap({flow, patients, open, highlight, activity, notice}: {activity?:React.ReactNode;notice?:string;highlight?:string; flow:Flow; patients:PatientRow[]; open:(id:string)=>void}) {
  const [selected,select] = useState<number|null>(null)
  const [big,setBig]=useState(false)
  useEffect(()=>{
    if(!big)return
    const close=(e:KeyboardEvent)=>{if(e.key==='Escape')setBig(false)}
    window.addEventListener('keydown',close)
    return ()=>window.removeEventListener('keydown',close)
  },[big])
  const current = rooms.map(([name],i)=>{
    const stages=flow.stages.filter(s=>includes(i,s.stage))
    const people=patients.filter(p=>p.outcome==='IN_PROGRESS' && stages.some(s=>p.currentStage?.split(', ').some(part=>part===s.label||part===s.label+' (waiting)')))
    const waiting=stages.reduce((n,s)=>n+s.waiting,0)
    const active=stages.reduce((n,s)=>n+s.inProgress,0)
    const hot=stages.some(s=>s.stage===flow.bottleneck?.stage)
    return {name,stages,people,waiting,active,hot}
  })
  const [snapshot,setSnapshot]=useState<{flow:Flow;stations:typeof current;marked:number}|null>(null)
  const still=!!snapshot
  const stations=snapshot?.stations??current
  const index=selected ?? Math.max(0,stations.findIndex(s=>s.hot))
  const focus=stations[index]
  const staff=(snapshot?.flow??flow).resources.filter(r=>r.kind==='STAFF' && r.qualifications.some(q=>includes(index,q)))
  const marked=highlight?rooms.findIndex((_,i)=>includes(i,highlight)):-1
  return <section className={big?"ward card expanded-map":"ward card"} onKeyDown={e=>{if(e.key==="Escape")setBig(false)}}>
    <div className="board-heading"><h2>Emergency Department</h2><button onClick={()=>setBig(!big)}>{big?"Exit fullscreen":"Fullscreen"}</button><button title="Only the animation pauses. The simulation clock keeps running." onClick={()=>setSnapshot(still?null:{flow,stations,marked})}>{still?'Resume animation':'Pause animation'}</button></div>
    <div className="ed-key"><span>Waiting</span><span>In progress</span><span>Staff</span><span>Bottleneck</span><span>AI action</span></div>
    <div className="ed-stage">
    <Malrad stations={stations} flow={snapshot?.flow??flow} paused={still} marked={snapshot?.marked??marked} open={open} selected={selected} select={select}/>
    {activity&&<details className="ed-panel"><summary>AI activity</summary>{activity}</details>}
    {!still&&notice&&<span className="ed-notice" role="status">{notice}</span>}
    </div>
    <p className="muted small">{still?'Map paused at '+snapshot.flow.now.clock+'. The simulation continues.':'Use Ctrl + scroll or the + and − buttons to zoom. Drag to pan.'} Rambam-inspired layout. Icons show a subset. Counts include pending results.</p>
    {(selected!==null||focus.hot)&&<div className="inspect">
      <div className="board-heading"><h2>{selected===null&&!focus.hot?"No bottleneck reported":focus.name}</h2>{selected!==null && <button onClick={()=>select(null)}>Follow bottleneck</button>}</div>
      {selected===null && focus.hot && <p>{focus.waiting} waiting here · Longest wait {minutes(Math.max(...focus.stages.map(s=>s.oldestWaitMinutes??0)))} · Select the station for details</p>}
      {selected!==null && <>
      {focus.stages.map(s=><p key={s.stage}>{s.label} · {s.waiting} waiting · {s.inProgress} {s.kind==='DELAY'?'pending':'in care'}{s.waiting>0?' · Longest wait '+minutes(s.oldestWaitMinutes):''}</p>)}
      {focus.hot && <p className="warning-text">{(snapshot?.flow??flow).bottleneck?.explanation}</p>}
      {staff.length>0 && <p>{staff.filter(r=>r.state==='FREE').length} of {staff.length} qualified staff free</p>}
      {focus.people.map(p=><button className="patient-pill" key={p.patientId} onClick={()=>open(p.patientId)}>Patient {p.patientId} · P{p.priorityLevel} ↗</button>)}
      </>}
    </div>}
    {(snapshot?.flow??flow).openExceptions.map(x=><p className="error" key={x}>{x} · No qualified staff available.</p>)}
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
