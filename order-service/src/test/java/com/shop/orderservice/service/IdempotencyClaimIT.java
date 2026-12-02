package com.shop.orderservice.service;

import com.shop.common.core.exception.BusinessException;
import com.shop.orderservice.entity.IdempotencyKey;
import com.shop.orderservice.exception.OrderInProgressException;
import com.shop.orderservice.repository.IdempotencyKeyRepository;
import com.shop.orderservice.support.AbstractOrderServiceIT;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class IdempotencyClaimIT extends AbstractOrderServiceIT {

    @Autowired
    IdempotencyKeyRepository repository;

    @Autowired
    IdempotencyService idempotencyService;

    @Test
    @Transactional
    void aLostClaimMustNotRewriteTheRecordOwnedByTheWinningTransaction() {
        String actor = "actor-lost-claim";
        String key = "key-lost-claim";
        String hash = "hash-lost-claim";
        Instant expiry = Instant.now().plusSeconds(3600);

        IdempotencyKey completed = new IdempotencyKey(actor, key, hash, 200, "{\"cached\":true}",
                Instant.now(), expiry);
        repository.saveAndFlush(completed);

        int claimed = repository.insertIfAbsent(actor, key, hash, expiry);

        assertThat(claimed).isZero();
        IdempotencyKey stored = repository.findByActorAndKey(actor, key).orElseThrow();
        assertThat(stored.getResponseStatus()).isEqualTo(200);
        assertThat(stored.getResponseBody()).isEqualTo("{\"cached\":true}");
    }

    @Test
    void concurrentClaimsOnTheSameKeyMustProduceExactlyOneOwner() throws Exception {
        int iterations = 25;
        for (int i = 0; i < iterations; i++) {
            String actor = "actor-race-" + i;
            String key = "key-race-" + i;
            String hash = "hash-race-" + i;
            CyclicBarrier barrier = new CyclicBarrier(2);
            AtomicInteger owners = new AtomicInteger();
            AtomicInteger rejected = new AtomicInteger();
            AtomicReference<String> rejectedCode = new AtomicReference<>();
            Runnable task = () -> {
                try {
                    barrier.await(20, TimeUnit.SECONDS);
                    if (idempotencyService.begin(key, actor, hash).isEmpty()) {
                        owners.incrementAndGet();
                    }
                } catch (BusinessException expected) {
                    rejectedCode.set(expected.getErrorCode());
                    rejected.incrementAndGet();
                } catch (Exception unexpected) {
                    throw new IllegalStateException(unexpected);
                }
            };
            Thread first = new Thread(task, "idempotency-race-a-" + i);
            Thread second = new Thread(task, "idempotency-race-b-" + i);
            first.start();
            second.start();
            first.join(30000);
            second.join(30000);

            assertThat(owners.get())
                .as("callers that own the idempotency key " + key)
                .isEqualTo(1);
            assertThat(owners.get() + rejected.get())
                .as("callers that reached a decision for the idempotency key " + key)
                .isEqualTo(2);
            assertThat(rejectedCode.get())
                .as("the losing caller must see the in-flight conflict for " + key)
                .isEqualTo("ORD-4013");
        }
    }

    @Test
    void inFlightClaimWithinTtlIsRejectedWithOrd4013AndRetryAfter() {
        String actor = "actor-in-flight-" + UUID.randomUUID();
        String key = "key-in-flight";
        String hash = "hash-in-flight";
        assertThat(idempotencyService.begin(key, actor, hash)).isEmpty();

        assertThatThrownBy(() -> idempotencyService.begin(key, actor, hash))
            .isInstanceOfSatisfying(OrderInProgressException.class, ex -> {
                assertThat(ex.getErrorCode()).isEqualTo("ORD-4013");
                assertThat(ex.getRetryAfterSeconds()).isEqualTo(120L);
            });
    }

    @Test
    void inFlightClaimWithDifferentPayloadIsRejectedAsMismatch() {
        String actor = "actor-mismatch-" + UUID.randomUUID();
        String key = "key-mismatch";
        assertThat(idempotencyService.begin(key, actor, "hash-original")).isEmpty();

        assertThatThrownBy(() -> idempotencyService.begin(key, actor, "hash-other"))
            .isInstanceOfSatisfying(BusinessException.class,
                ex -> assertThat(ex.getErrorCode()).isEqualTo("ORD-4010"));
    }

    @Test
    void expiredInFlightClaimIsReclaimedForAnotherPayload() {
        String actor = "actor-reclaim-" + UUID.randomUUID();
        String key = "key-reclaim";
        Instant now = Instant.now();
        repository.saveAndFlush(new IdempotencyKey(actor, key, "hash-crashed", 0, "",
                now.minusSeconds(600), now.minusSeconds(1)));

        assertThat(idempotencyService.begin(key, actor, "hash-retry")).isEmpty();

        IdempotencyKey stored = repository.findByActorAndKey(actor, key).orElseThrow();
        assertThat(stored.getRequestHash()).isEqualTo("hash-retry");
        assertThat(stored.getResponseStatus()).isZero();
        assertThat(stored.getExpiresAt()).isAfter(Instant.now());
    }

    @Test
    void completedRowIsNeverReclaimedEvenPastItsExpiry() {
        String actor = "actor-completed-" + UUID.randomUUID();
        String key = "key-completed";
        Instant now = Instant.now();
        repository.saveAndFlush(new IdempotencyKey(actor, key, "hash-done", 201, "{\"done\":true}",
                now.minusSeconds(600), now.minusSeconds(1)));

        assertThatThrownBy(() -> idempotencyService.begin(key, actor, "hash-other"))
            .isInstanceOfSatisfying(BusinessException.class,
                ex -> assertThat(ex.getErrorCode()).isEqualTo("ORD-4010"));
        IdempotencyKey stored = repository.findByActorAndKey(actor, key).orElseThrow();
        assertThat(stored.getResponseStatus()).isEqualTo(201);
        assertThat(stored.getRequestHash()).isEqualTo("hash-done");
    }
}