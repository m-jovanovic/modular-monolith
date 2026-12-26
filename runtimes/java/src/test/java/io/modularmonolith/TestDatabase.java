package io.modularmonolith;

import io.modularmonolith.common.AppEnvironmentConfig;
import java.net.URI;
import java.util.HashMap;
import java.util.Map;

/** Bind the test target before Spring creates the connection pool or runs migrations. */
public final class TestDatabase {
    private TestDatabase() {
    }

    public static AppEnvironmentConfig config(Map<String, String> env) {
        String url = env.getOrDefault("APP_TEST_DATABASE_URL", "").strip();
        if (!isExplicitPostgresUrl(url)) {
            throw new IllegalStateException("APP_TEST_DATABASE_URL must name a PostgreSQL host and test database.");
        }
        String appUrl = env.getOrDefault("DATABASE_URL", "").strip();
        if (!appUrl.isEmpty() && !appUrl.equals(url)) {
            throw new IllegalStateException("DATABASE_URL conflicts with APP_TEST_DATABASE_URL. Unset DATABASE_URL for tests.");
        }
        Map<String, String> testEnv = new HashMap<>(env);
        testEnv.remove("DATABASE_URL");
        testEnv.remove("SPRING_DATASOURCE_URL");
        return new AppEnvironmentConfig(testEnv);
    }

    // The application's parser supplies localhost and a default database for incomplete settings.
    private static boolean isExplicitPostgresUrl(String url) {
        if (!url.startsWith("postgres://") && !url.startsWith("postgresql://") && !url.startsWith("jdbc:postgresql://")) {
            return false;
        }
        try {
            URI target = URI.create(url.startsWith("jdbc:") ? url.substring(5) : url);
            // URI.getHost() rejects Docker names such as test_db.
            String authority = target.getRawAuthority();
            if (authority == null || target.getPath().length() < 2) {
                return false;
            }
            String address = authority.substring(authority.lastIndexOf('@') + 1);
            return !address.isEmpty() && !address.startsWith(":");
        } catch (IllegalArgumentException invalidUrl) {
            return false;
        }
    }
}
