-- RestFS SQLite 3 初始化建表脚本
-- 默认情况下 RestFS 启动时会自动执行内嵌建表脚本；如需手动初始化或离线检查表结构，可直接执行：
--   sqlite3 restfs.db < sqlite.sql

PRAGMA journal_mode = WAL;
PRAGMA foreign_keys = ON;

CREATE TABLE IF NOT EXISTS storage_instance (
    storage_id TEXT NOT NULL PRIMARY KEY,
    name TEXT NOT NULL,
    storage_type TEXT NOT NULL,
    config_ciphertext TEXT NOT NULL,
    enabled INTEGER NOT NULL,
    is_default INTEGER NOT NULL,
    version INTEGER NOT NULL DEFAULT 1,
    created_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%f','now')),
    updated_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%f','now'))
);

CREATE TABLE IF NOT EXISTS app (
    app_id TEXT NOT NULL PRIMARY KEY,
    app_name TEXT NOT NULL,
    secret_ciphertext TEXT NOT NULL,
    status TEXT NOT NULL DEFAULT 'ACTIVE',
    permissions TEXT NOT NULL,
    default_visibility TEXT NOT NULL DEFAULT 'PRIVATE',
    max_size INTEGER NOT NULL,
    webdav_mode TEXT NOT NULL DEFAULT 'OFF',
    created_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%f','now')),
    updated_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%f','now'))
);

-- 每个应用包含一个 default 和可选的自定义分流规则。
CREATE TABLE IF NOT EXISTS app_space (
    app_id TEXT NOT NULL,
    storage_id TEXT NOT NULL,
    bucket_name TEXT NOT NULL,
    space_code VARCHAR(64) NOT NULL DEFAULT 'default',
    PRIMARY KEY (app_id, space_code)
);
CREATE INDEX IF NOT EXISTS idx_app_space_instance ON app_space (storage_id);

CREATE TABLE IF NOT EXISTS resource_policy (
    scope_key VARCHAR(100) PRIMARY KEY NOT NULL,
    settings TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS app_webdav_password (
    app_id TEXT PRIMARY KEY NOT NULL,
    password_hash TEXT NULL,
    FOREIGN KEY (app_id) REFERENCES app(app_id) ON DELETE CASCADE
);

CREATE TABLE IF NOT EXISTS upload_grant (
    grant_key TEXT NOT NULL PRIMARY KEY,
    expires_at TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_grant_expiry ON upload_grant (expires_at);

CREATE TABLE IF NOT EXISTS file_object (
    space_code VARCHAR(64),
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    app_id TEXT NOT NULL,
    subject TEXT,
    visibility TEXT NOT NULL DEFAULT 'PRIVATE',
    request_key TEXT UNIQUE,
    file_id TEXT NOT NULL UNIQUE,
    storage_id TEXT NOT NULL,
    bucket_name TEXT NOT NULL,
    object_key TEXT NOT NULL,
    external_path TEXT,
    original_name TEXT NOT NULL,
    content_type TEXT NOT NULL,
    file_size INTEGER NOT NULL,
    etag TEXT NOT NULL,
    checksum_algorithm TEXT NOT NULL,
    checksum TEXT NULL,
    checksum_due_at TEXT NULL,
    status TEXT NOT NULL,
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL,
    UNIQUE (storage_id, bucket_name, object_key)
);
CREATE INDEX IF NOT EXISTS idx_file_status_created ON file_object (status, created_at);
CREATE INDEX IF NOT EXISTS idx_file_app_status_id ON file_object (app_id, status, id);
CREATE INDEX IF NOT EXISTS idx_file_status_id ON file_object (status, id);
CREATE INDEX IF NOT EXISTS idx_checksum ON file_object (app_id, checksum_algorithm, checksum, file_size);
CREATE INDEX IF NOT EXISTS idx_checksum_due ON file_object (status, checksum_due_at);
CREATE INDEX IF NOT EXISTS idx_delete ON file_object (status, updated_at);

CREATE TABLE IF NOT EXISTS upload_session (
    space_code VARCHAR(64) NOT NULL,
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    app_id TEXT NOT NULL,
    subject TEXT,
    visibility TEXT NOT NULL DEFAULT 'PRIVATE',
    request_key TEXT UNIQUE,
    expected_checksum TEXT,
    upload_id TEXT NOT NULL UNIQUE,
    file_object_id INTEGER UNIQUE,
    storage_id TEXT NOT NULL,
    bucket_name TEXT NOT NULL,
    object_key TEXT NOT NULL,
    storage_upload_id TEXT,
    original_name TEXT NOT NULL,
    content_type TEXT NOT NULL,
    total_size INTEGER NOT NULL,
    total_parts INTEGER NOT NULL,
    part_size INTEGER NOT NULL,
    uploaded_parts INTEGER NOT NULL DEFAULT 0,
    uploaded_bytes INTEGER NOT NULL DEFAULT 0,
    status TEXT NOT NULL,
    expires_at TEXT NOT NULL,
    merge_attempts INTEGER NOT NULL DEFAULT 0,
    merge_started_at TEXT,
    completed_at TEXT,
    error_message TEXT,
    lease_id TEXT,
    lease_until TEXT,
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_upload_app_id ON upload_session (app_id, id);
CREATE INDEX IF NOT EXISTS idx_upload_status_id ON upload_session (status, id);
CREATE INDEX IF NOT EXISTS idx_expiry ON upload_session (status, expires_at);
CREATE INDEX IF NOT EXISTS idx_recovery ON upload_session (status, lease_until);
CREATE INDEX IF NOT EXISTS idx_retention ON upload_session (status, updated_at);

CREATE TABLE IF NOT EXISTS upload_part (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    task_id INTEGER NOT NULL,
    part_number INTEGER NOT NULL,
    part_size INTEGER NOT NULL,
    etag TEXT,
    checksum TEXT NOT NULL,
    status TEXT NOT NULL,
    lease_id TEXT,
    lease_until TEXT,
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL,
    UNIQUE (task_id, part_number)
);
