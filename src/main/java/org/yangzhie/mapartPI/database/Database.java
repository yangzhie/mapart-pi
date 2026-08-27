package org.yangzhie.mapartPI.database;

import java.io.File;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

import org.bukkit.plugin.java.JavaPlugin;

// Construct once in onEnable, close once in onDisable
public final class Database {
    // Create fields
    private static final int SCHEMA_VERSION = 1;
    private final JavaPlugin plugin;
    private final Connection conn;

    // DB constructor
    public Database(JavaPlugin plugin) throws SQLException {
        this.plugin = plugin;

        // Check for folder
        File dataFolder = plugin.getDataFolder();
        if (!dataFolder.exists() && !dataFolder.mkdirs()) {
            throw new SQLException("Could not create plugin data folder: " + dataFolder);
        }

        try {
            Class.forName("org.sqlite.JDBC");
        } catch (ClassNotFoundException ex) {
            throw new SQLException("SQLite JDBC driver missing from the classpath", ex);
        }

        // Create DB file 
        File dbFile = new File(dataFolder, "mapart.db");
        this.conn = DriverManager.getConnection("jdbc:sqlite:" + dbFile.getAbsolutePath());

        // Apply DB methods
        applyPragmas();
        createSchema();
        applyMigrations();
    }

    public Connection getConnection() {
        return conn;
    }

    // Use pragmas on DB
    private void applyPragmas() throws SQLException {
        try (Statement statement = conn.createStatement()) {
            // Readers and one writer run concurrently
            statement.execute("PRAGMA journal_mode = WAL;");

            // Sync at checkpoints rather than every commit
            statement.execute("PRAGMA synchronous = NORMAL;");

            // Use FKs
            statement.execute("PRAGMA foreign_keys = ON;");
        }
    }

    // Create DB schemas
    private void createSchema() throws SQLException {
        // Turn off autocommits, all transactions are one
        boolean previousAutoCommit = conn.getAutoCommit();
        conn.setAutoCommit(false);

        // Statements/transactions
        try (Statement statement = conn.createStatement()) {
            // DB schema versioning
            statement.executeUpdate(
                """
                CREATE TABLE IF NOT EXISTS schema_version (
                    version INTEGER NOT NULL
                );
                """);

            // Map table
            statement.executeUpdate(
                """
                CREATE TABLE IF NOT EXISTS maps (
                    map_id             INTEGER PRIMARY KEY,

                    world_id           TEXT,
                    world_name         TEXT,
                    dimension          TEXT,
                    center_x           INTEGER,
                    center_z           INTEGER,
                    scale              INTEGER NOT NULL DEFAULT 0,
                    locked             INTEGER NOT NULL DEFAULT 0,

                    creator_uuid       TEXT,
                    created_at         INTEGER,
                    origin             TEXT    NOT NULL,
                    origin_detail      TEXT,
                    parent_map_id      INTEGER REFERENCES maps(map_id),

                    discovered_at      INTEGER NOT NULL,
                    file_mtime         INTEGER,
                    colors_hash        TEXT,
                    last_scanned_at    INTEGER
                );
                """
            );

            // Filtering by creator index
            statement.executeUpdate(
                """
                CREATE INDEX IF NOT EXISTS maps_creator_index ON maps(creator_uuid, created_at);
                """
            );

            // Grid lookups for association index 
            statement.executeUpdate(
                """
                CREATE INDEX IF NOT EXISTS maps_grid_index ON maps(world_id, scale, center_x, center_z);
                """
            );

            // Do not rescan everything
            statement.executeUpdate(
                """
                CREATE INDEX IF NOT EXISTS maps_scanned_index ON maps(last_scanned_at);
                """
            );

            // Hash for the unique map
            statement.executeUpdate(
                """
                CREATE TABLE IF NOT EXISTS map_colors (
                    map_id      INTEGER PRIMARY KEY REFERENCES maps(map_id) ON DELETE CASCADE,
                    colors      BLOB    NOT NULL,
                    captured_at INTEGER NOT NULL
                );
                """
            );

            // Map interactions - 90d limit
            statement.executeUpdate(
                """
                CREATE TABLE IF NOT EXISTS map_interactions (
                    id          INTEGER PRIMARY KEY AUTOINCREMENT,
                    map_id      INTEGER NOT NULL REFERENCES maps(map_id),
                    player_uuid TEXT    NOT NULL,
                    action      TEXT    NOT NULL,
                    occurred_at INTEGER NOT NULL,
                    world_id    TEXT,
                    x           REAL,
                    y           REAL,
                    z           REAL
                );
                """
            );

            // 90d limit index
            statement.executeUpdate(
                """
                CREATE INDEX IF NOT EXISTS int_player_time_index ON map_interactions(player_uuid, occurred_at DESC);
                """
            );

            // Player-map interactions index
            statement.executeUpdate(
                """
                CREATE INDEX IF NOT EXISTS int_map_index ON map_interactions(map_id, occurred_at DESC);
                """
            );

            // Name cache
            statement.executeUpdate(
                """
                CREATE TABLE IF NOT EXISTS players (
                    uuid       TEXT PRIMARY KEY,
                    name       TEXT,
                    updated_at INTEGER NOT NULL
                );
                """
            );

            // Commit all transactions
            conn.commit();
        } catch (SQLException ex) {
            // Rollback all transactions
            conn.rollback();
            throw ex;
        } finally {
            // Restore prev. autocommit state
            conn.setAutoCommit(previousAutoCommit);
        }
    }

    // Read DB schema ver.
    private Integer readSchemaVersion() throws SQLException {
        try (Statement statement = conn.createStatement();
            ResultSet rs = statement.executeQuery("SELECT version FROM schema_version LIMIT 1;")) {
            return rs.next() ? rs.getInt("version") : null;
        }
    }

    // Write to DB schema ver.
    private void writeSchemaVersion(int version) throws SQLException {
        try (Statement statement = conn.createStatement()) {
            statement.executeUpdate("DELETE FROM schema_version;");
            statement.executeUpdate("INSERT INTO schema_version(version) VALUES (" + version + ");");
        }
    }

    // Evolve the DB
    private void applyMigrations() throws SQLException {
        // Schema ver.
        Integer current = readSchemaVersion();

        // If no schema ver., insert current ver.
        if (current == null) {
            try (Statement statement = conn.createStatement()) {
                statement.executeUpdate("INSERT INTO schema_version(version) VALUES (" + SCHEMA_VERSION + ");");
            }
            return;
        }

        // Check if schema ver. is correct
        if (current == SCHEMA_VERSION) {
            return;
        }

        // If schema ver. is newer, refuse to start
        if (current > SCHEMA_VERSION) {
            throw new SQLException("Database is schema v" + current + " but this build only understands v" + SCHEMA_VERSION + ". Will not start.");
        }

        // Bump ver.
        // Update for v3
        // if (current < 2) {
        //     try (Statement statement = conn.createStatement()) {
        //         statement.executeUpdate("ALTER TABLE maps ADD COLUMN some_new_field TEXT;");
        //     }
        //     current = 2;
        // }

        // Write new schema ver. to DB
        writeSchemaVersion(SCHEMA_VERSION);
        plugin.getLogger().info("Migrated database schema to v" + SCHEMA_VERSION);
    }

    // Close DB conn
    public void close() {
        try {
            if (conn != null && !conn.isClosed()) {
                // Fold the WAL back into the main file
                try (Statement statement = conn.createStatement()) {
                    statement.execute("PRAGMA wal_checkpoint(TRUNCATE);");
                } catch (SQLException ignored) {}

                // Close conn
                conn.close();
            }
        } catch (SQLException ex) {
            plugin.getLogger().log(java.util.logging.Level.WARNING, "Error closing database", ex);
        }
    }
}