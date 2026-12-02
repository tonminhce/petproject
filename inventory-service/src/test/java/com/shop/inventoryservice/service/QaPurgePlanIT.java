package com.shop.inventoryservice.service;

import com.shop.inventoryservice.support.AbstractIntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

@Transactional
class QaPurgePlanIT extends AbstractIntegrationTest {

    static final String INDEX_NAME = "idx_reservations_retention_purge";
    static final String INDEX_DDL = "CREATE INDEX " + INDEX_NAME
        + " ON reservations (created_at) WHERE status IN ('EXPIRED', 'RELEASED')";
    static final String RESERVATION_BATCH_PLAN = "EXPLAIN (ANALYZE, BUFFERS) SELECT id FROM reservations "
        + "WHERE status IN (?, ?) AND created_at < ? ORDER BY created_at LIMIT ? FOR UPDATE SKIP LOCKED";
    static final String OUTBOX_BATCH_PLAN = "EXPLAIN (ANALYZE, BUFFERS) SELECT id FROM outbox_events "
        + "WHERE status = 'SENT' AND sent_at < now() - interval '7 days' "
        + "ORDER BY id LIMIT 500 FOR UPDATE SKIP LOCKED";

    @Autowired JdbcTemplate jdbcTemplate;

    @Test
    void purgeBatchUsesRetentionIndex() throws Exception {
        seed();

        jdbcTemplate.execute("DROP INDEX IF EXISTS " + INDEX_NAME);
        String before = reservationPlan();
        jdbcTemplate.execute(INDEX_DDL);
        jdbcTemplate.execute("ANALYZE reservations");
        String after = reservationPlan();

        StringBuilder out = new StringBuilder();
        out.append("== reservations purge batch BEFORE idx_reservations_retention_purge\n").append(before).append('\n');
        out.append("\n== reservations purge batch AFTER idx_reservations_retention_purge\n").append(after).append('\n');
        out.append("\n== outbox SENT purge batch\n");
        List<String> outbox = jdbcTemplate.queryForList(OUTBOX_BATCH_PLAN, String.class);
        outbox.forEach(line -> out.append(line).append('\n'));
        Path target = Path.of("target", "qa-purge-plan.txt");
        Files.createDirectories(target.getParent());
        Files.writeString(target, out.toString(), StandardCharsets.UTF_8);

        assertThat(after).contains(INDEX_NAME).doesNotContain("Seq Scan on reservations");
    }

    private String reservationPlan() {
        Timestamp cutoff = Timestamp.from(Instant.now().minus(Duration.ofDays(30)));
        List<String> lines = jdbcTemplate.query(RESERVATION_BATCH_PLAN,
            (rs, rowNum) -> rs.getString(1), "EXPIRED", "RELEASED", cutoff, 500);
        return String.join("\n", lines);
    }

    private void seed() {
        jdbcTemplate.execute("insert into reservations (id, product_id, quantity, status, created_at, expires_at, version) "
            + "select gen_random_uuid(), gen_random_uuid(), 1, "
            + "case when g % 3 = 0 then 'COMMITTED' when g % 2 = 0 then 'RELEASED' else 'EXPIRED' end, "
            + "now() - interval '40 days', now() - interval '40 days', 0 "
            + "from generate_series(1, 300000) g");
        jdbcTemplate.execute("insert into outbox_events (event_id, aggregate_type, aggregate_id, event_type, topic, payload, status, retry_count, sent_at) "
            + "select gen_random_uuid()::text, 'Inventory', gen_random_uuid(), 'x', 't', '{}', "
            + "case when g % 10 = 0 then 'PENDING' else 'SENT' end, 0, now() - interval '40 days' "
            + "from generate_series(1, 300000) g");
        jdbcTemplate.execute("ANALYZE reservations");
        jdbcTemplate.execute("ANALYZE outbox_events");
    }
}
