-- Settings an outlet can hold apart from the rest of the business.
--
-- business_settings stays the default every outlet starts from. A row here
-- takes over one section of it for one outlet, a section at a time: the
-- *_custom flag says whether this outlet has its own values for that section,
-- and while it is false the columns beside it are not read. No row, or every
-- flag false, is an outlet running on the default.
--
-- Only head office keeps rows here. It publishes each outlet the default with
-- that outlet's sections laid over it, and a branch applies the result to its
-- own business_settings row as it always has.
CREATE TABLE outlet_settings (
    outlet_id                      uuid        PRIMARY KEY REFERENCES outlet (id) ON DELETE CASCADE,

    -- Hardware & receipts
    receipts_custom                boolean     NOT NULL DEFAULT false,
    receipt_printer_width          text        CHECK (receipt_printer_width IN ('80mm', '58mm')),
    auto_print_receipt             boolean,
    receipt_print_minimum_pesewas  bigint      CHECK (receipt_print_minimum_pesewas >= 0),
    show_cashier_on_receipt        boolean,
    receipt_header_message         text,
    receipt_footer_policy          text,

    -- Approvals & limits. Role discount ceilings stay business-wide.
    approvals_custom               boolean     NOT NULL DEFAULT false,
    idle_lock_minutes              integer     CHECK (idle_lock_minutes BETWEEN 1 AND 480),
    adjustment_approval_pesewas    bigint      CHECK (adjustment_approval_pesewas >= 0),
    cash_variance_pesewas          bigint      CHECK (cash_variance_pesewas >= 0),
    enforce_floor_price_approval   boolean,
    enforce_void_approval          boolean,
    enforce_blind_shift_count      boolean,

    -- Tax
    tax_custom                     boolean     NOT NULL DEFAULT false,
    tax_enabled                    boolean,
    tax_rate_percent               numeric(5,2) CHECK (tax_rate_percent >= 0 AND tax_rate_percent <= 100),

    -- Cloud Sync
    sync_custom                    boolean     NOT NULL DEFAULT false,
    cloud_sync_interval_minutes    integer     CHECK (cloud_sync_interval_minutes BETWEEN 15 AND 1440
                                                      AND cloud_sync_interval_minutes % 15 = 0),

    updated_at                     timestamptz NOT NULL DEFAULT now(),
    updated_by                     uuid,

    -- A custom section is a complete one: half a section would read the other
    -- half from nowhere.
    CHECK (NOT receipts_custom OR (receipt_printer_width IS NOT NULL AND auto_print_receipt IS NOT NULL
        AND receipt_print_minimum_pesewas IS NOT NULL AND show_cashier_on_receipt IS NOT NULL)),
    CHECK (NOT approvals_custom OR (idle_lock_minutes IS NOT NULL AND adjustment_approval_pesewas IS NOT NULL
        AND cash_variance_pesewas IS NOT NULL AND enforce_floor_price_approval IS NOT NULL
        AND enforce_void_approval IS NOT NULL AND enforce_blind_shift_count IS NOT NULL)),
    CHECK (NOT tax_custom OR (tax_enabled IS NOT NULL AND tax_rate_percent IS NOT NULL)),
    CHECK (NOT sync_custom OR cloud_sync_interval_minutes IS NOT NULL)
);

-- A branch: keep this shop's own receipt and printer settings when head office
-- publishes. What head office last sent is kept beside them, so turning the
-- override off restores head office's settings at once, online or not.
-- NULL until a head office that publishes receipt settings has been heard from;
-- until then the receipt settings are the branch's own, as they always were.
ALTER TABLE business_settings
    ADD COLUMN receipts_local_override boolean NOT NULL DEFAULT false,
    ADD COLUMN published_receipts      jsonb;
