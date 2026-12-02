package com.shop.mediaservice.outbox;

import com.shop.mediaservice.support.AbstractMediaIntegrationTest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.assertj.core.api.Assertions.assertThat;

class MediaOutboxAggregateIndexIT extends AbstractMediaIntegrationTest {

    @Autowired
    JdbcTemplate jdbc;

    @Test
    @DisplayName("outbox_events carries an (aggregate_id, status) index for the claim lookup")
    void outboxEventsHasAggregateStatusIndex() {
        Integer found = jdbc.queryForObject(
            "SELECT count(*) FROM pg_indexes WHERE tablename = 'outbox_events' "
                + "AND indexname = 'idx_outbox_aggregate_status'",
            Integer.class);

        assertThat(found).isEqualTo(1);
    }
}
