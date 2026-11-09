-- 🤖 Adesk ↔ MoySklad MCP (2026-11-09, docs/superpowers/specs/2026-11-09-adesk-mcp-design.md).
-- Claude (Claude Code va claude.ai) bot ichidagi /mcp orqali farqlarni topadi va SuperAdmin Telegram'da ✅ bosgach tuzatadi.
--   mcp_token         — kirish kalitlari: KEY (botda olingan, Claude Code uchun) yoki OAUTH (claude.ai ulanishi).
--                       Kalitning o'zi saqlanmaydi, faqat SHA-256 xeshi. Muddati 90 kun, botdan bekor qilinadi.
--   mcp_oauth_client  — claude.ai dinamik ro'yxatdan o'tgan mijozlar (RFC 7591).
--   mcp_oauth_request — /oauth/authorize so'rovi: Telegram'da tasdiq kutadi, keyin bir martalik kod beradi.
--   mcp_fix           — tuzatish: preview → Telegram'da tasdiq kutish → bajarildi/rad/muddati o'tdi.
CREATE TABLE IF NOT EXISTS mcp_token (
    id            BIGSERIAL PRIMARY KEY,
    token_hash VARCHAR(64) NOT NULL UNIQUE,
    kind          VARCHAR(8)   NOT NULL,
    name          VARCHAR(120),
    user_id       BIGINT       NOT NULL,
    client_id     VARCHAR(64),
    created_at    TIMESTAMPTZ  NOT NULL DEFAULT now(),
    last_used_at  TIMESTAMPTZ,
    expires_at    TIMESTAMPTZ  NOT NULL,
    revoked       BOOLEAN      NOT NULL DEFAULT FALSE
);

CREATE TABLE IF NOT EXISTS mcp_oauth_client (
    client_id     VARCHAR(64)  PRIMARY KEY,
    name          VARCHAR(200),
    redirect_uris TEXT         NOT NULL,
    created_at    TIMESTAMPTZ  NOT NULL DEFAULT now()
);

CREATE TABLE IF NOT EXISTS mcp_oauth_request (
    id             VARCHAR(32)  PRIMARY KEY,
    client_id      VARCHAR(64)  NOT NULL,
    redirect_uri   TEXT         NOT NULL,
    state          TEXT,
    code_challenge VARCHAR(128) NOT NULL,
    short_code     VARCHAR(8)   NOT NULL,
    status         VARCHAR(10)  NOT NULL DEFAULT 'PENDING',
    user_id        BIGINT,
    code_hash      VARCHAR(64),
    created_at     TIMESTAMPTZ  NOT NULL DEFAULT now(),
    expires_at     TIMESTAMPTZ  NOT NULL
);
CREATE INDEX IF NOT EXISTS ix_mcp_oauth_request_code ON mcp_oauth_request (code_hash);

CREATE TABLE IF NOT EXISTS mcp_fix (
    id            VARCHAR(12)  PRIMARY KEY,
    action        VARCHAR(24)  NOT NULL,
    target        TEXT         NOT NULL,
    params        TEXT,
    preview       TEXT         NOT NULL,
    fingerprint   VARCHAR(64),
    status        VARCHAR(10)  NOT NULL,
    requested_by  BIGINT,
    approved_by   BIGINT,
    tg_chat       BIGINT,
    tg_msg        INTEGER,
    result        TEXT,
    created_at    TIMESTAMPTZ  NOT NULL DEFAULT now(),
    expires_at    TIMESTAMPTZ  NOT NULL,
    updated_at    TIMESTAMPTZ  NOT NULL DEFAULT now()
);
CREATE INDEX IF NOT EXISTS ix_mcp_fix_status ON mcp_fix (status, updated_at);
