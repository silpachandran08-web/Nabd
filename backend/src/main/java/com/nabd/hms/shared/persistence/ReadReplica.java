package com.nabd.hms.shared.persistence;

import com.zaxxer.hikari.HikariDataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * OPS-011: the routing decision and the state behind it, for one API instance. Only built when app.datasource.replica.url is
 * set (ReadReplicaConfig); without it nothing here exists and every read stays on the primary.
 * <p>A connection goes to the replica only when all hold: a readOnly transaction is active, no {@link PrimaryOnly} call is on
 * the stack, a signed-in staff actor is present (jobs, webhooks and the outbox keep reading the primary), that actor has not
 * sent a write in the last read-your-writes window, and the last measured replica lag is at most {@link #FALLBACK_LAG_SECONDS}.
 */
public class ReadReplica implements AutoCloseable {

    /** Above this lag every read goes back to the primary (and read-replica.rules.yml alerts). */
    public static final double FALLBACK_LAG_SECONDS = 30;
    /** Above this lag a replica-served report carries asOf. */
    public static final double AS_OF_LAG_SECONDS = 5;

    private static final Logger log = LoggerFactory.getLogger(ReadReplica.class);
    private static final ThreadLocal<int[]> PIN_DEPTH = ThreadLocal.withInitial(() -> new int[1]);
    private static final ThreadLocal<Boolean> LAST_ON_REPLICA = new ThreadLocal<>();
    private static final String LAG_SQL = """
            SELECT CASE WHEN NOT pg_is_in_recovery() THEN NULL
                        WHEN pg_last_wal_receive_lsn() = pg_last_wal_replay_lsn() THEN 0
                        ELSE EXTRACT(EPOCH FROM now() - pg_last_xact_replay_timestamp()) END""";

    private final HikariDataSource pool;
    private final JdbcTemplate probe;
    private final Clock clock;
    private final Duration readYourWrites;
    // shortcut: write marks are per API instance (in memory), move them to a shared store (Valkey) before more than one API instance runs with a replica
    private final Map<String, Instant> lastWrite = new ConcurrentHashMap<>();
    // +Infinity until the first probe succeeds, so a replica that never answered is never used
    private volatile double lagSeconds = Double.POSITIVE_INFINITY;

    public ReadReplica(HikariDataSource pool, Clock clock, Duration readYourWrites) {
        this.pool = pool;
        this.probe = new JdbcTemplate(pool);
        this.clock = clock;
        this.readYourWrites = readYourWrites;
    }

    HikariDataSource pool() {
        return pool;
    }

    /** Called once per physical connection the routing DataSource hands out. */
    boolean useReplica() {
        String actor = actor();
        boolean replica = actor != null
                && PIN_DEPTH.get()[0] == 0
                && TransactionSynchronizationManager.isActualTransactionActive()
                && TransactionSynchronizationManager.isCurrentTransactionReadOnly()
                && lagSeconds <= FALLBACK_LAG_SECONDS
                && !wroteRecently(actor);
        LAST_ON_REPLICA.set(replica);
        return replica;
    }

    /** The staff actor's own write: their reads stay on the primary for the read-your-writes window. */
    void markWrite() {
        String actor = actor();
        if (actor == null) {
            return;
        }
        Instant now = clock.instant();
        if (lastWrite.size() > 10_000) {
            lastWrite.values().removeIf(t -> t.plus(readYourWrites).isBefore(now));
        }
        lastWrite.put(actor, now);
    }

    private boolean wroteRecently(String actor) {
        Instant at = lastWrite.get(actor);
        return at != null && clock.instant().isBefore(at.plus(readYourWrites));
    }

    /** The data time of the last read on this thread, when it came from a replica lagging more than AS_OF_LAG_SECONDS; else null. */
    public Instant asOf() {
        double lag = lagSeconds;
        if (!Boolean.TRUE.equals(LAST_ON_REPLICA.get()) || lag <= AS_OF_LAG_SECONDS) {
            return null;
        }
        return clock.instant().minusMillis((long) (lag * 1000)).truncatedTo(ChronoUnit.SECONDS);
    }

    public double lagSeconds() {
        return lagSeconds;
    }

    /** Per instance on purpose (no ShedLock): each API instance routes on its own measurement. */
    @Scheduled(initialDelay = 0, fixedDelayString = "${app.datasource.replica.lag-probe-ms:5000}")
    public void probeLag() {
        try {
            Double lag = probe.queryForObject(LAG_SQL, Double.class);
            lagSeconds = lag == null ? Double.POSITIVE_INFINITY : Math.max(0, lag);
        } catch (RuntimeException e) {
            lagSeconds = Double.POSITIVE_INFINITY;
            log.warn("read replica lag probe failed, reads stay on the primary: {}", e.getClass().getSimpleName()); // log-phi-ok: exception class name
        }
    }

    static boolean pinned() {
        return PIN_DEPTH.get()[0] > 0;
    }

    static void pin() {
        PIN_DEPTH.get()[0]++;
    }

    static void unpin() {
        PIN_DEPTH.get()[0]--;
    }

    private static String actor() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        return auth != null && auth.getPrincipal() instanceof Jwt jwt && jwt.getSubject() != null
                ? jwt.getClaimAsString("tenantId") + ":" + jwt.getSubject() : null;
    }

    @Override
    public void close() {
        pool.close();
    }
}
