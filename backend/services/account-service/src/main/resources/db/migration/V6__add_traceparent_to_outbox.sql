-- The trace the change was made in, as a W3C traceparent, so the event sent later carries on the same trace.
-- Empty when the service runs without tracing.
ALTER TABLE outbox ADD COLUMN traceparent VARCHAR(55);
