-- Dollar thresholds cannot be converted without a provider allowance. Preserve opt-outs;
-- use the new 20% default for everyone else. Trial warnings remain mandatory.
ALTER TABLE app_user ADD COLUMN ai_usage_warning_percent numeric(5,2) NOT NULL DEFAULT 20.00
    CHECK (ai_usage_warning_percent >= 0 AND ai_usage_warning_percent <= 100);
UPDATE app_user SET ai_usage_warning_percent = 0 WHERE ai_credit_warning_usd = 0;
