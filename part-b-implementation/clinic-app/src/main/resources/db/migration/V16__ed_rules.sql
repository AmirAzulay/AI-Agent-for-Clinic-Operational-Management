-- The AI engine's rules become settings. Each day stores the rules it was played with, so a stored test
-- day replays exactly even after a rule changes. Empty (older days) = the defaults from the ED config.
alter table ed_runs add column rules jsonb;

-- Rule changes proposed by the AI agent (the rule designer) or a manager, tested on many days with no
-- model calls, then approved or rejected by a manager. The rules in force are the defaults plus every
-- approved change, in the order approved.
create table ed_rule_proposals (
    id            bigserial primary key,
    created_at    timestamptz  not null default now(),
    proposed_by   varchar(120) not null,
    based_on_run  bigint references ed_runs (id) on delete set null,
    setting       varchar(40)  not null,
    old_value     double precision not null,
    new_value     double precision not null,
    why           text         not null,
    status        varchar(16)  not null check (status in ('TESTED', 'APPROVED', 'REJECTED')),
    verdict       varchar(16)  not null check (verdict in ('BETTER', 'WORSE', 'MIXED', 'SAME')),
    result        jsonb        not null,
    decided_by    varchar(120),
    decided_at    timestamptz
);

create index ed_rule_proposals_created on ed_rule_proposals (created_at desc);

-- The rule designer's model calls count toward the agent's daily cap; one may come without a day behind it.
alter table ed_agent_calls alter column run_id drop not null;
