-- Provider-owned tables. No joins or foreign keys into EVCharge.
CREATE TABLE ev_mock.payment (
    merchant_ref uuid PRIMARY KEY,
    order_id bigint UNIQUE NOT NULL CHECK (order_id > 0),
    amount_paise bigint NOT NULL CHECK (amount_paise > 0),
    currency text NOT NULL CHECK (currency = 'INR'),
    payment_id uuid UNIQUE NOT NULL DEFAULT gen_random_uuid(),
    status text NOT NULL CHECK (status IN ('CAPTURED', 'DECLINED')),
    recorded_at timestamptz NOT NULL DEFAULT clock_timestamp()
);

CREATE TABLE ev_mock.refund (
    merchant_ref uuid PRIMARY KEY,
    payment_id uuid NOT NULL REFERENCES ev_mock.payment(payment_id),
    amount_paise bigint NOT NULL CHECK (amount_paise > 0),
    currency text NOT NULL CHECK (currency = 'INR'),
    refund_id uuid UNIQUE NOT NULL DEFAULT gen_random_uuid(),
    recorded_at timestamptz NOT NULL DEFAULT clock_timestamp()
);
CREATE INDEX refunds_per_payment ON ev_mock.refund(payment_id);
