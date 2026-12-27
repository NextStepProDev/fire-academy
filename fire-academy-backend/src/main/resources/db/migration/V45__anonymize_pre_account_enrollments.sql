-- Sign-ups made before V17 (2026-06-18) had no account behind them, so user_id is NULL and nothing can reach
-- them: neither deleting an account nor the data export finds a row by user_id. Their events are over, the
-- personal data has no purpose left. The same values as Enrollment.anonymize() writes.
UPDATE enrollments e
SET first_name = 'Dane',
    last_name = 'usunięte',
    email = 'anonimowy-' || e.id || '@usuniety.rodo',
    phone = NULL,
    note = NULL
FROM events ev
WHERE ev.id = e.event_id
  AND e.user_id IS NULL
  AND e.email NOT LIKE '%@usuniety.rodo'
  AND e.created_at < TIMESTAMPTZ '2026-06-18 00:00:00+02'
  AND COALESCE(ev.end_date, ev.start_date) < CURRENT_DATE;
