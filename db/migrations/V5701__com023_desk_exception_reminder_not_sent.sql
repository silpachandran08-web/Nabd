SET lock_timeout = '5s';
-- COM-023 AC4: a reminder or nudge that expired before it could be sent (comms.message.status_changed 'expired') lands on the desk's exceptions inbox, one open item per appointment.
ALTER TABLE desk_exceptions DROP CONSTRAINT desk_exceptions_kind_check;
ALTER TABLE desk_exceptions ADD CONSTRAINT desk_exceptions_kind_check
  CHECK (kind IN ('checkin_failed', 'unconfirmed_booking', 'request_sla', 'checkout_unpaid', 'handoff', 'package_nudge_blocked', 'reminder_not_sent')) NOT VALID;
ALTER TABLE desk_exceptions VALIDATE CONSTRAINT desk_exceptions_kind_check;
