package com.nabd.hms.shared.persistence;

import com.zaxxer.hikari.HikariDataSource;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.aopalliance.intercept.MethodInterceptor;
import org.aopalliance.intercept.MethodInvocation;
import org.springframework.aop.Advisor;
import org.springframework.aop.Pointcut;
import org.springframework.aop.support.ComposablePointcut;
import org.springframework.aop.support.DefaultPointcutAdvisor;
import org.springframework.aop.support.annotation.AnnotationMatchingPointcut;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.jdbc.autoconfigure.DataSourceProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Role;
import org.springframework.core.Ordered;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.LazyConnectionDataSourceProxy;
import org.springframework.jdbc.datasource.lookup.AbstractRoutingDataSource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import javax.sql.DataSource;
import java.sql.Connection;
import java.time.Clock;
import java.time.Duration;
import java.util.Map;
import java.util.Set;

/**
 * OPS-011: readOnly transactions on a streaming read replica. Active only when app.datasource.replica.url is set; without it
 * this class contributes nothing and Boot's own single Hikari pool is used exactly as before.
 * <p>The DataSource bean is LazyConnectionDataSourceProxy over an AbstractRoutingDataSource: the physical connection is picked
 * at the transaction's first statement, after Spring has marked it readOnly (ReadReplica#useReplica decides). Tenant RLS needs
 * nothing extra: TenantContext binds app.tenant_id with set_config on whichever connection the transaction got.
 * The replica pool is not a bean, so a down replica never turns /actuator/health DOWN; the lag probe sends reads back instead.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty("app.datasource.replica.url")
public class ReadReplicaConfig {

    private static final Set<String> READ_METHODS = Set.of("GET", "HEAD", "OPTIONS", "TRACE");

    @Bean
    ReadReplica readReplica(Environment env, Clock clock, ObjectProvider<MeterRegistry> meters) {
        Binder binder = Binder.get(env);
        HikariDataSource pool = hikari(binder, meters);
        pool.setJdbcUrl(env.getRequiredProperty("app.datasource.replica.url"));
        pool.setUsername(env.getProperty("app.datasource.replica.username", env.getProperty("spring.datasource.username")));
        pool.setPassword(env.getProperty("app.datasource.replica.password", env.getProperty("spring.datasource.password")));
        pool.setMaximumPoolSize(binder.bind("app.datasource.replica.pool-size", Integer.class).orElse(10));
        pool.setMinimumIdle(Math.min(pool.getMinimumIdle(), pool.getMaximumPoolSize()));
        pool.setPoolName("replica");
        pool.setReadOnly(true);
        ReadReplica replica = new ReadReplica(pool, clock,
                binder.bind("app.datasource.replica.read-your-writes", Duration.class).orElse(Duration.ofSeconds(10)));
        meters.ifAvailable(m -> Gauge.builder("pg.replica.lag", replica, ReadReplica::lagSeconds).baseUnit("seconds")
                .description("Replay lag of the read replica; +Inf until the probe succeeds").register(m));
        return replica;
    }

    @Bean
    DataSource dataSource(DataSourceProperties properties, Environment env, ReadReplica replica, ObjectProvider<MeterRegistry> meters) {
        HikariDataSource primary = properties.initializeDataSourceBuilder().type(HikariDataSource.class).build();
        Binder.get(env).bind("spring.datasource.hikari", Bindable.ofInstance(primary));
        meters.ifAvailable(primary::setMetricRegistry);
        Routing routing = new Routing(primary, replica);
        routing.afterPropertiesSet();
        return new RoutingProxy(routing, primary);
    }

    /** Before the transaction interceptor (HIGHEST_PRECEDENCE = outermost), so the pin is set before a new transaction picks its connection. */
    @Bean
    @Role(BeanDefinition.ROLE_INFRASTRUCTURE)
    static Advisor primaryOnlyAdvisor(ObjectProvider<DataSource> dataSource, ObjectProvider<PlatformTransactionManager> txManager) {
        Pointcut onType = new AnnotationMatchingPointcut(PrimaryOnly.class, true);
        Pointcut pointcut = new ComposablePointcut(onType).union(AnnotationMatchingPointcut.forMethodAnnotation(PrimaryOnly.class));
        DefaultPointcutAdvisor advisor = new DefaultPointcutAdvisor(pointcut,
                (MethodInterceptor) inv -> primaryOnly(inv, dataSource.getObject(), txManager.getObject()));
        advisor.setOrder(Ordered.HIGHEST_PRECEDENCE);
        return advisor;
    }

    /** Read-your-writes: any non-read request by a signed-in staff member keeps that member's reads on the primary for the window. */
    @Bean
    WebMvcConfigurer readYourWritesMarker(ReadReplica replica) {
        HandlerInterceptor marker = new HandlerInterceptor() {
            @Override
            public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
                mark(request);
                return true;
            }

            @Override
            public void afterCompletion(HttpServletRequest request, HttpServletResponse response, Object handler, Exception ex) {
                mark(request); // the window starts when the write is done, not when it started
            }

            private void mark(HttpServletRequest request) {
                if (!READ_METHODS.contains(request.getMethod())) {
                    replica.markWrite();
                }
            }
        };
        return new WebMvcConfigurer() {
            @Override
            public void addInterceptors(InterceptorRegistry registry) {
                registry.addInterceptor(marker);
            }
        };
    }

    static Object primaryOnly(MethodInvocation inv, DataSource dataSource, PlatformTransactionManager txManager) throws Throwable {
        boolean nested = ReadReplica.pinned();
        ReadReplica.pin();
        try {
            if (nested || !TransactionSynchronizationManager.isActualTransactionActive()
                    || !TransactionSynchronizationManager.isCurrentTransactionReadOnly()) {
                return inv.proceed(); // a transaction started from here, or the caller's read-write one, is on the primary
            }
            // Already inside a readOnly transaction: its connection is fixed. Pinned first, so a not-yet-fetched one comes from the primary.
            if (!Boolean.TRUE.equals(new JdbcTemplate(dataSource).queryForObject("SELECT pg_is_in_recovery()", Boolean.class))) {
                return inv.proceed();
            }
            // A replica connection only exists for a signed-in staff actor, so TenantTransactionBinder binds the same
            // tenant (from the token) when this new transaction begins.
            TransactionTemplate onPrimary = new TransactionTemplate(txManager);
            onPrimary.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            onPrimary.setReadOnly(true);
            try {
                return onPrimary.execute(status -> {
                    try {
                        return inv.proceed();
                    } catch (RuntimeException | Error e) {
                        throw e;
                    } catch (Throwable t) {
                        throw new CheckedCause(t);
                    }
                });
            } catch (CheckedCause c) {
                throw c.getCause();
            }
        } finally {
            ReadReplica.unpin();
        }
    }

    private static HikariDataSource hikari(Binder binder, ObjectProvider<MeterRegistry> meters) {
        HikariDataSource pool = new HikariDataSource();
        binder.bind("spring.datasource.hikari", Bindable.ofInstance(pool));
        meters.ifAvailable(pool::setMetricRegistry);
        return pool;
    }

    private static final class CheckedCause extends RuntimeException {
        CheckedCause(Throwable cause) {
            super(cause);
        }
    }

    static final class Routing extends AbstractRoutingDataSource {
        private final ReadReplica replica;

        Routing(DataSource primary, ReadReplica replica) {
            this.replica = replica;
            setTargetDataSources(Map.of("primary", primary, "replica", replica.pool()));
            setDefaultTargetDataSource(primary);
            setLenientFallback(false);
        }

        @Override
        protected Object determineCurrentLookupKey() {
            return replica.useReplica() ? "replica" : "primary";
        }
    }

    /** Closes the primary pool on shutdown (ReadReplica closes the replica pool). */
    static final class RoutingProxy extends LazyConnectionDataSourceProxy implements AutoCloseable {
        private final HikariDataSource primary;

        RoutingProxy(Routing routing, HikariDataSource primary) {
            this.primary = primary;
            setTargetDataSource(routing);
            setDefaultAutoCommit(primary.isAutoCommit());
            setDefaultTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED); // the Postgres default; no startup connection needed
            afterPropertiesSet();
        }

        @Override
        public void close() {
            primary.close();
        }
    }
}
