package DBConnection;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

/**
 * Loads MongoDB settings from a `.env` file (no external dependency).
 *
 * Priority:
 *   1. Real environment variables MONGODB_URI / MONGO_DB_NAME
 *   2. A `.env` file in the working directory or any parent folder
 *      (the project ships one at the LibraryManagement repo root:
 *       MONGODB_URI=mongodb://localhost:27017)
 *   3. Defaults: mongodb://localhost:27017, database from the URI path or "library_db"
 */
public class DbConfig {
    private final String mongoUri;
    private final String dbName;

    public DbConfig() {
        Map<String, String> env = new HashMap<>(loadDotEnv());
        env.putAll(System.getenv()); // real env vars win over .env file

        String uri = firstNonBlank(env.get("MONGODB_URI"), env.get("MONGODB_URL"),
                "mongodb://localhost:27017");
        String db = firstNonBlank(env.get("MONGO_DB_NAME"), dbFromUri(uri), "library_db");
        this.mongoUri = uri;
        this.dbName = db;
    }

    public String getMongoUri() {
        return mongoUri;
    }

    public String getDbName() {
        return dbName;
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.trim().isEmpty()) {
                return v.trim();
            }
        }
        return null;
    }

    private static String dbFromUri(String uri) {
        try {
            String path = URI.create(uri).getPath();
            if (path != null && path.length() > 1) {
                return path.substring(1);
            }
        } catch (Exception ignored) {
            // fall through to default
        }
        return null;
    }

    /** Searches user.dir and up to 5 parent folders for a .env file. */
    private static Map<String, String> loadDotEnv() {
        Map<String, String> values = new HashMap<>();
        Path dir = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        for (int depth = 0; depth < 6 && dir != null; depth++) {
            Path envFile = dir.resolve(".env");
            if (Files.isRegularFile(envFile)) {
                try {
                    for (String line : Files.readAllLines(envFile)) {
                        String trimmed = line.trim();
                        if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                            continue;
                        }
                        int eq = trimmed.indexOf('=');
                        if (eq <= 0) {
                            continue;
                        }
                        String key = trimmed.substring(0, eq).trim();
                        String value = trimmed.substring(eq + 1).trim();
                        if (value.length() >= 2
                                && ((value.startsWith("\"") && value.endsWith("\""))
                                || (value.startsWith("'") && value.endsWith("'")))) {
                            value = value.substring(1, value.length() - 1);
                        }
                        values.put(key, value);
                    }
                    return values; // nearest .env wins
                } catch (IOException e) {
                    System.out.println("Could not read .env file: " + e.getMessage());
                }
                break;
            }
            dir = dir.getParent();
        }
        return values;
    }
}
