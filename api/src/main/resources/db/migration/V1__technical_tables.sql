-- Technical data only. No business data (users, quotas, VMs...) may live here: Kubernetes is
-- the source of truth (docs/adr/0003-kubernetes-source-of-truth.md).

CREATE TABLE credentials (
    username      VARCHAR(32)  PRIMARY KEY,
    password_hash VARCHAR(255) NOT NULL,
    updated_at    TIMESTAMPTZ  NOT NULL DEFAULT now(),
    -- Tombstone: a deleted name cannot be reused while its x509 certificates may still be valid
    -- (docs/adr/0006-user-credentials-x509-csr.md).
    deleted_at    TIMESTAMPTZ
);

CREATE TABLE sessions (
    jti        UUID        PRIMARY KEY,
    username   VARCHAR(32) NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL,
    revoked    BOOLEAN     NOT NULL DEFAULT FALSE
);
CREATE INDEX sessions_username_idx ON sessions (username);

CREATE TABLE audit_log (
    id       BIGSERIAL    PRIMARY KEY,
    ts       TIMESTAMPTZ  NOT NULL DEFAULT now(),
    username VARCHAR(32)  NOT NULL,
    action   VARCHAR(64)  NOT NULL,
    target   VARCHAR(255),
    result   VARCHAR(32)  NOT NULL
);
CREATE INDEX audit_log_ts_idx ON audit_log (ts DESC);
