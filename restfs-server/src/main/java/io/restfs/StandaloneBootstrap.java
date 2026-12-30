package io.restfs;

import org.springframework.core.env.Environment;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermission;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 仅在单机免 JDK 发行包模式（-Drestfs.standalone=true）下启用的启动引导。
 * Docker 容器与本地开发模式未开启此开关时完全跳过，保持原有行为不变。
 */
final class StandaloneBootstrap {

    static final String STANDALONE_PROP = "restfs.standalone";
    static final String HOME_PROP = "restfs.home";

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Pattern SECRET_PATTERN = Pattern.compile("^[a-zA-Z0-9_-]{43}$");
    private static final Set<PosixFilePermission> OWNER_READ_WRITE = EnumSet.of(
            PosixFilePermission.OWNER_READ,
            PosixFilePermission.OWNER_WRITE
    );

    private StandaloneBootstrap() {
    }

    record Result(boolean shouldStart, String[] filteredArgs, Summary summary) {
    }

    record Summary(Path home, Path tokenFile) {
        private String display(Path path) {
            Path absolute = path.toAbsolutePath().normalize();
            if (!absolute.startsWith(home)) return absolute.toString();
            return "./" + home.relativize(absolute).toString().replace(java.io.File.separatorChar, '/');
        }

        void print(Environment env, PrintStream out) {
            String version = firstNonBlank(env.getProperty("jpackage.app-version"),
                    RestFsApplication.class.getPackage().getImplementationVersion(), "dev");
            String db = "mysql".equalsIgnoreCase(env.getProperty("restfs.db.type")) ? "MySQL" : "SQLite";
            String host = env.getProperty("server.address", "").trim();
            if (host.isEmpty() || host.equals("127.0.0.1") || host.equals("0.0.0.0")) host = "localhost";
            if (host.equals("::")) host = "[::1]";
            if (host.contains(":") && !host.startsWith("[")) host = "[" + host + "]";
            String scheme = env.getProperty("server.ssl.enabled", Boolean.class, false) ? "https" : "http";
            String context = env.getProperty("server.servlet.context-path", "").replaceAll("/+$", "");
            String url = scheme + "://" + host + ":" + env.getProperty("local.server.port") + context + "/console/";
            boolean usesTokenFile = tokenFile != null && System.getProperty("RESTFS_ADMIN_TOKEN", "")
                    .equals(env.getProperty("restfs.auth.admin-token", System.getProperty("RESTFS_ADMIN_TOKEN")));
            out.printf("""

                    RestFS

                      Version       %s
                      Database      %s
                      Storage       %s

                      Console       %s
                      Admin token   %s

                      RestFS is ready.

                      Press Ctrl+C to stop.

                    """, version, db, display(Path.of(env.getRequiredProperty("file.root"))), url,
                    usesTokenFile ? display(tokenFile) : "Configured externally");
        }
    }

    static Result prepare(String[] args) {
        return prepare(args, System.getenv(), System.out);
    }

    static Result prepare(String[] args, Map<String, String> env, PrintStream out) {
        if (!Boolean.getBoolean(STANDALONE_PROP)) {
            return new Result(true, args, null);
        }
        for (String arg : args) {
            if ("--gen-secret".equals(arg)) {
                out.println(generateSecret());
                return new Result(false, new String[0], null);
            }
        }

        List<String> filtered = new ArrayList<>();
        String cliDataDir = null;
        String cliConfigFile = null;
        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            if (arg.startsWith("--data-dir=")) {
                cliDataDir = arg.substring("--data-dir=".length());
            } else if ("--data-dir".equals(arg) && i + 1 < args.length) {
                cliDataDir = args[++i];
            } else if (arg.startsWith("--config=")) {
                cliConfigFile = arg.substring("--config=".length());
            } else if ("--config".equals(arg) && i + 1 < args.length) {
                cliConfigFile = args[++i];
            } else {
                filtered.add(arg);
            }
        }

        Path homeDir = resolveHomeDir(env);
        Path configDir = homeDir.resolve("config").toAbsolutePath().normalize();
        Path envFile = (cliConfigFile != null && !cliConfigFile.isBlank())
                ? Path.of(cliConfigFile).toAbsolutePath().normalize()
                : configDir.resolve("restfs.env");

        Map<String, String> fileValues = loadEnvFile(envFile);
        for (Map.Entry<String, String> entry : fileValues.entrySet()) {
            setDefaultProperty(entry.getKey(), entry.getValue(), env);
        }

        String dataDirSetting = firstNonBlank(cliDataDir, resolve("RESTFS_DATA_DIR", env, fileValues));
        Path dataDir = (dataDirSetting != null)
                ? Path.of(dataDirSetting).toAbsolutePath().normalize()
                : homeDir.resolve("data").toAbsolutePath().normalize();

        Path objectsDir = resolvePath("RESTFS_ROOT", dataDir.resolve("objects"), env, fileValues);
        Path stateDir = dataDir.resolve("state");
        Path tmpDir = dataDir.resolve("tmp");
        Path sqlitePath = resolvePath("RESTFS_SQLITE_PATH", stateDir.resolve("restfs.db"), env, fileValues);
        Path logDir = resolvePath("RESTFS_LOG_DIRECTORY", stateDir.resolve("logs"), env, fileValues);

        ensureDirectory(objectsDir);
        ensureDirectory(tmpDir);
        String stagingDir = resolve("RESTFS_STAGING_DIRECTORY", env, fileValues);
        if (stagingDir != null) {
            ensureDirectory(Path.of(stagingDir).toAbsolutePath().normalize());
        }
        if ("true".equalsIgnoreCase(resolve("RESTFS_LOG_FILE_ENABLED", env, fileValues))) {
            ensureDirectory(logDir);
        }

        setDefaultProperty("RESTFS_ROOT", objectsDir.toString(), env);
        setDefaultProperty("RESTFS_SQLITE_PATH", sqlitePath.toString(), env);
        setDefaultProperty("RESTFS_LOG_DIRECTORY", logDir.toString(), env);
        setDefaultProperty("RESTFS_CONSOLE_SECURE_COOKIE", "false", env);
        System.setProperty("java.io.tmpdir", tmpDir.toString());

        String additionalLocation = configDir.toUri().toString();
        if (!additionalLocation.endsWith("/")) {
            additionalLocation += "/";
        }
        setDefaultProperty("spring.config.additional-location", "optional:" + additionalLocation, env);

        String dbType = resolveDbType(env, fileValues);
        setDefaultProperty("RESTFS_DB_TYPE", dbType, env);
        setDefaultProperty("restfs.db.type", dbType, env);

        Path tokenFile = null;
        if ("sqlite".equals(dbType)) {
            tokenFile = configureSqlite(stateDir, sqlitePath, env, fileValues);
        } else if ("mysql".equals(dbType)) {
            configureMysql(env, fileValues);
        } else {
            throw new IllegalStateException("RESTFS_DB_TYPE must be sqlite or mysql, got: " + dbType);
        }

        setDefaultProperty("server.port", resolve("SERVER_PORT", env, fileValues), env);
        return new Result(true, filtered.toArray(String[]::new), new Summary(homeDir, tokenFile));
    }

    private static Path configureSqlite(
            Path stateDir,
            Path sqlitePath,
            Map<String, String> env,
            Map<String, String> fileValues
    ) {
        ensureDirectory(stateDir);
        if (sqlitePath.getParent() != null) {
            ensureDirectory(sqlitePath.getParent());
        }

        String masterKey = resolve("RESTFS_MASTER_KEY", env, fileValues);
        if (masterKey == null) {
            Path masterKeyFile = stateDir.resolve("master-key");
            if (isNonEmptyFile(sqlitePath) && !isNonEmptyFile(masterKeyFile)) {
                throw new IllegalStateException(
                        "Existing SQLite database found at " + sqlitePath
                                + " without master key. Restore RESTFS_MASTER_KEY or " + masterKeyFile + "."
                );
            }
            masterKey = provisionSecret(masterKeyFile);
            setDefaultProperty("RESTFS_MASTER_KEY", masterKey, env);
        }

        String adminToken = resolve("RESTFS_ADMIN_TOKEN", env, fileValues);
        if (adminToken == null) {
            Path adminTokenFile = stateDir.resolve("admin-token");
            adminToken = provisionSecret(adminTokenFile);
            setDefaultProperty("RESTFS_ADMIN_TOKEN", adminToken, env);
            return adminTokenFile;
        }
        return null;
    }

    private static void configureMysql(Map<String, String> env, Map<String, String> fileValues) {
        requireSetting("DB_HOST", env, fileValues);
        requireSetting("DB_PASSWORD", env, fileValues);
        requireSetting("RESTFS_MASTER_KEY", env, fileValues);
        requireSetting("RESTFS_ADMIN_TOKEN", env, fileValues);

        String initMode = resolve("RESTFS_SQL_INIT_MODE", env, fileValues);
        if (initMode != null) {
            if (!"never".equals(initMode) && !"always".equals(initMode)) {
                throw new IllegalStateException("RESTFS_SQL_INIT_MODE must be never or always, got: " + initMode);
            }
            setDefaultProperty("spring.sql.init.mode", initMode, env);
        }
    }

    private static String resolveDbType(Map<String, String> env, Map<String, String> fileValues) {
        String explicit = firstNonBlank(
                resolve("RESTFS_DB_TYPE", env, fileValues),
                resolve("restfs.db.type", env, fileValues)
        );
        if (explicit != null) {
            return explicit.trim().toLowerCase();
        }
        String dbHost = resolve("DB_HOST", env, fileValues);
        String dbPassword = resolve("DB_PASSWORD", env, fileValues);
        if (dbHost != null && dbPassword != null) {
            return "mysql";
        }
        if (dbHost != null || dbPassword != null) {
            throw new IllegalStateException(
                    "Incomplete MySQL configuration. Set both DB_HOST and DB_PASSWORD, or set RESTFS_DB_TYPE=sqlite."
            );
        }
        return "sqlite";
    }

    static String generateSecret() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    static String provisionSecret(Path secretFile) {
        try {
            if (!Files.exists(secretFile)) {
                String generated = generateSecret();
                try {
                    Files.writeString(
                            secretFile,
                            generated + "\n",
                            StandardCharsets.UTF_8,
                            StandardOpenOption.CREATE_NEW,
                            StandardOpenOption.WRITE
                    );
                    applyOwnerOnlyPermissions(secretFile);
                } catch (FileAlreadyExistsException ignored) {
                    // 并发启动时另一个进程已创建，直接读取校验。
                }
            }
            String value = Files.readString(secretFile, StandardCharsets.UTF_8).trim();
            if (!SECRET_PATTERN.matcher(value).matches()) {
                throw new IllegalStateException(
                        "Invalid secret file " + secretFile + ". Expected a 43-character Base64URL value."
                );
            }
            return value;
        } catch (IOException e) {
            throw new IllegalStateException("Failed to initialize secret file " + secretFile + ": " + e.getMessage(), e);
        }
    }

    static Map<String, String> loadEnvFile(Path envFile) {
        Map<String, String> values = new LinkedHashMap<>();
        if (!Files.isRegularFile(envFile)) {
            return values;
        }
        try {
            for (String rawLine : Files.readAllLines(envFile, StandardCharsets.UTF_8)) {
                String line = rawLine.trim();
                if (line.isEmpty() || line.startsWith("#")) {
                    continue;
                }
                if (line.startsWith("export ")) {
                    line = line.substring("export ".length()).trim();
                }
                int eq = line.indexOf('=');
                if (eq <= 0) {
                    continue;
                }
                String key = line.substring(0, eq).trim();
                String value = line.substring(eq + 1).trim();
                if (value.length() >= 2
                        && ((value.startsWith("\"") && value.endsWith("\""))
                        || (value.startsWith("'") && value.endsWith("'")))) {
                    value = value.substring(1, value.length() - 1);
                }
                if (!key.isEmpty() && !value.isEmpty()) {
                    values.put(key, value);
                }
            }
        } catch (IOException e) {
            throw new IllegalStateException("Failed to read config file " + envFile + ": " + e.getMessage(), e);
        }
        return values;
    }

    private static Path resolveHomeDir(Map<String, String> env) {
        String home = firstNonBlank(System.getProperty(HOME_PROP), env.get("RESTFS_HOME"), System.getProperty("user.dir"));
        return Path.of(home).toAbsolutePath().normalize();
    }

    private static Path resolvePath(String key, Path fallback, Map<String, String> env, Map<String, String> fileValues) {
        String configured = resolve(key, env, fileValues);
        return (configured != null)
                ? Path.of(configured).toAbsolutePath().normalize()
                : fallback.toAbsolutePath().normalize();
    }

    private static String resolve(String key, Map<String, String> env, Map<String, String> fileValues) {
        return firstNonBlank(System.getProperty(key), env.get(key), fileValues.get(key));
    }

    private static void setDefaultProperty(String key, String value, Map<String, String> env) {
        if (value == null || value.isBlank()) {
            return;
        }
        if (isBlank(System.getProperty(key)) && isBlank(env.get(key))) {
            System.setProperty(key, value);
        }
    }

    private static void requireSetting(String key, Map<String, String> env, Map<String, String> fileValues) {
        if (resolve(key, env, fileValues) == null) {
            throw new IllegalStateException(
                    "Missing required MySQL setting: " + key
                            + ". Configure it in config/restfs.env or environment variables (use --gen-secret to generate keys)."
            );
        }
    }

    private static void ensureDirectory(Path dir) {
        try {
            Files.createDirectories(dir);
            if (!Files.isWritable(dir)) {
                throw new IllegalStateException("RestFS needs write access to " + dir);
            }
        } catch (IOException e) {
            throw new IllegalStateException("Failed to create directory " + dir + ": " + e.getMessage(), e);
        }
    }

    private static boolean isNonEmptyFile(Path path) {
        try {
            return Files.isRegularFile(path) && Files.size(path) > 0;
        } catch (IOException e) {
            return false;
        }
    }

    private static void applyOwnerOnlyPermissions(Path path) {
        try {
            Files.setPosixFilePermissions(path, OWNER_READ_WRITE);
        } catch (UnsupportedOperationException | IOException ignored) {
            // Windows 文件系统不支持 POSIX 权限，安全跳过。
        }
    }

    private static String firstNonBlank(String... values) {
        for (String value : values) {
            if (!isBlank(value)) {
                return value.trim();
            }
        }
        return null;
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
