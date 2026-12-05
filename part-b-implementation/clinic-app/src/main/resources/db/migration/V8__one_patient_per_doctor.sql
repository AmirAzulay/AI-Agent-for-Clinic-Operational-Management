-- V8: a doctor treats one patient at a time. A department can therefore treat at most as many
-- patients as it has doctors on duty, whatever its free rooms: opening a closed room helps only
-- when a doctor is free to work in it. (V7 is the agent tools migration, PR #19.)
update doctors set max_concurrent_patients = 1;
