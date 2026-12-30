RestFS 免 JDK 单机便携版
========================

1. 快速启动（默认 SQLite + 本地磁盘，无需安装 JDK）
   - Windows：直接双击 restfs.exe（或在终端运行 .\restfs.exe）
   - Linux：执行 ./bin/restfs

   首次启动会自动创建 data/ 目录、初始化 SQLite 数据库，并生成管理员令牌：
   data/state/admin-token

   浏览器打开 http://localhost:7378/console/ ，输入令牌内容即可登录。

2. 修改配置或连接外部 MySQL
   - 复制 config/restfs.env.example 为 config/restfs.env 并按注释修改。
   - 生成 43 位随机密钥（主密钥 / 管理员令牌）：
     Windows: .\restfs.exe --gen-secret
     Linux:   ./bin/restfs --gen-secret
   - 如需高级 Spring 配置，可在 config/ 下新建 application.yaml。
   - 如需 DBA 手工初始化 MySQL，请导入 sql/mysql.sql 并在 restfs.env 中设置 RESTFS_SQL_INIT_MODE=never。

3. 常用启动参数
   --data-dir=<目录>    指定数据目录（默认同级 data/）
   --config=<文件>      指定配置文件（默认 config/restfs.env）
   --gen-secret         生成单个 43 位 Base64URL 随机密钥并退出

4. Linux systemd 后台运行
   参考 service/restfs.service 模板配置开机自启。

更多文档：https://github.com/yyyyyyyysssss/restfs
