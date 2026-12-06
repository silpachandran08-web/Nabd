package com.nabd.hms.exchange.reader;

import com.nabd.hms.common.ApiException;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.UUID;
import java.util.function.Function;

/**
 * IDC-044: the record adapter's own connection pool, as nabd_exchange_reader (SELECT on the clinical tables, nothing else). Like ConsentDb it is
 * deliberately NOT a DataSource bean (that would switch Boot's tenant DataSource off). Every transaction is read-only and starts by binding
 * app.tenant_id to the ONE providing facility; app.accessible_tenant_ids and app.visible_tenant_ids are never written, so row security confines
 * the whole transaction to that tenant. This file is the only writer of the tenant setting outside the tenancy core (TenancyRulesTest allows it by name).
 * OFF until app.exchange.reader.url is set.
 */
public final class ExchangeReaderDb implements AutoCloseable {

    private final HikariDataSource ds;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;

    ExchangeReaderDb(HikariDataSource ds) {
        this.ds = ds;
        this.jdbc = new JdbcTemplate(ds);
        this.tx = new TransactionTemplate(new DataSourceTransactionManager(ds)); // its own manager, never the tenant plane's
        this.tx.setReadOnly(true);
        this.tx.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ); // one snapshot: a bundle is consistent across its tables
    }

    /** One read-only transaction in which only {@code tenant}'s rows are visible. */
    public <T> T inTenant(UUID tenant, Function<JdbcTemplate, T> work) {
        return tx.execute(status -> {
            jdbc.queryForObject("SELECT set_config('app.tenant_id', ?, true)", String.class, tenant.toString());
            return work.apply(jdbc);
        });
    }

    /** For the privilege test: the pool's raw connection source is not exposed; this is the template the adapter itself uses. */
    public JdbcTemplate jdbc() {
        return jdbc;
    }

    @Override
    public void close() {
        ds.close();
    }

    public static ApiException unavailable() {
        return new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "exchange-reader-unavailable", "Records unavailable", "Shared records are not available for this deployment.");
    }

    @Configuration
    @ConditionalOnProperty("app.exchange.reader.url")
    static class Config {
        @Bean(destroyMethod = "close")
        ExchangeReaderDb exchangeReaderDb(@Value("${app.exchange.reader.url}") String url, @Value("${app.exchange.reader.user:nabd_exchange_reader}") String user,
                                          @Value("${app.exchange.reader.password}") String password, @Value("${app.exchange.reader.pool-size:5}") int pool) {
            HikariConfig c = new HikariConfig();
            c.setPoolName("exchange-reader");
            c.setJdbcUrl(url);
            c.setUsername(user);
            c.setPassword(password);
            c.setMaximumPoolSize(pool);
            c.setConnectionTimeout(3000);
            c.setReadOnly(true);
            return new ExchangeReaderDb(new HikariDataSource(c));
        }
    }
}
