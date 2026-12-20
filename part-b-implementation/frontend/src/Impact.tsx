import { useEffect, useState } from 'react'
import { edApi, type EdStatus, type RunPair } from './edApi'

const outcomes = [
  ['Average waiting per patient','Average wait','min'],
  ['Completed (discharged or admitted)','Visits completed',''],
  ['Walked out before a clinician','Left before care',''],
]
function value(n:number|null|undefined,unit:string){
  return n==null?'—':n.toLocaleString('en-US',{maximumFractionDigits:2})+(unit?' '+unit:'')
}

export function Impact({token,status,compact=false}:{token:string;status:EdStatus|null;compact?:boolean}){
  // The mirror is the matching baseline. The original and mirror alone never measure AI.
  const baseline=status?.mirrorRunId
  const actor=status?.agentRunId
  const left=actor?baseline:status?.runId
  const right=actor||baseline
  const running=status?.running
  const [pair,setPair]=useState<RunPair>()
  const [error,setError]=useState(false)
  const [retry,setRetry]=useState(0)
  useEffect(()=>{
    setError(false)
    if(!left||!right)return
    let active=true
    let timer:ReturnType<typeof setTimeout>
    async function load(a:number,b:number){
      try {
        const result=await edApi.pair(token,a,b)
        if(active){setPair(result);setError(false)}
      } catch {if(active)setError(true)}
      finally {if(active&&running)timer=setTimeout(()=>load(a,b),4000)}
    }
    load(left,right)
    return ()=>{active=false;clearTimeout(timer)}
  },[token,left,right,running,retry])
  const data=pair && pair.a.runId===left && pair.b.runId===right?pair:null
  const comparable=!!actor && data?.sameInputs && data.a.now?.minute!=null && data.a.now.minute===data.b.now?.minute
  const actions=actor?data?.actionsB.filter(a=>a.actor==='AGENT'&&a.type==='ACTION_EXECUTED')??[]:[]
  const rows=outcomes.map(([key,label,unit])=>{
    const m=data?.measures.find(item=>item.label===key)
    const before=actor?m?.a:m?.b
    const after=actor?m?.b:null
    const delta=comparable&&before!=null&&after!=null?Number((after-before).toFixed(2)):null
    return {label,unit,before,after,delta}
  })
  const wait=rows[0].delta
  return <section className="card results-table">
    {!compact&&<><h1>Does AI help patients wait less?</h1>
      <p>When a queue grows, the agent can request another doctor or open an extra room.</p></>}
    {!status?<p>Checking the simulation…</p>:!baseline?<><p>Start a clinic day to measure waiting times and completed visits.</p><a className="launch" href="#ed">Open simulation →</a></>:
      error?<p role="alert">Could not load results. <button onClick={()=>setRetry(n=>n+1)}>Retry</button></p>:!data?<p>Loading results…</p>:<>
      {wait!=null&&<strong className="wait-result">{wait===0?'Average waiting time was the same.':value(Math.abs(wait),'min')+(wait<0?' less':' more')+' waiting per patient with AI.'}</strong>}
      <table>
        <caption>{running?'Live':'Final'} results · {data.b.now?.clock}</caption>
        <thead><tr><th scope="col">Patient outcomes</th><th scope="col">Without AI</th><th scope="col">With AI</th>{comparable&&<th scope="col">Change</th>}</tr></thead>
        <tbody>{rows.map(({label,unit,before,after,delta},i)=><tr key={label}>
          <th scope="row">{label}</th><td>{value(before,unit)}</td><td>{value(after,unit)}</td>
          {comparable&&<td className={delta==null||!delta?'':(i===1?delta>0:delta<0)?'benefit':'loss'}>
            {delta===0?'Same':(delta!=null&&delta>0?'+':'')+value(delta,unit)}
          </td>}
        </tr>)}</tbody>
      </table>
      {!actor?<p>{running?'No AI results yet.':'AI was not enabled to make decisions on this day.'}</p>:
        !comparable?<p>These runs have different patients, settings or times. A fair comparison is unavailable.</p>:
        actions.length?<details><summary>What the agent did ({actions.length})</summary>
          {actions.map((a,i)=><p key={i}>{a.at?.clock} · {a.detail}</p>)}</details>:<p>No actions by the agent were recorded.</p>}
      {compact?<a href="#ed-ai">View AI agent →</a>:!running&&<a href="#ed-new">Choose another day →</a>}
    </>}
  </section>
}
