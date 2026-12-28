-- Money is always bigint minor units (paise, cents). No floats, no numerics.

CREATE TABLE users (
  id             uuid        PRIMARY KEY,
  email          text        NOT NULL CONSTRAINT users_email_key UNIQUE CHECK (email = lower(email)),
  password_hash  text        NOT NULL,
  role           text        NOT NULL CHECK (role IN ('USER', 'ADMIN')),
  created_at     timestamptz NOT NULL
);

-- balance_minor is a cache of the wallet's ledger entries; V2 makes Postgres keep it honest.
-- held_minor is the part of the balance reserved by authorized payments.
CREATE TABLE wallets (
  id             uuid        PRIMARY KEY,
  owner_id       uuid        REFERENCES users (id),
  kind           text        NOT NULL CHECK (kind IN ('USER', 'EXTERNAL')),
  currency       varchar(3)  NOT NULL CHECK (currency ~ '^[A-Z]{3}$'),
  balance_minor  bigint      NOT NULL DEFAULT 0,
  held_minor     bigint      NOT NULL DEFAULT 0,
  version        bigint      NOT NULL DEFAULT 0,
  created_at     timestamptz NOT NULL,
  CONSTRAINT wallets_owner_currency_key UNIQUE (owner_id, currency),
  CONSTRAINT wallets_owner_matches_kind CHECK ((kind = 'EXTERNAL') = (owner_id IS NULL)),
  CONSTRAINT wallets_held_not_negative CHECK (held_minor >= 0),
  -- The last line of defence against overspending: held money cannot be spent either.
  CONSTRAINT wallets_available_not_negative CHECK (kind = 'EXTERNAL' OR balance_minor - held_minor >= 0),
  -- Target for the ledger's composite key: an entry must use its wallet's currency.
  UNIQUE (id, currency)
);

-- Money enters the system from an EXTERNAL wallet, one per currency, which goes negative by
-- exactly the amount users hold. These rows also define the supported currencies.
CREATE UNIQUE INDEX wallets_one_external_per_currency ON wallets (currency) WHERE kind = 'EXTERNAL';
INSERT INTO wallets (id, kind, currency, created_at) VALUES
  (gen_random_uuid(), 'EXTERNAL', 'INR', now()),
  (gen_random_uuid(), 'EXTERNAL', 'USD', now()),
  (gen_random_uuid(), 'EXTERNAL', 'EUR', now());

CREATE TABLE payments (
  id                uuid        PRIMARY KEY,
  payer_wallet_id   uuid        NOT NULL,
  payee_wallet_id   uuid        NOT NULL,
  currency          varchar(3)  NOT NULL,
  status            text        NOT NULL CHECK (status IN
    ('AUTHORIZED', 'CAPTURED', 'PARTIALLY_REFUNDED', 'REFUNDED', 'VOIDED', 'EXPIRED')),
  authorized_minor  bigint      NOT NULL CHECK (authorized_minor > 0),
  captured_minor    bigint      NOT NULL DEFAULT 0,
  refunded_minor    bigint      NOT NULL DEFAULT 0,
  expires_at        timestamptz NOT NULL,
  version           bigint      NOT NULL DEFAULT 0,
  created_at        timestamptz NOT NULL,
  FOREIGN KEY (payer_wallet_id, currency) REFERENCES wallets (id, currency),
  FOREIGN KEY (payee_wallet_id, currency) REFERENCES wallets (id, currency),
  CONSTRAINT payments_two_wallets CHECK (payer_wallet_id <> payee_wallet_id),
  CONSTRAINT payments_capture_within_authorization CHECK (captured_minor BETWEEN 0 AND authorized_minor),
  CONSTRAINT payments_refund_within_capture CHECK (refunded_minor BETWEEN 0 AND captured_minor),
  -- The status is always the one the amounts imply.
  CONSTRAINT payments_status_matches_amounts CHECK (CASE status
    WHEN 'CAPTURED'           THEN captured_minor > 0 AND refunded_minor = 0
    WHEN 'PARTIALLY_REFUNDED' THEN refunded_minor > 0 AND refunded_minor < captured_minor
    WHEN 'REFUNDED'           THEN captured_minor > 0 AND refunded_minor = captured_minor
    ELSE captured_minor = 0
  END)
);
-- The expiry job and reconciliation only ever look at open holds, a small part of the table.
CREATE INDEX payments_open_holds ON payments (expires_at) WHERE status = 'AUTHORIZED';

CREATE TABLE ledger_transactions (
  id                       uuid        PRIMARY KEY,
  type                     text        NOT NULL CHECK (type IN ('TOP_UP', 'TRANSFER', 'CAPTURE', 'REFUND')),
  currency                 varchar(3)  NOT NULL,
  payment_id               uuid        REFERENCES payments (id),
  -- A refund never edits the capture; it is a new transaction pointing at it.
  original_transaction_id  uuid        REFERENCES ledger_transactions (id),
  description              text,
  created_by               uuid        NOT NULL REFERENCES users (id),
  created_at               timestamptz NOT NULL DEFAULT now(),
  UNIQUE (id, currency),
  CONSTRAINT refund_names_its_original CHECK ((type = 'REFUND') = (original_transaction_id IS NOT NULL)),
  CONSTRAINT payment_types_name_a_payment CHECK ((type IN ('CAPTURE', 'REFUND')) = (payment_id IS NOT NULL))
);
-- One capture per payment, whatever the application does.
CREATE UNIQUE INDEX ledger_one_capture_per_payment ON ledger_transactions (payment_id) WHERE type = 'CAPTURE';

CREATE TABLE ledger_entries (
  id                   bigint      GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  transaction_id       uuid        NOT NULL,
  wallet_id            uuid        NOT NULL,
  currency             varchar(3)  NOT NULL,
  -- Signed: positive adds to the wallet, negative takes from it.
  amount_minor         bigint      NOT NULL CHECK (amount_minor <> 0),
  balance_after_minor  bigint      NOT NULL,
  created_at           timestamptz NOT NULL DEFAULT now(),
  FOREIGN KEY (transaction_id, currency) REFERENCES ledger_transactions (id, currency),
  FOREIGN KEY (wallet_id, currency) REFERENCES wallets (id, currency)
);
CREATE INDEX ledger_entries_wallet ON ledger_entries (wallet_id, id);
CREATE INDEX ledger_entries_transaction ON ledger_entries (transaction_id);

-- Written in the same transaction as the money movement it protects. status_code and
-- response_body are NULL only inside that transaction; no other session can ever see that.
CREATE TABLE idempotency_keys (
  user_id        uuid        NOT NULL REFERENCES users (id),
  idem_key       text        NOT NULL,
  operation      text        NOT NULL,
  request_hash   text        NOT NULL,
  status_code    int,
  response_body  text,
  created_at     timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (user_id, idem_key)
);
CREATE INDEX idempotency_keys_created ON idempotency_keys (created_at);

-- Events are stored with the change they describe and published to Redis afterwards.
CREATE TABLE outbox_events (
  id            bigint      GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  type          text        NOT NULL,
  aggregate_id  uuid        NOT NULL,
  payload       text        NOT NULL,
  created_at    timestamptz NOT NULL DEFAULT now(),
  published_at  timestamptz
);
CREATE INDEX outbox_unpublished ON outbox_events (id) WHERE published_at IS NULL;
CREATE INDEX outbox_published ON outbox_events (published_at) WHERE published_at IS NOT NULL;
