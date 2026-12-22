import { useEffect, useState } from 'react'
import { Icon } from './Design'
import { edApi, type AgentStatus, type EdEvent } from './edApi'

export function decision(type:string, detail:string|null){
  const text=detail??''
  const blocked=type==='ACTION_REJECTED'
  const action=/pag(ed|e|ing)|on.call doctor/i.test(text)?'doctor':
    /keep |kept |reassign|focus /i.test(text)?'staff':
    /open|station|XR-2/i.test(text)?'room':/route|sent .* to/i.test(text)?'test':'other'
  const titles={
    doctor:['Additional doctor requested','Doctor request declined'],
    staff:['Staff assignment changed','Staff reassignment prevented'],
    room:['Extra room opened','Room opening prevented'],
    test:['Test order changed','Test change prevented'],
    other:['Clinic action approved','Action prevented'],
  }
  const reason=text.split(/Reason:\s*/i)[1]
  const why=/longer queue/i.test(text)?'Another queue needed this staff member more.':
    /already open/i.test(text)?'The room was already open.':
    /off shift/i.test(text)?'The staff member was off shift.':
    blocked?'The request did not meet the clinic’s safety checks.':
    reason||({doctor:'An on-call doctor was asked to help with assessments.',room:'Additional capacity is now available.',staff:'A staff member will prioritize this queue.',test:'The patient can start another eligible test first.',other:'The clinic approved this request.'})[action]
  return {title:type==='SUGGESTION'?'Advice for staff':titles[action][blocked?1:0],why:type==='SUGGESTION'?text:why,blocked}
}

export function useActivity(token:string,id:number,running:boolean){
  const [events,setEvents]=useState<EdEvent[]>([])
  const [failed,setFailed]=useState(false)
  useEffect(()=>{
    if(!running)return
    let active=true
    let timer:ReturnType<typeof setTimeout>
    const load=async()=>{
      try{
        const rows=await edApi.events(token,id,['ACTION_EXECUTED','ACTION_REJECTED','SUGGESTION'],100)
        if(active){
          setEvents(rows.filter(e=>e.actor==='AGENT').sort((a,b)=>b.minute-a.minute))
          setFailed(false)
        }
      }catch{if(active)setFailed(true)}
      finally{if(active)timer=setTimeout(load,4000)}
    }
    load()
    return ()=>{active=false;clearTimeout(timer)}
  },[id,running,token])
  return {events,failed}
}

export function Timeline({activity,agent,control,clock}:{
  activity:ReturnType<typeof useActivity>;agent:AgentStatus|null;control:React.ReactNode;clock:(n:number)=>string
}){
  const [more,setMore]=useState(false)
  const {events,failed}=activity
  const failure=agent?.note?.startsWith('The agent call failed')?agent.note:null
  const label=!agent?'Checking':failure?'Call failed':!agent.available?'Unavailable':!agent.on?'Off':agent.thinking?'Reviewing':agent.mode==='ACTOR'?'Live':'Advice only'
  return <aside className="card timeline">
    <header><strong><Icon name="ai"/> AI agent</strong><span className={agent?.on&&!failure?'listening':''}>{label}</span></header>
    {control}
    {(failed||failure)&&<p role="status">{failure||'Could not refresh decisions.'}</p>}
    {!events.length&&!failed&&!failure&&<p>{agent?.on?'Watching the queues. Decisions will appear here.':'No AI decisions recorded.'}</p>}
    <ol>{events.slice(0,more?events.length:4).map((e,i)=>{
      const info=decision(e.type,e.detail)
      return <li key={[e.minute,e.type,e.detail,i].join('-')} className={info.blocked?'blocked':e.type==='SUGGESTION'?'advice':''}>
        <time>{clock(e.minute)}</time>
        <strong>{info.title}</strong><p>{info.why}</p>
        <details><summary>Details</summary>{e.detail}</details>
      </li>
    })}</ol>
    {events.length>4&&<button onClick={()=>setMore(!more)}>{more?'Show latest':'Show more decisions'}</button>}
  </aside>
}
