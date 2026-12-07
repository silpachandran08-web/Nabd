package com.nabd.hms.consent.internal;

import org.flywaydb.core.Flyway;

/**
 * IDC-040: the consent plane's own migrate job (as IdentityMigrateMain): Flyway runs as nabd_consent_owner against the consent schema and its
 * own history table; the tenant migrator never sees these files (db/consent/migrations, not db/migrations). Env: CONSENT_MIGRATE_DB_URL,
 * CONSENT_MIGRATE_DB_USER, CONSENT_MIGRATE_DB_PASSWORD, CONSENT_MIGRATE_LOCATIONS (default the image path).
 */
public final class ConsentMigrateMain {

    private ConsentMigrateMain() {
    }

    public static int migrate(String url, String user, String password, String locations) {
        return Flyway.configure().dataSource(url, user, password).schemas("consent").defaultSchema("consent")
                .locations(locations).load().migrate().migrationsExecuted;
    }

    public static void main(String[] args) {
        String locations = System.getenv().getOrDefault("CONSENT_MIGRATE_LOCATIONS", "filesystem:/app/db/consent/migrations");
        int n = migrate(require("CONSENT_MIGRATE_DB_URL"), require("CONSENT_MIGRATE_DB_USER"), require("CONSENT_MIGRATE_DB_PASSWORD"), locations);
        System.out.println("consent migrations executed: " + n);
    }

    private static String require(String name) {
        String v = System.getenv(name);
        if (v == null || v.isBlank()) {
            throw new IllegalStateException(name + " is not set");
        }
        return v;
    }
}
