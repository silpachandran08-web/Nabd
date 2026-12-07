package com.nabd.hms.shared;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * OPS-069: the nightly upkeep of a partitioned high-churn table (outbox_events, sessions, login_attempts, whatsapp_messages),
 * through the V5450 SECURITY DEFINER functions. Module API of shared, called by the module that owns the table. The functions
 * decide what may go: a partition is dropped only when it is wholly past retention and holds nothing that must stay
 * (undelivered outbox rows, live sessions, messages under a legal hold). One partition per call, each call its own statement.
 */
public final class PartitionMaintenance {

    private static final Logger log = LoggerFactory.getLogger(PartitionMaintenance.class);
    private static final int MAX_DROPS = 500;

    private PartitionMaintenance() {
    }

    /** Creates the periods ahead, drops expired partitions older than keep (an interval, e.g. "90 days"), returns how many were dropped. */
    public static int run(JdbcTemplate jdbc, String table, String keep) {
        jdbc.queryForObject("SELECT partition_ensure(?)", Integer.class, table);
        int dropped = 0;
        for (int i = 0; i < MAX_DROPS; i++) {
            String part = jdbc.queryForObject("SELECT partition_drop_expired(?, ?::interval)", String.class, table, keep);
            if (part == null) {
                break;
            }
            dropped++;
            log.info("partition {} of {} dropped (older than {})", part, table, keep);
        }
        Long stray = jdbc.queryForObject("SELECT partition_default_rows(?)", Long.class, table);
        if (stray != null && stray > 0) {
            log.warn("{} rows of {} sit in its default partition: a period was not created in time", stray, table);
        }
        return dropped;
    }
}
