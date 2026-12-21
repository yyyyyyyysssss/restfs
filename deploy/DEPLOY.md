# Docker Compose 部署

在项目根目录进入 `deploy`，使用 Docker Compose v2.20.2 或更高版本。构建时会将控制台打入服务端 JAR，只需访问 [控制台](http://localhost:9097/console/)。内置 MySQL 仅在容器网络内可见。

## 首次启动

在 `deploy` 目录任选一段命令生成一次 `.env`。已有配置请直接编辑，保留原主密钥。生成的文件包含数据库密码、主密钥和控制台令牌，请妥善保管。

**PowerShell**

```powershell
if (!(Test-Path .env)) {
  Get-Content .env.example | ForEach-Object {
    if ($_ -match '=$') {
      $bytes = New-Object byte[] 32
      [Security.Cryptography.RandomNumberGenerator]::Create().GetBytes($bytes)
      $_ + [Convert]::ToBase64String($bytes).TrimEnd('=').Replace('+','-').Replace('/','_')
    } else { $_ }
  } | Set-Content .env -Encoding ascii
}
```

**Linux / macOS**

```bash
if [ ! -e .env ]; then
  (umask 077
   while IFS= read -r line; do
     case "$line" in *=) line="$line$(openssl rand -base64 32 | tr '+/' '-_' | tr -d '=')" ;; esac
     printf '%s\n' "$line"
   done < .env.example > .env)
fi
```

默认启动内嵌 Console 的 RestFS 和 MySQL 8.4，首次启动创建 LOCAL 存储实例。Docker 卷 objects 保存本地对象和 SFTP、WebDAV 暂存分片，mysql 保存数据库。

```sh
docker compose up -d --build
docker compose logs -f restfs
```

使用 `RESTFS_ADMIN_TOKEN` 登录，进入「存储」新增实例，再到「应用」分配实例和对应的桶。生产环境请使用 HTTPS 并设置 `RESTFS_CONSOLE_SECURE_COOKIE=true`。

## 选择服务

- 使用自带 MySQL 时保留 `COMPOSE_PROFILES=mysql`。
- 使用已有 MySQL 8 时清空 `COMPOSE_PROFILES=`，设置 `DB_HOST=主机:3306`、`DB_NAME`、`DB_USERNAME` 和 `DB_PASSWORD`。提前建库并授予建表和读写权限。
- MinIO、其他 S3、SFTP 和 WebDAV 在控制台配置。地址以 Server 的网络为准。容器的 localhost 仅指容器自身。
- 可用 `RESTFS_STORAGE_ALLOWED_HOSTS` 指定允许访问的主机名或 IP，用英文逗号分隔。默认禁止回环、链路本地和组播地址。仅向可信管理员开放控制台，配合网络出站规则限制访问范围。
- 配置使用 AES-GCM 加密。默认使用 `RESTFS_MASTER_KEY`，也可在首次启动前设置独立的 `RESTFS_STORAGE_MASTER_KEY`。请单独备份密钥和数据库，后续直接替换密钥会导致已有配置无法解密。

## 数据库初始化

服务每次启动时由 Spring Boot 执行 [schema.sql](sql/schema.sql)，通过 CREATE TABLE IF NOT EXISTS 创建缺失的表。已有表的结构和数据保持不变。服务启动后自动注册默认本地存储实例。

本项目仅提供当前完整表结构，不提供旧库升级脚本。请使用空库部署，避免将服务指向旧版数据库。

## 分片暂存

S3 使用原生分片上传。LOCAL 在目标文件系统内合并。SFTP 和 WebDAV 在文件系统中暂存分片，收齐后按顺序读出，流式上传到目标端。按所有未完成任务的总大小预留空间，并为重试和临时文件留出余量。

单实例默认使用 `RESTFS_ROOT` 下的 `.staging/<存储ID>` 和 `.dav/<存储ID>`，分别用于 SFTP 和 WebDAV。也可设置 `RESTFS_STAGING_DIRECTORY=/mnt/restfs-parts`，此时使用该目录下的 `SFTP/<存储ID>` 和 `WEBDAV/<存储ID>`。自定义目录需要另行挂载持久卷。变更目录前先完成或取消在途任务，或停机迁移分片并保留目录结构。

多 Pod 需使用同一数据库，所有实例将同一个支持原子重命名的可读写共享卷（如 RWX PVC）挂载到相同的暂存路径。使用 LOCAL 时还要共享对象目录。动态存储配置只在当前进程内即时生效，修改后需同步其他实例。升级时避免新旧版本同时处理分片。已有 SFTP 任务仍从远端读取原有分片。
