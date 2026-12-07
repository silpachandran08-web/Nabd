package com.nabd.hms.identity.internal;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * IDC-032: the identity plane's own connection pool, as nabd_identity. It is deliberately NOT a DataSource bean: a second DataSource bean
 * would switch Boot's tenant DataSource off, and no tenant code may be able to inject it. Only identity.internal holds an IdentityDb.
 * OFF until app.identity.db.url is set (IDC-033 is the first story that reads and writes it).
 */
public final class IdentityDb implements AutoCloseable {

    private final HikariDataSource ds;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;

    IdentityDb(HikariDataSource ds) {
        this.ds = ds;
        this.jdbc = new JdbcTemplate(ds);
        this.tx = new TransactionTemplate(new DataSourceTransactionManager(ds)); // IDC-033: its own manager, never the tenant plane's
    }

    /** IDC-033: one identity-plane transaction (a Person, its account link and its clinic link commit together or not at all). */
    public <T> T inTx(java.util.function.Supplier<T> work) {
        return tx.execute(status -> work.get());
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
