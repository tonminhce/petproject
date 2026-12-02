package com.shop.orderservice.service;

import com.shop.orderservice.support.AbstractOrderServiceIT;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Duration;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class OrderJobLeaseIT extends AbstractOrderServiceIT {

    @Autowired
    OrderJobLease jobLease;

    @Autowired
    JdbcTemplate jdbcTemplate;

    @Test
    void leaseIsExclusiveAcrossReplicasUntilReleased() {
        String name = "it-lease-" + UUID.randomUUID();
        jdbcTemplate.update(
            "INSERT INTO order_job_lease (name, locked_until) VALUES (?, TIMESTAMPTZ '1970-01-01 00:00:00+00')", name);
        OrderJobLease otherReplica = new OrderJobLease(jdbcTemplate);

        assertThat(jobLease.tryAcquire(name, Duration.ofMinutes(1))).isTrue();
        assertThat(otherReplica.tryAcquire(name, Duration.ofMinutes(1))).isFalse();

        jobLease.release(name);

        assertThat(otherReplica.tryAcquire(name, Duration.ofMinutes(1))).isTrue();
    }
}
