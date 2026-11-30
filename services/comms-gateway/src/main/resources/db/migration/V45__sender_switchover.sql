SET lock_timeout = '5s';
-- COM-019: a clinic moves from the shared Nabd number to its own. Its routes on the shared number keep routing late replies for
-- 30 days after the switch (expires_at; NULL = no end, every route before this story), and the move is recorded on the new sender.
ALTER TABLE phone_routes ADD COLUMN expires_at timestamptz;
ALTER TABLE sender_accounts
  ADD COLUMN switched_over_at   timestamptz,      -- when the clinic's scheduled sends, routes and patient notices moved to this number
  ADD COLUMN switchover_notices integer;          -- 'new number' notices queued by that switch-over
