import { useEffect, useState } from 'react'
import { edApi, type RunPair, type RunSummaryView } from './edApi'
import { decision } from './Activity'

const metrics = [
  ['Average waiting per patient','Average wait','min'],
  ['Completed (discharged or admitted)','Completed visits',''],
  ['Walked out before a clinician','Left before care',''],
  ['All staff: hours on duty','Staff hours','h'],
]
function value(n:number|null|undefined,unit=''){
  return n==null?'—':n.toLocaleString('en-US',{maximumFractionDigits:2})+(unit?' '+unit:'')
}
function report(id:number,lines:string[][]){
  const csv=lines.map(row=>row.map(cell=>'"'+cell.replaceAll('"','""')+'"').join(',')).join('\r\n')
  const link=document.createElement('a')
  link.href=URL.createObjectURL(new Blob([csv],{type:'text/csv;charset=utf-8'}))
  link.download='clinic-day-'+id+'.csv'
  link.click()
  setTimeout(()=>URL.revokeObjectURL(link.href),1000)
}

export function Impact({token,runId,baseline,actor,finished,again}:{
  token:string;runId:number;baseline?:number|null;actor?:number|null;finished:boolean;again?:()=>void
}){
  const [data,setData]=useState<RunPair>()
  const [single,setSingle]=useState<RunSummaryView>()
  const [error,setError]=useState(false)
  const [retry,setRetry]=useState(0)
  useEffect(()=>{
    let active=true
    setError(false)
    const load=async()=>{
      if(baseline&&actor){
        const result=await edApi.pair(token,baseline,actor)
        if(active)setData(result)
      }else{
        const result=await edApi.summary(token,baseline??runId,[],[])
        if(active)setSingle(result)
      }
    }
    load().catch(()=>{if(active)setError(true)})
    return ()=>{active=false}
  },[token,baseline,actor,runId,retry])
  if(error)return <p role="alert">Unable to load results. <button onClick={()=>setRetry(retry+1)}>Retry</button></p>
  if(!data&&!single)return <p role="status">Preparing your report…</p>
  const comparable=!!data?.sameInputs && data.a.now?.minute!=null && data.a.now.minute===data.b.now?.minute
  const actions=data?.actionsB.filter(a=>a.actor==='AGENT'&&['ACTION_EXECUTED','ACTION_REJECTED'].includes(a.type))??[]
  const approved=actions.filter(a=>a.type==='ACTION_EXECUTED').length
  const plain=[single?.averageWaitMinutes,single?.completed,single?.walkedOut]
  const rows=metrics.slice(0,data?4:3).map(([key,label,unit],i)=>{
    const m=data&&[...data.measures,...data.resources].find(x=>x.label===key)
    const a=data?m?.a:plain[i], b=m?.b
    const diff=comparable&&a!=null&&b!=null?Number((b-a).toFixed(2)):null
    const percent=diff!=null&&a?Math.round(1000*diff/a)/10:null
    const change=diff==null?'—':diff===0?'Same':percent!=null&&percent!==0?(percent>0?'+':'')+percent+'%':(diff>0?'+':'')+value(diff,unit)
    return {label,unit,a,b,diff,percent,change}
  })
  const wait=rows[0],visits=rows[1].diff
  const headline=wait.diff==null?'Your clinic day in numbers':wait.diff===0?'Average wait was unchanged':
    'Patients waited '+(wait.percent?Math.abs(wait.percent)+'%':value(Math.abs(wait.diff),'min'))+(wait.diff<0?' less':' longer')+' with AI'
  const columns=data?['Outcome','Without AI','With AI','Change']:['Outcome','Result']
  const lines=rows.map(r=>[r.label,value(r.a,r.unit),...(data?[value(r.b,r.unit),r.change]:[])])
  return <section className="results-table card">
    <span className="eyebrow">{finished?'Day complete':'Day ended early'} · {data?.b.now?.clock??single?.at.clock}</span>
    <h1>{headline}</h1>
    <p>{!data?'This day ran without an AI comparison.':!comparable?'The runs have different inputs or times. Changes cannot be attributed to AI.':
      <>The agent made {approved} approved {approved===1?'change':'changes'}. Safety checks blocked {actions.length-approved} {actions.length-approved===1?'request':'requests'}.
      {visits!=null&&(' '+(visits===0?'Both clinics completed the same number of visits.':'The clinic with AI completed '+Math.abs(visits)+(visits>0?' more':' fewer')+(Math.abs(visits)===1?' visit.':' visits.')))}</>}</p>
    <table><thead><tr>{columns.map(c=><th key={c} scope="col">{c}</th>)}</tr></thead>
      <tbody>{lines.map(([label,...cells],i)=>{
        const d=rows[i].diff
        return <tr key={label}><th scope="row">{label}</th>{cells.map((cell,j)=><td key={j} className={j!==2||!d||i===3?'':(i===1?d>0:d<0)?'benefit':'loss'}>{cell}</td>)}</tr>
      })}</tbody>
    </table>
    {!!actions.length&&<details><summary>AI decisions ({actions.length})</summary>{actions.map((a,i)=>{
      const info=decision(a.type,a.detail)
      return <p key={i}><b>{a.at?.clock} · {info.title}</b> — {info.why}</p>
    })}</details>}
    <div className="result-actions">
      {again&&<button className="primary" onClick={again}>Run another simulation</button>}
      <button onClick={()=>report(runId,[[finished?'Completed day':'Stopped early',headline],columns,...lines,
        ...actions.map(a=>[a.at?.clock??'',decision(a.type,a.detail).title])])}>Download report ↓</button>
    </div>
  </section>
}
