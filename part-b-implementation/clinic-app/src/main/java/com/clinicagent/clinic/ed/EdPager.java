package com.clinicagent.clinic.ed;

import com.clinicagent.clinic.ed.EdRecords.EventRecord;

/**
 * Where the AI engine's on-call pages go during a live ED run: alert opened, doctor paged or
 * escalated to, acknowledged, arrived, released, alert closed (event types PAGE_*). The default
 * {@link LoggingEdPager} only writes them to the application log. To page real phones, add an
 * implementation that sends each one to an on-call tool (for example Opsgenie's Alert API, using
 * the run id and alert number as the alert alias) and mark it {@code @Primary}.
 *
 * <p>Called for live runs only, never for comparisons or replays, after the simulated clock moves.
 * Must not throw and must not block for long: it is called while the run is locked.
 */
public interface EdPager {

    void page(long runId, String clock, EventRecord event);
}
