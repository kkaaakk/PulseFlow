-- No implicit credentials. Only authenticated administrators provision clients.
-- Times are Shanghai business times, consistent with campaign tables.
CREATE TABLE mcp_client (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    client_name VARCHAR(64) NOT NULL,
    operator_id BIGINT NOT NULL,
    token_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    credential_version BIGINT NOT NULL DEFAULT 1,
    scopes VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT '',
    enabled TINYINT NOT NULL DEFAULT 0,
    expires_at DATETIME NULL,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    created_by BIGINT NOT NULL,
    updated_by BIGINT NOT NULL,
    version BIGINT NOT NULL DEFAULT 1,
    CONSTRAINT ck_mcp_client_enabled CHECK (enabled IN (0,1)),
    CONSTRAINT ck_mcp_client_operator CHECK (operator_id > 0),
    UNIQUE KEY uk_mcp_client_name (client_name),
    UNIQUE KEY uk_mcp_client_token (token_hash)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
