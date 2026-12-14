-- A pain.001 ReqdExctnDt after today is stored and not sent to the workflow until that date.
ALTER TABLE payments.payment ADD COLUMN IF NOT EXISTS requested_execution_date date;

-- Recreate the status check so an existing database accepts SCHEDULED. Safe to run again.
DO $$
DECLARE name text;
BEGIN
  FOR name IN
    SELECT con.conname
    FROM pg_constraint con
    JOIN pg_class rel ON rel.oid = con.conrelid
    JOIN pg_namespace nsp ON nsp.oid = rel.relnamespace
    WHERE nsp.nspname = 'payments' AND rel.relname = 'payment' AND con.contype = 'c'
      AND pg_get_constraintdef(con.oid) LIKE '%REVIEW_REQUIRED%'
  LOOP
    EXECUTE format('ALTER TABLE payments.payment DROP CONSTRAINT %I', name);
  END LOOP;
END $$;

ALTER TABLE payments.payment ADD CONSTRAINT payment_status
    CHECK (status IN ('PENDING','SUBMITTED','ACCEPTED','SETTLED','REJECTED','REVIEW_REQUIRED','SCHEDULED'));

CREATE INDEX IF NOT EXISTS payment_scheduled_due
    ON payments.payment (requested_execution_date, created_at, id)
    WHERE status = 'SCHEDULED';
