-- Every wake of the ED AI agent (Claude API): what woke it, the tokens and what they cost. The
-- per-run and per-day spending caps are enforced from this table.
create table ed_agent_calls (
    id            bigserial primary key,
    run_id        bigint not null references ed_runs (id) on delete cascade,
    created_at    timestamptz not null default now(),
    sim_minute    integer not null,
    model         text not null,
    trigger       text not null,
    input_tokens  bigint not null,
    output_tokens bigint not null,
    cost_usd      numeric(10, 6) not null,
    tool_calls    integer not null,
    note          text
);
create index ed_agent_calls_created on ed_agent_calls (created_at);

alter table ed_runs add column agent_enabled_by text;
