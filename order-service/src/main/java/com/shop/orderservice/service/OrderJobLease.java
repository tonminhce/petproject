package com.shop.orderservice.service;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

@Component
@RequiredArgsConstructor
public class OrderJobLease {

    private static final String ACQUIRE_LEASE_SQL =
        "UPDATE order_job_lease SET holder = ?, locked_until = ? WHERE name = ? AND locked_until < ?";
    private static final String RELEASE_LEASE_SQL =
        "UPDATE order_job_lease SET locked_until = ? WHERE name = ? AND holder = ?";

    private final JdbcTemplate jdbcTemplate;
    private final String replicaId = UUID.randomUUID().toString();

    public boolean tryAcquire(String name, Duration ttl) {
        Instant now = Instant.now();
        return jdbcTemplate.update(ACQUIRE_LEASE_SQL, replicaId, Timestamp.from(now.plus(ttl)),
            name, Timestamp.from(now)) == 1;
    }

    public void release(String name) {
        jdbcTemplate.update(RELEASE_LEASE_SQL, Timestamp.from(Instant.EPOCH), name, replicaId);
    }
}
