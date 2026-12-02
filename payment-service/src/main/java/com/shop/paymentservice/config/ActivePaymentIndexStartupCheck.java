package com.shop.paymentservice.config;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
@Slf4j
public class ActivePaymentIndexStartupCheck implements ApplicationRunner {

    private static final String INDEX_NAME = "uk_payments_one_active_per_order";

    private final JdbcTemplate jdbcTemplate;

    @Override
    public void run(ApplicationArguments args) {
        Long present = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM pg_indexes WHERE indexname = ?", Long.class, INDEX_NAME);
        if (present == null || present == 0L) {
            log.warn("Index {} is missing: an order may hold more than one active payment. "
                    + "Resolve duplicate active payments per order and restart the service.", INDEX_NAME);
        }
    }
}
