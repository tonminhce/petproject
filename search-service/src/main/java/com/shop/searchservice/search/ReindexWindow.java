package com.shop.searchservice.search;

import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

@Component
public class ReindexWindow {

    private final AtomicReference<String> target = new AtomicReference<>();
    private final Map<UUID, Long> deletions = new ConcurrentHashMap<>();

    public void open(String index) {
        deletions.clear();
        target.set(index);
    }

    public void close() {
        target.set(null);
        deletions.clear();
    }

    public Optional<String> target() {
        return Optional.ofNullable(target.get());
    }

    public void recordDeletion(UUID productId, Long version) {
        if (version != null && target.get() != null) {
            deletions.merge(productId, version, Math::max);
        }
    }

    public Map<UUID, Long> deletions() {
        return Map.copyOf(deletions);
    }
}
