# RestFS 部署指南

> 当前版本需要新的数据库和独立的存储目录。请在部署前备份旧环境并保留原数据。启动脚本只初始化新表，不会迁移旧的应用绑定、上传任务或托管对象。新对象位于各存储位置的 `.restfs/app-<appId>/` 下。

RestFS 使用单个一体化 `Dockerfile` 打包前端控制台（`restfs-console`）与后端服务（`restfs-server`）：

- **默认 SQLite**：单机部署，一键启动时自动执行建表 SQL 并生成密钥；
- **可选 MySQL**：支持多节点集群部署，由用户自行准备 MySQL 实例并执行建表 SQL。

```text
deploy/
├── Dockerfile           # 一体化镜像（Node 构建前端 + Maven 打包后端 + JRE 21 运行）
├── docker-compose.yaml  # Docker Compose 编排
├── .env.example         # 环境变量模板
└── sql/
    ├── sqlite.sql       # SQLite 建表语句（容器启动自动执行，也可手工查看）
    └── mysql.sql        # MySQL 8.0+ 建表语句（使用 MySQL 时请手动执行）
```

---

## WebDAV 服务端

已有 `app_space` 且仅缺少 `app.webdav_mode` 的数据库，备份并停服后执行一次 [MySQL](sql/upgrades/webdav-mysql.sql) 或 [SQLite](sql/upgrades/webdav-sqlite.sql) 补列脚本。新库无需重复执行。脚本不迁移更早版本的应用绑定或文件。

应用默认关闭 WebDAV。使用 HTTPS 代理 `/dav/`，保留外部主机和协议、Authorization、Destination、Depth、Overwrite、Range 及条件头，允许扩展 HTTP 方法通过。代理不得直接响应 OPTIONS 或删除 DAV 响应头。上传需要为 `file.root/.direct` 预留暂存空间。详见[服务端说明](../docs/webdav-server.md)。

## 首次启动

默认 **SQLite 单机模式**，无需配置 `.env`，在 `deploy/` 目录直接一键启动：

```bash
cd deploy
docker compose up -d --build
```

启动后会自动初始化 `/data/state/restfs.db` 并生成密钥，查看控制台登录令牌：

```bash
docker compose exec restfs cat /data/state/admin-token
```

浏览器访问 `http://localhost:7378/console/` 输入令牌即可登录。

---

## 切换 MySQL（集群部署）

需要多节点集群部署时，使用外部 MySQL 8.0+（各节点共享同一套 MySQL 与相同的 `RESTFS_MASTER_KEY`）：

### 节点配置同步

各节点使用相同的存储加密密钥。如果单独设置了 `RESTFS_STORAGE_MASTER_KEY`，请在所有节点保持一致。多节点使用 LOCAL 存储时，需要将同一份文件目录挂载到所有节点。

| 环境变量 | 默认值 | 用途 |
| --- | --- | --- |
| `RESTFS_STORAGE_REFRESH_ENABLED` | MySQL 开启，SQLite 关闭 | 控制存储配置轮询 |
| `RESTFS_STORAGE_REFRESH_INTERVAL` | `30s` | 首次轮询延迟和每轮结束后的等待时间，须为正值 |
| `RESTFS_APP_CACHE_TTL` | `30s` | 应用身份、密钥、权限和分流规则的缓存期限，设为 `0s` 可关闭缓存 |

控制台保存后，当前节点立即更新存储快照。其他节点轮询实例 ID、版本、启用和默认状态，按需获取变更的配置。读取或初始化失败时保留上次成功的快照，下一轮重试。存储同步和应用缓存分别生效，新建存储后建议等各节点均可见再切换应用分流。

禁用应用或轮换密钥后，其他节点在缓存到期前仍可能接受旧凭证。配置轮询和应用缓存均不提供即时撤销保证。无需新增数据库表。

### 1. 手动建库并执行 SQL

```bash
mysql -u root -p -e "CREATE DATABASE IF NOT EXISTS restfs DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;"
mysql -u root -p restfs < deploy/sql/mysql.sql
```

### 2. 配置 `deploy/.env`

```bash
cd deploy
cp .env.example .env
```

取消注释并填写 MySQL 与密钥项（可用 `openssl rand -base64 32 | tr '+/' '-_' | tr -d '='` 生成随机串）：

```env
RESTFS_DB_TYPE=mysql
DB_HOST=192.168.1.10:3306
DB_NAME=restfs
DB_USERNAME=restfs
DB_PASSWORD=你的数据库密码
RESTFS_MASTER_KEY=你的32字节主密钥
RESTFS_ADMIN_TOKEN=你的管理员令牌
```

### 3. 启动服务

```bash
docker compose up -d --build
```

*(MySQL 模式默认不自动执行建表语句；如确需启动自动建表，可额外设置 `RESTFS_SQL_INIT_MODE=always`。)*

---

## 生产注意事项

- **HTTPS 与访问地址**：通过反向代理对外提供 HTTPS 时，将 `RESTFS_PUBLIC_URL` 改为实际域名，并将 `RESTFS_CONSOLE_SECURE_COOKIE` 设为 `true`。
- **反向代理缓冲**：Nginx 反代建议配置 `client_max_body_size 25m;`、`proxy_request_buffering off;`、`proxy_buffering off;`，避免大文件上传超限及视频流播放被缓冲拖慢。
- **备份主密钥**：务必单独备份 `RESTFS_MASTER_KEY`（SQLite 模式下在 `/data/state/master-key`），丢失后无法解密已保存的应用与存储凭证。
