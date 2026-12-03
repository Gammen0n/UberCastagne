ALTER TABLE orders DROP CONSTRAINT orders_idempotency_key_key;

ALTER TABLE orders
  ADD COLUMN venue_id uuid,
  ADD COLUMN venue_name text,
  ADD COLUMN venue_city text,
  ADD COLUMN discipline text,
  ADD COLUMN ends_at timestamptz,
  ADD COLUMN capture_at timestamptz,
  ADD COLUMN payment_token text,
  ADD COLUMN workflow_mode text NOT NULL DEFAULT 'ACTIVE'
    CHECK (workflow_mode IN ('ACTIVE', 'FAIL', 'CANCEL', 'REFUND')),
  ADD COLUMN correlation_id text;

ALTER TABLE order_fighters ADD COLUMN display_name text;

CREATE TABLE order_requests (
  subject text NOT NULL,
  operation text NOT NULL,
  request_key uuid NOT NULL,
  request_hash text NOT NULL,
  order_id uuid NOT NULL REFERENCES orders(id),
  response jsonb NOT NULL,
  expires_at timestamptz NOT NULL DEFAULT now() + interval '7 days',
  PRIMARY KEY (subject, operation, request_key)
);
CREATE INDEX order_requests_expiry_idx ON order_requests(expires_at);

CREATE TABLE order_jobs (
  order_id uuid NOT NULL REFERENCES orders(id) ON DELETE CASCADE,
  action text NOT NULL,
  idempotency_key uuid NOT NULL UNIQUE DEFAULT gen_random_uuid(),
  due_at timestamptz NOT NULL DEFAULT now(),
  lease_id uuid,
  attempts integer NOT NULL DEFAULT 0,
  done boolean NOT NULL DEFAULT false,
  PRIMARY KEY (order_id, action)
);
CREATE INDEX order_jobs_due_idx ON order_jobs(due_at) WHERE NOT done;

CREATE TABLE referee_assignments (
  order_id uuid PRIMARY KEY REFERENCES orders(id),
  referee_id uuid NOT NULL REFERENCES referees(id),
  period tstzrange NOT NULL,
  active boolean NOT NULL DEFAULT true,
  EXCLUDE USING gist (referee_id WITH =, period WITH &&) WHERE (active)
);
