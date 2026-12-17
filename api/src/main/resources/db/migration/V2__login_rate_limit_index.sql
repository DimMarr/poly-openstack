-- Login rate limiting counts recent failed attempts per account in the audit log, which every
-- replica shares (docs/ARCHITECTURE.md section 9.4).
CREATE INDEX audit_log_username_action_ts_idx ON audit_log (username, action, ts DESC);
