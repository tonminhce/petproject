package com.shop.orderservice.repository;

import jakarta.persistence.LockModeType;
import org.junit.jupiter.api.Test;
import org.springframework.data.jpa.repository.Lock;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class OrderReturnRepositoryLockTest {

    @Test
    void findByIdForUpdateTakesAPessimisticWriteLock() throws NoSuchMethodException {
        Lock lock = OrderReturnRepository.class
            .getMethod("findByIdForUpdate", UUID.class)
            .getAnnotation(Lock.class);

        assertThat(lock).isNotNull();
        assertThat(lock.value()).isEqualTo(LockModeType.PESSIMISTIC_WRITE);
    }
}
