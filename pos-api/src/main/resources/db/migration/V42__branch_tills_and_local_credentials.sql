-- 1 ─────────────────────────────────────────────────────────────────────────
-- A password or PIN set at a branch survives the next configuration pull.
--
-- The pull rewrites every staff member's hashes from head office. Once it ran
-- on a timer, a cashier who chose their own password at first sign-in had it
-- put back within the interval. The pull now replaces a branch's credentials
-- only with ones head office changed more recently than the branch did, and
-- this column is when the branch did.
--
-- Written by trigger, so every path counts — own password, own PIN, an
-- administrator's reset — and not by the pull itself, which says so with
-- pos.pulling.
ALTER TABLE app_user ADD COLUMN IF NOT EXISTS local_credentials_at timestamptz;

--
-- AFTER, with its own narrow UPDATE, for the reason V40 gives: audit entries
-- name their actor by foreign key from a separate connection, and a BEFORE
-- trigger on app_user would make every Hibernate update of a user hold the lock
-- that entry has to wait for.
CREATE OR REPLACE FUNCTION note_local_credentials() RETURNS trigger AS $$
BEGIN
    IF current_setting('pos.pulling', true) IS DISTINCT FROM 'on'
       AND (NEW.password_hash, NEW.pin_hash, NEW.must_change_password)
           IS DISTINCT FROM (OLD.password_hash, OLD.pin_hash, OLD.must_change_password) THEN
        -- Names only this column, so it neither recurses here nor locks a key.
        UPDATE app_user SET local_credentials_at = now() WHERE id = NEW.id;
    END IF;
    RETURN NULL;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER app_user_note_local_credentials
    AFTER UPDATE ON app_user
    FOR EACH ROW EXECUTE FUNCTION note_local_credentials();

-- 2 ─────────────────────────────────────────────────────────────────────────
-- A branch's tills go up with its trading.
--
-- Every shift names its till, and a sale its shift. A branch's till is created
-- on the branch, so head office had never heard of it and refused every shift —
-- and with it every sale, payment and line the branch sent. The till now
-- travels first, and is re-sent when it changes (its receipt counter moves with
-- every sale, which is what keeps head office's copy of the block honest).
CREATE TRIGGER terminal_resend_on_change
    AFTER UPDATE ON terminal
    FOR EACH ROW EXECUTE FUNCTION mark_row_unsent('id');
