-- A replay returns the stored answer byte for byte. jsonb reorders keys and changes spacing, so the replayed body
-- differed in form from the first one (same content). Found by experiment E8.
ALTER TABLE idempotency_keys ALTER COLUMN response_body TYPE text USING response_body::text;
