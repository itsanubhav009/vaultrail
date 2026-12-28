-- Rules a CHECK cannot express, because they span rows. They hold for any client of this
-- database, including a buggy version of the service and a person with psql.

-- 1. Every ledger transaction has at least two entries and sums to zero. Deferred to COMMIT,
--    since after the first of two entries the transaction is necessarily unbalanced.
CREATE FUNCTION check_transaction_balanced() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
  tx uuid;
  entries int;
  total numeric;
BEGIN
  -- NEW has a different row type per table, so each field is read only in its own branch.
  IF TG_TABLE_NAME = 'ledger_entries' THEN
    tx := NEW.transaction_id;
  ELSE
    tx := NEW.id;
  END IF;
  SELECT count(*), coalesce(sum(amount_minor), 0) INTO entries, total
    FROM ledger_entries WHERE transaction_id = tx;
  IF entries < 2 OR total <> 0 THEN
    RAISE EXCEPTION 'ledger transaction % is unbalanced: % entries, sum %', tx, entries, total
      USING ERRCODE = 'check_violation';
  END IF;
  RETURN NULL;
END;
$$;
CREATE CONSTRAINT TRIGGER ledger_transaction_balanced
  AFTER INSERT ON ledger_transactions DEFERRABLE INITIALLY DEFERRED
  FOR EACH ROW EXECUTE FUNCTION check_transaction_balanced();
CREATE CONSTRAINT TRIGGER ledger_entry_balanced
  AFTER INSERT ON ledger_entries DEFERRABLE INITIALLY DEFERRED
  FOR EACH ROW EXECUTE FUNCTION check_transaction_balanced();

-- 2. A wallet's cached balance always equals its latest entry's balance_after, and every
--    entry continues from the one before it. So a balance cannot change without an entry,
--    and an entry cannot be written without moving the balance.
CREATE FUNCTION check_wallet_matches_ledger() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
  wallet uuid;
  cached bigint;
  latest bigint;
  previous bigint;
BEGIN
  IF TG_TABLE_NAME = 'ledger_entries' THEN
    wallet := NEW.wallet_id;
  ELSE
    wallet := NEW.id;
  END IF;
  -- The service already holds this row lock. Taking it here covers a raw INSERT that does not.
  SELECT balance_minor INTO cached FROM wallets WHERE id = wallet FOR NO KEY UPDATE;
  SELECT balance_after_minor INTO latest
    FROM ledger_entries WHERE wallet_id = wallet ORDER BY id DESC LIMIT 1;
  IF cached <> coalesce(latest, 0) THEN
    RAISE EXCEPTION 'wallet % balance % does not match its ledger balance %', wallet, cached, coalesce(latest, 0)
      USING ERRCODE = 'check_violation';
  END IF;
  IF TG_TABLE_NAME = 'ledger_entries' THEN
    SELECT balance_after_minor INTO previous
      FROM ledger_entries WHERE wallet_id = wallet AND id < NEW.id ORDER BY id DESC LIMIT 1;
    IF NEW.balance_after_minor <> coalesce(previous, 0) + NEW.amount_minor THEN
      RAISE EXCEPTION 'ledger entry % does not continue from balance %', NEW.id, coalesce(previous, 0)
        USING ERRCODE = 'check_violation';
    END IF;
  END IF;
  RETURN NULL;
END;
$$;
CREATE CONSTRAINT TRIGGER ledger_entry_matches_wallet
  AFTER INSERT ON ledger_entries DEFERRABLE INITIALLY DEFERRED
  FOR EACH ROW EXECUTE FUNCTION check_wallet_matches_ledger();
CREATE CONSTRAINT TRIGGER wallet_insert_matches_ledger
  AFTER INSERT ON wallets DEFERRABLE INITIALLY DEFERRED
  FOR EACH ROW WHEN (NEW.balance_minor <> 0) EXECUTE FUNCTION check_wallet_matches_ledger();
CREATE CONSTRAINT TRIGGER wallet_update_matches_ledger
  AFTER UPDATE ON wallets DEFERRABLE INITIALLY DEFERRED
  FOR EACH ROW WHEN (OLD.balance_minor IS DISTINCT FROM NEW.balance_minor)
  EXECUTE FUNCTION check_wallet_matches_ledger();

-- 3. The ledger is append-only.
CREATE FUNCTION reject_ledger_mutation() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
  RAISE EXCEPTION '% is append-only: % rejected', TG_TABLE_NAME, TG_OP USING ERRCODE = 'insufficient_privilege';
END;
$$;
CREATE TRIGGER ledger_transactions_append_only BEFORE UPDATE OR DELETE ON ledger_transactions
  FOR EACH ROW EXECUTE FUNCTION reject_ledger_mutation();
CREATE TRIGGER ledger_entries_append_only BEFORE UPDATE OR DELETE ON ledger_entries
  FOR EACH ROW EXECUTE FUNCTION reject_ledger_mutation();
CREATE TRIGGER ledger_transactions_no_truncate BEFORE TRUNCATE ON ledger_transactions
  FOR EACH STATEMENT EXECUTE FUNCTION reject_ledger_mutation();
CREATE TRIGGER ledger_entries_no_truncate BEFORE TRUNCATE ON ledger_entries
  FOR EACH STATEMENT EXECUTE FUNCTION reject_ledger_mutation();
