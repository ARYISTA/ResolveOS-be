-- V9: Bind refunds to an authorized amount; make refunds and outbox events recoverable.

-- The exact amount the Policy Enforcement Point allowed. NULL for DENY/ESCALATE, and for ALLOW
-- verdicts recorded before this migration: those are refused at execution, and retrying the case
-- records a new, bound authorization.
ALTER TABLE enforcement_results ADD COLUMN authorized_amount NUMERIC(14, 2);

-- Number of payment attempts. A new attempt, with a new idempotency key, starts only after the
-- gateway definitively declined the previous one.
ALTER TABLE refunds ADD COLUMN attempt INT NOT NULL DEFAULT 1;

-- End of the lease held by the poller that claimed the event. After it, another poller may take over.
ALTER TABLE outbox_events ADD COLUMN locked_until TIMESTAMPTZ;

-- Events stranded in PROCESSING by an earlier crash become claimable again.
UPDATE outbox_events SET locked_until = now() WHERE status = 'PROCESSING';
