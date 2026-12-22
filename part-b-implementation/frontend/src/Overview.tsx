export default function Overview({running,hasDay}:{running:boolean;hasDay:boolean}){
  return <div className="home-page">
    <section className="welcome">
      <div>
        <span className="eyebrow">Emergency department simulator</span>
        <h1>ClinicFlow <em>AI</em></h1>
        <p>Can AI shorten the wait for care? Follow patients through a simulated clinic and compare the same day with and without AI.</p>
        <div className="home-actions">
          <a className="launch" href={running?'#ed':'#ed-new'}>{running?'Resume simulation':'Start simulation'} →</a>
          <a href={hasDay?'#ed-results':'#ed-ai'}>View results</a>
        </div>
      </div>
    </section>
    <ol className="home-guide">
      <li><b>01</b><strong>Choose a day</strong><p>Set how busy the clinic will be.</p></li>
      <li><b>02</b><strong>Watch the clinic</strong><p>Follow patients and see where queues form.</p></li>
      <li><b>03</b><strong>Check the impact</strong><p>Compare waiting times, completed visits and walkouts.</p></li>
    </ol>
  </div>
}
