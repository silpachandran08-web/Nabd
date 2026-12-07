package com.nabd.hms.consent.internal;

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
import org.springframework.transaction.support.TransactionTemplate;

import java.util.UUID;
import java.util.function.Supplier;

/**
 * IDC-040: the consent plane's own connection pool, as nabd_exchange (SELECT and the transition functions only). Like IdentityDb it is
 * deliberately NOT a DataSource bean (that would switch Boot's tenant DataSource off) and only consent.internal holds one. Every
 * transaction starts by binding app.consent_tenant (its own setting: the tenant plane's GUC is TenantContext's alone) to the caller's facility, which is what the row policy on consent.* reads.
 * OFF until app.consent.db.url is set.
 */
public final class ConsentDb implements AutoCloseable {

    private final HikariDataSource ds;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;

    ConsentDb(HikariDataSource ds) {
        this.ds = ds;
        this.jdbc = new JdbcTemplate(ds);
        this.tx = new TransactionTemplate(new DataSourceTransactionManager(ds)); // its own manager, never the tenant plane's
    }

    /** One consent-plane transaction acting for {@code tenant}: rows of other facilities are invisible inside it. */
    public <T> T inTx(UUID tenant, Supplier<T> work) {
        return tx.execute(status -> {
            jdbc.queryForObject("SELECT set_config('app.consent_tenant', ?, true)", String.class, tenant.toString());
            return work.get();
        });
    }

    public JdbcTemplate jdbc() {
        return jdbc;
    }

    @Override
    public void close() {
        ds.close();
    }

    public static ApiException unavailable() {
        return new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "consent-plane-unavailable", "Consent unavailable", "Consent artefacts are not available for this deployment.");
    }

    @Configuration
    @ConditionalOnProperty("app.consent.db.url")
    static class Config {
        @Bean(destroyMethod = "close")
        ConsentDb consentDb(@Value("${app.consent.db.url}") String url, @Value("${app.consent.db.user:nabd_exchange}") String user,
                            @Value("${app.consent.db.password}") String password, @Value("${app.consent.db.pool-size:5}") int pool) {
            HikariConfig c = new HikariConfig();
            c.setPoolName("consent");
            c.setJdbcUrl(url);
            c.setUsername(user);
            c.setPassword(password);
            c.setMaximumPoolSize(pool);
            c.setConnectionTimeout(3000);
            return new ConsentDb(new HikariDataSource(c));
        }
    }
}
