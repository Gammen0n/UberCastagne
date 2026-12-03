-- W3C traceparent stored with the work done after the request, like correlation_id.
-- Additive change (nullable columns): the previous version of the service keeps working on this schema.
ALTER TABLE provider_operations ADD COLUMN traceparent text;
ALTER TABLE outbox ADD COLUMN traceparent text;
