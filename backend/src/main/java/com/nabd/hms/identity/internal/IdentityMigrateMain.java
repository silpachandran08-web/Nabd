package com.nabd.hms.identity.internal;

import org.flywaydb.core.Flyway;

/**
 * IDC-032: the identity plane's own migrate job. Flyway runs as nabd_identity_owner against the identity schema and its own history
 * table; the tenant migrator never sees these files (db/identity/migrations, not db/migrations). Env: IDENTITY_MIGRATE_DB_URL,
 * IDENTITY_MIGRATE_DB_USER, IDENTITY_MIGRATE_DB_PASSWORD, IDENTITY_MIGRATE_LOCATIONS (default the image path).
 */
public final class IdentityMigrateMain {

    private IdentityMigrateMain() {
    }

    public static int migrate(String url, String user, String password, String locations) {
        return Flyway.configure().dataSource(url, user, password).schemas("identity").defaultSchema("identity")
                .locations(locations).load().migrate().migrationsExecuted;
    }

    public static void main(String[] args) {
        String locations = System.getenv().getOrDefault("IDENTITY_MIGRATE_LOCATIONS", "filesystem:/app/db/identity/migrations");
        int n = migrate(require("IDENTITY_MIGRATE_DB_URL"), require("IDENTITY_MIGRATE_DB_USER"), require("IDENTITY_MIGRATE_DB_PASSWORD"), locations);
        System.out.println("identity migrations executed: " + n);
    }

    private static String require(String name) {
        String v = System.getenv(name);
        if (v == null || v.isBlank()) {
            throw new IllegalStateException(name + " is not set");
        }
        return v;
    }
}
