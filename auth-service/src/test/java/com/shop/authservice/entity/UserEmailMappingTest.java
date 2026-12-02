package com.shop.authservice.entity;

import org.hibernate.annotations.NaturalId;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class UserEmailMappingTest {

    @Test
    void emailIsAMutablePlainUniqueColumnNotAnImmutableNaturalId() throws NoSuchFieldException {
        assertThat(User.class.getDeclaredField("email").isAnnotationPresent(NaturalId.class)).isFalse();
    }
}
