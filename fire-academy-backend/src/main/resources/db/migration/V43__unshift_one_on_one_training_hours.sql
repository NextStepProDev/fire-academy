-- Move the hours of 1:1 trainings one hour forward, back to what the coach entered.
--
-- With hibernate.jdbc.time_zone: UTC and the JVM on Europe/Warsaw, Hibernate bound every LocalTime
-- through a UTC calendar anchored on 1970-01-01 (CET, +01:00, no summer time): 18:00 was stored as
-- 17:00 and shifted back on read. The entities now bind a plain TIME (@JdbcType(LocalTimeJdbcType)),
-- so stored hours are read as they are, and the ones written the old way must move.
--
-- The shift is always exactly one hour, in any season, because it is anchored on 1970-01-01. A time
-- column wraps at midnight, so a stored 23:30 (entered 00:30) comes back as 00:30. The CHECK
-- end_time > start_time (V30) still holds after the move. A stored end at 23:00 or later means an
-- entered end between 00:00 and 00:59; PersonalTrainingService refuses an entered end that is not
-- after the entered start, so that start was in the same hour (stored 23:xx too), and both wrap
-- together. A stored end before 23:00 cannot wrap at all.
--
-- Only these two tables. The JVM ran on Europe/Warsaw from the deploy of 2026-07-09 15:53 UTC; checked
-- on production before writing this:
--   - personal_trainings: every row with an hour was written through Hibernate after that deploy,
--     so every one is shifted. training_deletions copies its hour from them.
--   - events: every row was written before that deploy (JVM on UTC then, no shift), and none was
--     changed since. Stored right, shown an hour late until this release. Not touched here.
--   - training_slots: all inserted in one plain SQL statement (test data), no Hibernate, no shift.
--     Stored right, shown an hour late until this release. Not touched here.
-- A rule like "created after the deploy" would be wrong for training_slots, hence the per-table choice.
UPDATE personal_trainings
SET start_time = start_time + INTERVAL '1 hour',
    end_time   = end_time   + INTERVAL '1 hour'
WHERE start_time IS NOT NULL OR end_time IS NOT NULL;

UPDATE training_deletions
SET start_time = start_time + INTERVAL '1 hour'
WHERE start_time IS NOT NULL;
