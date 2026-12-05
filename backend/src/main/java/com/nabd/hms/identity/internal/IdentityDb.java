package com.nabd.hms.identity.internal;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * IDC-032: the identity plane's own connection pool, as nabd_identity. It is deliberately NOT a DataSource bean: a second DataSource bean
 * would switch Boot's tenant DataSource off, and no tenant code may be able to inject it. Only identity.internal holds an IdentityDb.
 * OFF until app.identity.db.url is set (no identity table exists yet; the plane's first story switches it on).
 */
public final class IdentityDb implements AutoCloseable {

    private final HikariDataSource ds;
    private final JdbcTemplate jdbc;

    IdentityDb(HikariDataSource ds) {
        this.ds = ds;
        this.jdbc = new JdbcTemplate(ds);
    }

    public JdbcTemplate jdbc() {
        return jdbc;
    }

    @Override
    public void close() {
        ds.close();
    }

    @Configuration
    @ConditionalOnProperty("app.identity.db.url")
    static class Config {
        @Bean(destroyMethod = "close")
        IdentityDb identityDb(@Value("${app.identity.db.url}") String url, @Value("${app.identity.db.user:nabd_identity}") String user,
                              @Value("${app.identity.db.password}") String password, @Value("${app.identity.db.pool-size:5}") int pool) {
            HikariConfig c = new HikariConfig();
            c.setPoolName("identity");
            c.setJdbcUrl(url);
            c.setUsername(user);
            c.setPassword(password);
            c.setMaximumPoolSize(pool);
            c.setConnectionTimeout(3000);
            return new IdentityDb(new HikariDataSource(c));
        }
    }
}
