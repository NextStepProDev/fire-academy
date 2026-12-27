-- The day the organizer took a subscriber off a group training, set only by that removal.
-- The paid sessions from that day on are owed back. Without the date the application could not tell such a
-- refund from one caused by a day off or a cancelled session, and undoing either of those deleted it.
-- NULL = never removed by the organizer (including subscriptions the client ended).
ALTER TABLE training_enrollments ADD COLUMN removed_from DATE;
