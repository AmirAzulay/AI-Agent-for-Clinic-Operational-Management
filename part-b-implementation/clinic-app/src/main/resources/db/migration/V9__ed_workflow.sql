-- V9: emergency department (ED) workflow simulation (docs/ed-workflow.md).
-- Separate tables: the clinic tables and their API stay exactly as they were. All rows are synthetic
-- simulation output. Times are simulated time. A run is reproducible from (seed, traffic, policy,
-- config_version, config_hash): the inputs are generated from the seed alone, never by the policy.

-- A paired policy comparison: what was asked and the report it produced.
create table ed_comparisons (
    id         bigserial primary key,
    created_at timestamptz not null default now(),
    created_by varchar(128),
    request    jsonb       not null,
    report     jsonb       not null
);

create table ed_runs (
    id                 bigserial primary key,
    comparison_id      bigint references ed_comparisons (id) on delete cascade,
    mode               varchar(8)       not null check (mode in ('LIVE', 'BATCH')),
    seed               bigint           not null,
    traffic            double precision not null check (traffic > 0),
    diagnostics_policy varchar(16)      not null check (diagnostics_policy in ('SEQUENTIAL', 'PARALLEL')),
    advisor_mode       varchar(8)       not null check (advisor_mode in ('OFF', 'SUGGEST', 'AUTO')),
    config_version     varchar(32)      not null,
    config_hash        varchar(64)      not null,
    sim_started_at     timestamptz      not null,
    sim_now            timestamptz      not null,
    horizon_minutes    int              not null check (horizon_minutes > 0),
    status             varchar(12)      not null check (status in ('RUNNING', 'COMPLETED', 'STOPPED', 'INTERRUPTED')),
    started_at         timestamptz      not null default now(),
    stopped_at         timestamptz,
    created_by         varchar(128)
);
create index idx_ed_runs_comparison on ed_runs (comparison_id);

-- One row per synthetic patient per run: the journey's milestones and its outcome.
-- Walkouts (WALKED_OUT) and patients still in the ED at the horizon (IN_PROGRESS) are kept apart
-- from completed visits (DISCHARGED, ADMITTED).
create table ed_patients (
    run_id             bigint      not null references ed_runs (id) on delete cascade,
    patient_id         varchar(16) not null,
    priority_level     smallint    not null check (priority_level between 1 and 5),
    pathway            varchar(32) not null,
    route_revealed     boolean     not null,
    arrived_at         timestamptz not null,
    triage_started_at  timestamptz,
    first_clinician_at timestamptz,
    departed_at        timestamptz,
    outcome            varchar(12) not null check (outcome in ('DISCHARGED', 'ADMITTED', 'WALKED_OUT', 'IN_PROGRESS')),
    primary key (run_id, patient_id),
    check ((outcome = 'IN_PROGRESS') = (departed_at is null))
);

-- One row per stage of a patient's journey: when it became ready (queued), started and ended,
-- who and what did it, and the last reason it had to wait.
create table ed_stage_records (
    id            bigserial primary key,
    run_id        bigint      not null,
    patient_id    varchar(16) not null,
    stage         varchar(32) not null,
    stage_order   int         not null,
    status        varchar(12) not null check (status in ('PENDING', 'WAITING', 'IN_SERVICE', 'DONE', 'CANCELLED')),
    prerequisites varchar(255) not null default '',
    ready_at      timestamptz,
    started_at    timestamptz,
    ended_at      timestamptz,
    staff_id      varchar(16),
    station_id    varchar(16),
    delay_reason  text,
    foreign key (run_id, patient_id) references ed_patients (run_id, patient_id) on delete cascade,
    check (started_at is null or ready_at is not null and started_at >= ready_at),
    check (ended_at is null or started_at is null or ended_at >= started_at)
);
create index idx_ed_stage_records_patient on ed_stage_records (run_id, patient_id);

-- Everything that happened, including blocked or rejected actions with their reasons.
create table ed_events (
    id          bigserial primary key,
    run_id      bigint      not null references ed_runs (id) on delete cascade,
    sim_time    timestamptz not null,
    type        varchar(32) not null,
    patient_id  varchar(16),
    stage       varchar(32),
    resource_id varchar(16),
    actor       varchar(16),
    detail      text
);
create index idx_ed_events_run on ed_events (run_id, sim_time);
create index idx_ed_events_patient on ed_events (run_id, patient_id) where patient_id is not null;

-- The agent's ED tools are logged like its clinic tools.
alter table ai_actions drop constraint ai_actions_tool_check;
alter table ai_actions add constraint ai_actions_tool_check check (tool in (
    'READ_CLINIC_STATE', 'CREATE_ALERT', 'SET_DEPARTMENT_STATUS', 'OPEN_ROOM', 'REQUEST_MEDICATION_RESTOCK',
    'GENERATE_SUMMARY', 'ED_READ_STATE', 'ED_OPEN_STATION', 'ED_SUGGEST'));
alter table ai_actions alter column tool type varchar(32);
