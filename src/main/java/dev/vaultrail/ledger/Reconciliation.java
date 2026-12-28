package dev.vaultrail.ledger;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Recomputes every balance from the ledger and compares. The triggers in V2 should make a mismatch
 * impossible; this checks that they did, without relying on them.
 */
@Component
public class Reconciliation {
    private static final Logger log = LoggerFactory.getLogger(Reconciliation.class);
    private static final int MAX_SAMPLES = 100;

    private static final String MISMATCHES =
            """
            WITH entry_sums AS (SELECT wallet_id, sum(amount_minor) AS total FROM ledger_entries GROUP BY wallet_id),
                 open_holds AS (SELECT payer_wallet_id AS wallet_id, sum(authorized_minor) AS total
                                  FROM payments WHERE status = 'AUTHORIZED' GROUP BY payer_wallet_id)
            SELECT w.id, w.balance_minor, coalesce(e.total, 0) AS entries_sum,
                   w.held_minor, coalesce(h.total, 0) AS open_holds, count(*) OVER () AS mismatches
              FROM wallets w
              LEFT JOIN entry_sums e ON e.wallet_id = w.id
              LEFT JOIN open_holds h ON h.wallet_id = w.id
             WHERE w.balance_minor <> coalesce(e.total, 0) OR w.held_minor <> coalesce(h.total, 0)
             ORDER BY w.id LIMIT\s"""
                    + MAX_SAMPLES;

    private final JdbcClient jdbc;
    private final TransactionTemplate snapshot;
    private final Clock clock;
    private volatile double mismatched = Double.NaN;
    private volatile double imbalance = Double.NaN;

    Reconciliation(JdbcClient jdbc, PlatformTransactionManager manager, Clock clock, MeterRegistry meters) {
        this.jdbc = jdbc;
        this.clock = clock;
        // One snapshot for all the queries below, so transfers that commit in between do not look
        // like errors. It takes no locks and blocks nobody.
        this.snapshot = new TransactionTemplate(manager);
        this.snapshot.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        this.snapshot.setReadOnly(true);
        // NaN until the first run: "not checked yet" must not look like "checked and clean".
        Gauge.builder("vaultrail.reconciliation.mismatched.wallets", this, r -> r.mismatched)
                .register(meters);
        Gauge.builder("vaultrail.reconciliation.imbalance.minor", this, r -> r.imbalance)
                .register(meters);
    }

    @Scheduled(fixedDelayString = "${vaultrail.jobs.reconcile-every}")
    public ReconciliationReport run() {
        ReconciliationReport report = snapshot.execute(status -> check());
        mismatched = report.mismatchedWallets();
        imbalance = report.imbalanceByCurrency().values().stream()
                .mapToLong(Math::abs)
                .sum();
        if (!report.clean()) {
            log.error("ledger does not reconcile: {}", report);
        }
        return report;
    }

    private ReconciliationReport check() {
        Map<String, Long> sums = new TreeMap<>();
        jdbc.sql("SELECT currency, sum(amount_minor) FROM ledger_entries GROUP BY currency")
                .query(rs -> {
                    sums.put(rs.getString(1), rs.getLong(2));
                });
        long[] mismatches = {0};
        List<ReconciliationReport.Mismatch> samples = jdbc.sql(MISMATCHES)
                .query((rs, n) -> {
                    mismatches[0] = rs.getLong("mismatches");
                    return new ReconciliationReport.Mismatch(
                            rs.getObject("id", UUID.class),
                            rs.getLong("balance_minor"),
                            rs.getLong("entries_sum"),
                            rs.getLong("held_minor"),
                            rs.getLong("open_holds"));
                })
                .list();
        boolean clean = mismatches[0] == 0 && sums.values().stream().allMatch(s -> s == 0);
        return new ReconciliationReport(
                clock.instant(), clean, count("wallets"), count("ledger_entries"), sums, mismatches[0], samples);
    }

    private long count(String table) {
        return jdbc.sql("SELECT count(*) FROM " + table).query(Long.class).single();
    }
}
