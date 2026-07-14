import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

/**
 * Runs against only the sqlite-jdbc JAR extracted from the packaged plugin ZIP.
 *
 * <p>Usage: {@code java --class-path sqlite-jdbc.jar PackagedSqliteSmoke.java
 * sqlite-jdbc.jar expected-os expected-arch runner-os runner-arch}
 */
public final class PackagedSqliteSmoke {
    private static final Map<String, String> REQUIRED_NATIVES = requiredNatives();

    private PackagedSqliteSmoke() {}

    public static void main(String[] args) throws Exception {
        if (args.length != 5) {
            throw new IllegalArgumentException(
                "Expected: <jdbc-jar> <expected-os> <expected-arch> <runner-os> <runner-arch>"
            );
        }

        Path jdbcJar = Path.of(args[0]).toRealPath();
        require(Files.isRegularFile(jdbcJar), "SQLite JDBC JAR does not exist: " + jdbcJar);
        assertOnlyClasspathEntry(jdbcJar);
        assertRuntime(args[1], args[2], args[3], args[4]);
        assertNativeEntries(jdbcJar);

        Class<?> driverClass = Class.forName("org.sqlite.JDBC");
        URI codeSource = driverClass.getProtectionDomain().getCodeSource().getLocation().toURI();
        Path loadedFrom = Path.of(codeSource).toRealPath();
        require(
            loadedFrom.equals(jdbcJar),
            "org.sqlite.JDBC came from " + loadedFrom + " instead of packaged JAR " + jdbcJar
        );

        Path database = Files.createTempFile("focusaide-packaged-sqlite-", ".db");
        Files.delete(database);
        try {
            exerciseDatabase(database);
        } finally {
            deleteAndAssertMissing(Path.of(database + "-wal"));
            deleteAndAssertMissing(Path.of(database + "-shm"));
            deleteAndAssertMissing(database);
        }

        System.out.printf(
            "Packaged SQLite smoke passed (%s/%s, %s)%n",
            canonicalOs(System.getProperty("os.name")),
            canonicalArch(System.getProperty("os.arch")),
            jdbcJar.getFileName()
        );
    }

    private static void assertOnlyClasspathEntry(Path jdbcJar) throws Exception {
        String[] entries = System.getProperty("java.class.path").split(
            java.util.regex.Pattern.quote(System.getProperty("path.separator"))
        );
        require(entries.length == 1, "Smoke classpath must contain only sqlite-jdbc; got " + entries.length + " entries");
        Path classpathEntry = Path.of(entries[0]).toRealPath();
        require(
            classpathEntry.equals(jdbcJar),
            "Smoke classpath contains " + classpathEntry + " instead of packaged JAR " + jdbcJar
        );
    }

    private static void assertRuntime(
        String expectedOs,
        String expectedArch,
        String runnerOs,
        String runnerArch
    ) {
        String canonicalExpectedOs = canonicalOs(expectedOs);
        String canonicalExpectedArch = canonicalArch(expectedArch);
        require(
            canonicalOs(runnerOs).equals(canonicalExpectedOs),
            "GitHub runner OS " + runnerOs + " does not match expected " + expectedOs
        );
        require(
            canonicalOs(System.getProperty("os.name")).equals(canonicalExpectedOs),
            "JVM OS " + System.getProperty("os.name") + " does not match expected " + expectedOs
        );
        require(
            canonicalArch(runnerArch).equals(canonicalExpectedArch),
            "GitHub runner architecture " + runnerArch + " does not match expected " + expectedArch
        );
        require(
            canonicalArch(System.getProperty("os.arch")).equals(canonicalExpectedArch),
            "JVM architecture " + System.getProperty("os.arch") + " does not match expected " + expectedArch
        );
    }

    private static void assertNativeEntries(Path jdbcJar) throws Exception {
        try (JarFile jar = new JarFile(jdbcJar.toFile())) {
            for (Map.Entry<String, String> required : REQUIRED_NATIVES.entrySet()) {
                JarEntry entry = jar.getJarEntry(required.getValue());
                require(entry != null, "Missing " + required.getKey() + " native: " + required.getValue());
                require(entry.getSize() > 0, "Empty " + required.getKey() + " native: " + required.getValue());
            }
        }
    }

    private static void exerciseDatabase(Path database) throws Exception {
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + database.toAbsolutePath())) {
            try (Statement statement = connection.createStatement()) {
                try (ResultSet result = statement.executeQuery("PRAGMA journal_mode=WAL")) {
                    require(result.next(), "PRAGMA journal_mode returned no row");
                    require("wal".equalsIgnoreCase(result.getString(1)), "SQLite did not enable WAL mode");
                }
                statement.execute(
                    "CREATE TABLE smoke_entries (id INTEGER PRIMARY KEY, value TEXT NOT NULL)"
                );
            }

            assertSchema(connection);
            connection.setAutoCommit(false);
            try (Statement statement = connection.createStatement()) {
                statement.executeUpdate("INSERT INTO smoke_entries VALUES (1, 'committed')");
            }
            connection.commit();

            try (Statement statement = connection.createStatement()) {
                statement.executeUpdate("INSERT INTO smoke_entries VALUES (2, 'rolled back')");
            }
            connection.rollback();

            try (Statement statement = connection.createStatement();
                 ResultSet result = statement.executeQuery("SELECT id, value FROM smoke_entries ORDER BY id")) {
                require(result.next(), "Committed row is missing");
                require(result.getInt("id") == 1, "Unexpected committed row id");
                require("committed".equals(result.getString("value")), "Unexpected committed row value");
                require(!result.next(), "Rolled-back row is still present");
            }
        }
    }

    private static void assertSchema(Connection connection) throws Exception {
        int columns = 0;
        try (Statement statement = connection.createStatement();
             ResultSet result = statement.executeQuery("PRAGMA table_info(smoke_entries)")) {
            while (result.next()) {
                columns++;
                if ("id".equals(result.getString("name"))) {
                    require("INTEGER".equals(result.getString("type")), "id must be INTEGER");
                    require(result.getInt("pk") == 1, "id must be the primary key");
                } else if ("value".equals(result.getString("name"))) {
                    require("TEXT".equals(result.getString("type")), "value must be TEXT");
                    require(result.getInt("notnull") == 1, "value must be NOT NULL");
                } else {
                    throw new IllegalStateException("Unexpected schema column: " + result.getString("name"));
                }
            }
        }
        require(columns == 2, "Expected two schema columns, got " + columns);
    }

    private static Map<String, String> requiredNatives() {
        Map<String, String> entries = new LinkedHashMap<>();
        entries.put("Linux x86_64", "org/sqlite/native/Linux/x86_64/libsqlitejdbc.so");
        entries.put("Windows x86_64", "org/sqlite/native/Windows/x86_64/sqlitejdbc.dll");
        entries.put("macOS ARM64", "org/sqlite/native/Mac/aarch64/libsqlitejdbc.dylib");
        entries.put("macOS x86_64", "org/sqlite/native/Mac/x86_64/libsqlitejdbc.dylib");
        return entries;
    }

    private static String canonicalOs(String value) {
        String normalized = value.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "");
        if (normalized.contains("windows")) return "windows";
        if (normalized.contains("mac") || normalized.contains("darwin")) return "macos";
        if (normalized.contains("linux")) return "linux";
        throw new IllegalArgumentException("Unsupported operating system: " + value);
    }

    private static String canonicalArch(String value) {
        String normalized = value.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "");
        if (normalized.equals("x64") || normalized.equals("x8664") || normalized.equals("amd64")) {
            return "x86_64";
        }
        if (normalized.equals("arm64") || normalized.equals("aarch64")) return "aarch64";
        throw new IllegalArgumentException("Unsupported CPU architecture: " + value);
    }

    private static void deleteAndAssertMissing(Path path) throws Exception {
        Files.deleteIfExists(path);
        require(Files.notExists(path), "SQLite file remained after close: " + path);
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new IllegalStateException(message);
    }
}
