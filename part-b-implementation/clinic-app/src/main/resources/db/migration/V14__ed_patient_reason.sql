-- What a synthetic ED patient comes in with (for example "Chest pain"), as said at the door.
-- Null for patients stored before reasons existed.
alter table ed_patients add column reason varchar(160);
