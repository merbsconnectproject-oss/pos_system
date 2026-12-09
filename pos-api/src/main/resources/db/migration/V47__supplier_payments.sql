-- What has been paid to each supplier, so what is still owed can be known.
--
-- A supplier's purchases were already on record: every confirmed goods receipt,
-- less its reversals. What was missing was the other side — the shop paid a
-- supplier by MoMo or cheque and the system never heard of it, so the
-- Balances screen could only say how much had been bought, never how much was
-- owed. Owed is now purchases less these payments, summed when asked, never
-- stored: a stored balance is a second record that drifts from the first.
--
-- A payment is voided, not deleted or edited. One recorded against the wrong
-- supplier or for the wrong amount is voided with a reason and entered again,
-- so the history shows the mistake as well as the correction.

CREATE TABLE supplier_payment (
    id              uuid         PRIMARY KEY,
    supplier_id     uuid         NOT NULL REFERENCES supplier (id),

    -- The shop that paid, when one did. Null is head office paying centrally.
    outlet_id       uuid         REFERENCES outlet (id),

    -- When the money went, which is not when it was typed in.
    paid_on         date         NOT NULL,

    -- BR-11: pesewas.
    amount_pesewas  bigint       NOT NULL CHECK (amount_pesewas > 0),

    method          varchar(20)  NOT NULL
        CHECK (method IN ('CASH', 'MOBILE_MONEY', 'BANK_TRANSFER', 'CHEQUE')),
    reference       varchar(80),
    note            varchar(500),

    recorded_by     uuid         NOT NULL REFERENCES app_user (id),
    created_at      timestamptz  NOT NULL DEFAULT now(),

    is_voided       boolean      NOT NULL DEFAULT false,
    voided_by       uuid         REFERENCES app_user (id),
    voided_at       timestamptz,
    void_reason     varchar(500),

    synced_at       timestamptz,

    CONSTRAINT supplier_payment_void_is_complete CHECK (
        NOT is_voided OR (voided_by IS NOT NULL AND voided_at IS NOT NULL AND void_reason IS NOT NULL))
);

CREATE INDEX supplier_payment_by_supplier ON supplier_payment (supplier_id, paid_on DESC);

-- A void after the first push has to reach head office too (V41).
CREATE TRIGGER supplier_payment_resend_on_change
    AFTER UPDATE ON supplier_payment
    FOR EACH ROW EXECUTE FUNCTION mark_row_unsent('id');
