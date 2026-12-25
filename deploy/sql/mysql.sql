-- RestFS MySQL 8.0+ 初始化建表脚本
-- 默认情况下 RestFS 启动时会自动执行内嵌建表脚本；如需人工提前建库建表（例如受限 DBA 权限），可直接执行本文件。
-- 推荐建库语句：
--   CREATE DATABASE IF NOT EXISTS restfs DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
--   USE restfs;

CREATE TABLE IF NOT EXISTS storage_instance (
    storage_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    name VARCHAR(128) NOT NULL,
    storage_type VARCHAR(16) NOT NULL,
    config_ciphertext TEXT NOT NULL,
    enabled BOOLEAN NOT NULL,
    is_default BOOLEAN NOT NULL,
    version BIGINT NOT NULL DEFAULT 1,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3)
);

CREATE TABLE IF NOT EXISTS app (
    app_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    app_name VARCHAR(128) NOT NULL,
    secret_ciphertext VARCHAR(128) NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'ACTIVE',
    permissions VARCHAR(256) NOT NULL,
    default_visibility VARCHAR(16) NOT NULL DEFAULT 'PRIVATE',
    max_size BIGINT NOT NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3)
);

-- sort_order = 0 表示应用默认存储目标；每条记录授权一个 (storage_id, bucket_name) 目标
CREATE TABLE IF NOT EXISTS app_storage (
    app_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    storage_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    bucket_name VARCHAR(128) NOT NULL,
    display_name VARCHAR(128) NOT NULL,
    sort_order INT NOT NULL,
    PRIMARY KEY (app_id, storage_id, bucket_name),
    UNIQUE (app_id, sort_order),
    INDEX idx_app_storage_instance (storage_id)
);

CREATE TABLE IF NOT EXISTS upload_grant (
    grant_key CHAR(64) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    expires_at DATETIME(3) NOT NULL,
    INDEX idx_grant_expiry (expires_at)
);

CREATE TABLE IF NOT EXISTS file_object (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    app_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    subject VARCHAR(128),
    visibility VARCHAR(16) NOT NULL DEFAULT 'PRIVATE',
    request_key CHAR(64) CHARACTER SET ascii COLLATE ascii_bin UNIQUE,
    file_id CHAR(22) CHARACTER SET ascii COLLATE ascii_bin NOT NULL UNIQUE,
    storage_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    bucket_name VARCHAR(128) NOT NULL,
    object_key VARCHAR(128) NOT NULL,
    external_path VARCHAR(1024),
    original_name VARCHAR(512) NOT NULL,
    content_type VARCHAR(255) NOT NULL,
    file_size BIGINT NOT NULL,
    etag VARCHAR(128) NOT NULL,
    checksum_algorithm VARCHAR(16) NOT NULL,
    checksum VARCHAR(128) NULL,
    checksum_due_at DATETIME(3) NULL,
    status VARCHAR(24) NOT NULL,
    created_at DATETIME(3) NOT NULL,
    updated_at DATETIME(3) NOT NULL,
    UNIQUE (storage_id, bucket_name, object_key),
    INDEX idx_file_status_created (status, created_at),
    INDEX idx_file_app_status_id (app_id, status, id),
    INDEX idx_file_status_id (status, id),
    INDEX idx_checksum (app_id, checksum_algorithm, checksum, file_size),
    INDEX idx_checksum_due (status, checksum_due_at),
    INDEX idx_delete (status, updated_at)
);

CREATE TABLE IF NOT EXISTS upload_session (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    app_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    subject VARCHAR(128),
    visibility VARCHAR(16) NOT NULL DEFAULT 'PRIVATE',
    request_key CHAR(64) CHARACTER SET ascii COLLATE ascii_bin UNIQUE,
    expected_checksum CHAR(64),
    upload_id CHAR(22) CHARACTER SET ascii COLLATE ascii_bin NOT NULL UNIQUE,
    file_object_id BIGINT UNIQUE,
    storage_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    bucket_name VARCHAR(128) NOT NULL,
    object_key VARCHAR(128) NOT NULL,
    storage_upload_id VARCHAR(1024),
    original_name VARCHAR(512) NOT NULL,
    content_type VARCHAR(255) NOT NULL,
    total_size BIGINT NOT NULL,
    total_parts INT NOT NULL,
    part_size INT NOT NULL,
    uploaded_parts INT NOT NULL DEFAULT 0,
    uploaded_bytes BIGINT NOT NULL DEFAULT 0,
    status VARCHAR(24) NOT NULL,
    expires_at DATETIME(3) NOT NULL,
    merge_attempts INT NOT NULL DEFAULT 0,
    merge_started_at DATETIME(3),
    completed_at DATETIME(3),
    error_message VARCHAR(255),
    lease_id CHAR(22) CHARACTER SET ascii COLLATE ascii_bin,
    lease_until DATETIME(3),
    created_at DATETIME(3) NOT NULL,
    updated_at DATETIME(3) NOT NULL,
    INDEX idx_upload_app_id (app_id, id),
    INDEX idx_upload_status_id (status, id),
    INDEX idx_expiry (status, expires_at),
    INDEX idx_recovery (status, lease_until),
    INDEX idx_retention (status, updated_at)
);

CREATE TABLE IF NOT EXISTS upload_part (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    task_id BIGINT NOT NULL,
    part_number INT NOT NULL,
    part_size BIGINT NOT NULL,
    etag VARCHAR(128),
    checksum VARCHAR(64) NOT NULL,
    status VARCHAR(16) NOT NULL,
    lease_id CHAR(22) CHARACTER SET ascii COLLATE ascii_bin,
    lease_until DATETIME(3),
    created_at DATETIME(3) NOT NULL,
    updated_at DATETIME(3) NOT NULL,
    UNIQUE (task_id, part_number)
);
