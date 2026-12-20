-- The moment before which no token for this account (or for anyone at this hospital) is
-- honoured any more. Set when a password changes, an account is deactivated or a
-- hospital is suspended; null means no cut-off. Reopening an account or a hospital does
-- not clear it, so the sessions it held when it closed stay closed.
ALTER TABLE app_users ADD COLUMN sessions_valid_after timestamp(6) with time zone;
ALTER TABLE tenants ADD COLUMN sessions_valid_after timestamp(6) with time zone;
