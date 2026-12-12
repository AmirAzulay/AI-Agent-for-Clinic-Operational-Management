-- The agent's written conclusions about ED runs and comparisons (synthetic simulation only).
-- A finding changes nothing in the simulation; it is evidence-linked text for staff to read.

create table ed_findings (
    id            bigserial primary key,
    created_at    timestamptz not null default now(),
    ed_run_id     bigint references ed_runs (id) on delete cascade,
    comparison_id bigint references ed_comparisons (id) on delete cascade,
    author        varchar(64) not null,
    text          text not null,
    constraint ed_findings_one_target check ((ed_run_id is null) <> (comparison_id is null))
);

create index ed_findings_run_idx on ed_findings (ed_run_id) where ed_run_id is not null;
create index ed_findings_comparison_idx on ed_findings (comparison_id) where comparison_id is not null;

alter table ai_actions drop constraint ai_actions_tool_check;
alter table ai_actions add constraint ai_actions_tool_check check (tool in (
    'READ_CLINIC_STATE', 'CREATE_ALERT', 'SET_DEPARTMENT_STATUS', 'OPEN_ROOM', 'REQUEST_MEDICATION_RESTOCK',
    'GENERATE_SUMMARY', 'ED_READ_STATE', 'ED_OPEN_STATION', 'ED_SUGGEST', 'ED_READ_HISTORY', 'ED_WRITE_FINDING'));
