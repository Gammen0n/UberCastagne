-- New card after a refused renewal (REAUTHORISE), then cancellation of the authorisation it replaces (VOID).
-- In a migration of their own: a new enum value cannot be used in the transaction that adds it (see V4).
ALTER TYPE operation_type ADD VALUE 'REAUTHORISE';
ALTER TYPE operation_type ADD VALUE 'VOID';
