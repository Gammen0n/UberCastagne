-- Provider authorisation an operation acts on when it is not the payment's current one (VOID of a replaced card).
ALTER TABLE provider_operations ADD COLUMN provider_reference text;

-- Several VOID may be pending for one payment (one per replaced card), like PAYOUT (one per beneficiary).
DROP INDEX provider_operations_active_idx;
CREATE UNIQUE INDEX provider_operations_active_idx ON provider_operations (payment_id, type)
  WHERE status = 'PENDING' AND type NOT IN ('PAYOUT', 'VOID');
