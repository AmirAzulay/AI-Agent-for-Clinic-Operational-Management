-- A mirrored run (B) plays the same synthetic day as run A (same seed, traffic and configuration, so
-- the same patients) under another policy, live and in lockstep. Deleting A deletes its mirror.
alter table ed_runs add column mirror_of bigint references ed_runs (id) on delete cascade;
create index ed_runs_mirror_of on ed_runs (mirror_of);
