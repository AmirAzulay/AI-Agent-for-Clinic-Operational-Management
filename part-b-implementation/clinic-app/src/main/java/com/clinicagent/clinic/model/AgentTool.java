package com.clinicagent.clinic.model;

/**
 * The only actions the AI agent can take (project book, section 4.3.6).
 * The backend validates every call before it executes.
 */
public enum AgentTool {
    READ_CLINIC_STATE,
    CREATE_ALERT,
    SET_DEPARTMENT_STATUS,
    OPEN_ROOM,
    REQUEST_MEDICATION_RESTOCK,
    GENERATE_SUMMARY,
    /** ED workflow (docs/ed-workflow.md): read the live ED flow. */
    ED_READ_STATE,
    /** ED workflow: open a standby station, after the backend's checks. */
    ED_OPEN_STATION,
    /** ED workflow: pick which ready station of an any-order group a patient takes first, after the backend's checks. */
    ED_ROUTE_PATIENT,
    /** ED workflow: record a suggestion for staff review; changes nothing. */
    ED_SUGGEST,
    /** ED workflow: read stored runs, metrics, journeys or comparisons; changes nothing. */
    ED_READ_HISTORY,
    /** ED workflow: write a conclusion about a run or a comparison; changes no simulation. */
    ED_WRITE_FINDING,
    /** ED workflow: keep one person on one stage for a while (the AI agent's own day only). */
    ED_FOCUS_STAFF,
    /** ED workflow: page the next on-call doctor now (the AI agent's own day only). */
    ED_PAGE_ON_CALL
}
