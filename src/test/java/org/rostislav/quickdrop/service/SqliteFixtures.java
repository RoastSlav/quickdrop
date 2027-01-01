package org.rostislav.quickdrop.service;

import org.flywaydb.core.Flyway;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;

/** Builds throwaway SQLite database files for the backup and restore tests. */
final class SqliteFixtures {

    private SqliteFixtures() {
    }

    static String url(Path database) {
        return "jdbc:sqlite:" + database.toAbsolutePath();
    }

    static Path database(Path database, String... statements) throws SQLException {
        try (Connection connection = DriverManager.getConnection(url(database));
             Statement statement = connection.createStatement()) {
            for (String sql : statements) {
                statement.execute(sql);
            }
        }
        return database;
    }

    /** A QuickDrop database migrated up to {@code version}, or fully when it is {@code "latest"}. */
    static Path quickDropDatabase(Path database, String version) {
        Flyway.configure().dataSource(url(database), null, null).target(version).load().migrate();
        return database;
    }
}
