-- ED workflow: the SMART diagnostics policy (order within an any-order group chosen by an estimate)
-- and the agent's routing tool, which picks which ready station of such a group a patient takes first.

alter table ed_runs drop constraint ed_runs_diagnostics_policy_check;
alter table ed_runs add constraint ed_runs_diagnostics_policy_check
    check (diagnostics_policy in ('SEQUENTIAL', 'PARALLEL', 'SMART'));

alter table ai_actions drop constraint ai_actions_tool_check;
alter table ai_actions add constraint ai_actions_tool_check check (tool in (
    'READ_CLINIC_STATE', 'CREATE_ALERT', 'SET_DEPARTMENT_STATUS', 'OPEN_ROOM', 'REQUEST_MEDICATION_RESTOCK',
    'GENERATE_SUMMARY', 'ED_READ_STATE', 'ED_OPEN_STATION', 'ED_SUGGEST', 'ED_READ_HISTORY', 'ED_WRITE_FINDING',
    'ED_ROUTE_PATIENT'));
