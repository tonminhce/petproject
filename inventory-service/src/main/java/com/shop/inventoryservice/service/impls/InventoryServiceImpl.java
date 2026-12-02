package com.shop.inventoryservice.service.impls;

import com.shop.common.core.exception.BusinessException;
import com.shop.common.core.exception.ErrorCode;
import com.shop.common.core.viewmodel.PageResponse;
import com.shop.inventoryservice.dto.request.InventoryUpsertRequest;
import com.shop.inventoryservice.dto.request.ReserveRequest;
import com.shop.inventoryservice.dto.response.InventoryResponse;
import com.shop.inventoryservice.dto.response.ReservationResponse;
import com.shop.inventoryservice.entity.Inventory;
import com.shop.inventoryservice.entity.Reservation;
import com.shop.inventoryservice.constant.ReservationIdempotency;
import com.shop.inventoryservice.constant.ReservationStatus;
import com.shop.inventoryservice.mapper.InventoryMapper;
import com.shop.inventoryservice.repository.InventoryRepository;
import com.shop.inventoryservice.repository.ReservationRepository;
import com.shop.inventoryservice.service.InventoryCacheService;
import com.shop.inventoryservice.service.InventoryEventPublisher;
import com.shop.inventoryservice.service.InventoryService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Service
@Slf4j
@RequiredArgsConstructor
public class InventoryServiceImpl implements InventoryService {

    private final InventoryRepository inventoryRepository;
    private final ReservationRepository reservationRepository;
    private final InventoryMapper mapper;
    private final InventoryEventPublisher publisher;
    private final InventoryCacheService cacheService;

    @Value("${inventory.reservation-ttl-seconds:900}")
    private long reservationTtlSeconds;

    @Override
    @Transactional(readOnly = true)
    public PageResponse<InventoryResponse> findAll(Pageable pageable) {
        Page<Inventory> page = inventoryRepository.findAll(pageable);
        return PageResponse.of(
            page.map(mapper::toResponse).getContent(),
            page.getNumber(),
            page.getSize(),
            page.getTotalElements());
    }

    @Override
    @Transactional(readOnly = true)
    @Cacheable(value = "inventory", key = "#productId")
    public InventoryResponse findById(UUID productId) {
        return inventoryRepository.findByProductId(productId)
            .map(mapper::toResponse)
            .orElseThrow(() -> BusinessException.of(ErrorCode.INVENTORY_NOT_FOUND, productId));
    }

    @Override
    @Transactional
    public InventoryResponse create(InventoryUpsertRequest request) {
        if (inventoryRepository.existsByProductId(request.productId())) {
            throw BusinessException.of(ErrorCode.INVENTORY_ALREADY_EXISTS, request.productId());
        }
        Inventory inventory = mapper.toEntity(request);
        inventory.setLastUpdated(Instant.now());
        Inventory saved = inventoryRepository.save(inventory);
        publisher.publishAdjusted(saved);
        cacheService.evictAfterCommit(saved.getProductId());
        return mapper.toResponse(saved);
    }

    @Override
    @Transactional
    public InventoryResponse update(UUID productId, InventoryUpsertRequest request) {
        if (request.productId() != null && !request.productId().equals(productId)) {
            throw BusinessException.badRequest("inventory.product.id.mismatch", request.productId(), productId);
        }
        Inventory existing = inventoryRepository.findByProductId(productId)
            .orElseThrow(() -> BusinessException.of(ErrorCode.INVENTORY_NOT_FOUND, productId));
        if (request.availableQuantity() != null) {
            int reserved = existing.getReservedQuantity() == null ? 0 : existing.getReservedQuantity();
            if (request.availableQuantity() < reserved) {
                throw BusinessException.badRequest(
                    "inventory.available.below.reserved",
                    request.availableQuantity(), reserved);
            }
        }
        mapper.partialUpdate(existing, request);
        existing.setLastUpdated(Instant.now());
        Inventory saved = inventoryRepository.save(existing);
        publisher.publishAdjusted(saved);
        if (saved.getAvailableQuantity() <= saved.getSafetyStockThreshold()) {
            publisher.publishLowStock(saved);
        }
        cacheService.evictAfterCommit(productId);
        return mapper.toResponse(saved);
    }

    @Override
    @Transactional(readOnly = true)
    public long activeReservationCount(UUID productId) {
        return reservationRepository.countByProductIdAndStatusIn(
            productId, List.of(ReservationStatus.PENDING, ReservationStatus.COMMITTED));
    }

    @Override
    @Transactional
    public void delete(UUID productId) {
        Inventory existing = inventoryRepository.findByProductId(productId)
            .orElseThrow(() -> BusinessException.of(ErrorCode.INVENTORY_NOT_FOUND, productId));
        long active = activeReservationCount(productId);
        if (active > 0) {
            throw BusinessException.of(ErrorCode.INVENTORY_IN_USE, productId);
        }
        inventoryRepository.delete(existing);
        publisher.publishDeleted(existing);
        cacheService.evictAfterCommit(productId);
    }

    @Override
    @Transactional
    public ReservationResponse reserve(UUID productId, ReserveRequest request) {
        return reserve(productId, request, null);
    }

    @Override
    @Transactional
    public ReservationResponse reserve(UUID productId, ReserveRequest request, String idempotencyKey) {
        String key = normalizeIdempotencyKey(idempotencyKey);
        if (key != null) {
            Optional<Reservation> existing = reservationRepository.findByIdempotencyKey(key);
            if (existing.isPresent()) {
                return replayReservation(existing.get(), productId, request.quantity(), key);
            }
        }

        Reservation reservation = reservationRepository.saveAndFlush(Reservation.builder()
            .productId(productId)
            .quantity(request.quantity())
            .status(ReservationStatus.PENDING)
            .createdAt(Instant.now())
            .expiresAt(Instant.now().plusSeconds(reservationTtlSeconds))
            .orderId(request.orderId())
            .idempotencyKey(key)
            .build());

        int updated = inventoryRepository.atomicReserve(productId, request.quantity());
        if (updated == 0) {
            inventoryRepository.findByProductId(productId)
                .orElseThrow(() -> BusinessException.of(ErrorCode.INVENTORY_NOT_FOUND, productId));
            throw BusinessException.of(ErrorCode.STOCK_INSUFFICIENT, productId);
        }
        Inventory inventory = inventoryRepository.findByProductId(productId)
            .orElseThrow(() -> BusinessException.of(ErrorCode.INVENTORY_NOT_FOUND, productId));

        publisher.publishReserved(inventory, reservation);
        cacheService.evictAfterCommit(productId);
        return mapper.toReservationResponse(reservation);
    }

    private ReservationResponse replayReservation(Reservation existing, UUID productId, int quantity, String key) {
        if (!existing.getProductId().equals(productId)
            || existing.getQuantity() == null
            || existing.getQuantity() != quantity) {
            log.warn("Idempotency key {} was replayed with a different reservation intent "
                    + "(stored product {} quantity {}, requested product {} quantity {}) - rejecting the replay",
                key, existing.getProductId(), existing.getQuantity(), productId, quantity);
            throw BusinessException.conflict("order.duplicate.request", key);
        }
        return mapper.toReservationResponse(existing);
    }

    private String normalizeIdempotencyKey(String idempotencyKey) {
        if (idempotencyKey == null) {
            return null;
        }
        String trimmed = idempotencyKey.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        if (trimmed.length() > ReservationIdempotency.MAX_KEY_LENGTH) {
            throw BusinessException.badRequest("order.idempotency.key.tooLong", ReservationIdempotency.MAX_KEY_LENGTH);
        }
        return trimmed;
    }

    @Override
    @Transactional
    public void commit(UUID reservationId) {
        Reservation r = reservationRepository.findByIdForUpdate(reservationId)
            .orElseThrow(() -> BusinessException.of(ErrorCode.RESERVATION_NOT_FOUND, reservationId));
        if (r.getStatus() == ReservationStatus.COMMITTED) {
            log.info("Reservation {} already committed (idempotent retry)", reservationId);
            return;
        }
        if (r.getStatus() != ReservationStatus.PENDING) {
            throw BusinessException.of(ErrorCode.RESERVATION_INVALID_STATE, reservationId);
        }
        if (r.getExpiresAt().isBefore(Instant.now())) {
            throw BusinessException.of(ErrorCode.RESERVATION_EXPIRED, reservationId);
        }
        Inventory inventory = inventoryRepository.findByProductIdForUpdate(r.getProductId())
            .orElseThrow(() -> BusinessException.of(ErrorCode.INVENTORY_NOT_FOUND, r.getProductId()));

        int newAvailable = inventory.getAvailableQuantity() - r.getQuantity();
        int newReserved = inventory.getReservedQuantity() - r.getQuantity();
        if (newAvailable < 0 || newReserved < 0) {
            throw BusinessException.of(ErrorCode.STOCK_INSUFFICIENT, r.getProductId());
        }
        inventory.setAvailableQuantity(newAvailable);
        inventory.setReservedQuantity(newReserved);
        inventory.setLastUpdated(Instant.now());
        r.setStatus(ReservationStatus.COMMITTED);
        r.setCommittedAt(Instant.now());
        inventoryRepository.save(inventory);
        reservationRepository.save(r);
        publisher.publishCommitted(inventory, r);
        if (inventory.getAvailableQuantity() <= inventory.getSafetyStockThreshold()) {
            publisher.publishLowStock(inventory);
        }
        cacheService.evictAfterCommit(r.getProductId());
    }

    @Override
    @Transactional
    public void release(UUID reservationId) {
        Reservation r = reservationRepository.findByIdForUpdate(reservationId)
            .orElseThrow(() -> BusinessException.of(ErrorCode.RESERVATION_NOT_FOUND, reservationId));
        if (r.getStatus() == ReservationStatus.RELEASED
            || r.getStatus() == ReservationStatus.EXPIRED) {
            log.info("Reservation {} already terminalized (idempotent retry)", reservationId);
            return;
        }
        if (r.getStatus() != ReservationStatus.PENDING) {
            throw BusinessException.of(ErrorCode.RESERVATION_INVALID_STATE, reservationId);
        }
        if (r.getExpiresAt().isBefore(Instant.now())) {
            throw BusinessException.of(ErrorCode.RESERVATION_EXPIRED, reservationId);
        }
        Inventory inventory = inventoryRepository.findByProductIdForUpdate(r.getProductId())
            .orElseThrow(() -> BusinessException.of(ErrorCode.INVENTORY_NOT_FOUND, r.getProductId()));

        int newReserved = inventory.getReservedQuantity() - r.getQuantity();
        if (newReserved < 0) {
            throw BusinessException.of(ErrorCode.STOCK_INSUFFICIENT, r.getProductId());
        }
        inventory.setReservedQuantity(newReserved);
        inventory.setLastUpdated(Instant.now());
        r.setStatus(ReservationStatus.RELEASED);
        r.setReleasedAt(Instant.now());
        inventoryRepository.save(inventory);
        reservationRepository.save(r);
        publisher.publishReleased(inventory, r, "PENDING");
        cacheService.evictAfterCommit(r.getProductId());
    }

    @Override
    @Transactional
    public void releaseCommitted(UUID reservationId) {
        Reservation r = reservationRepository.findByIdForUpdate(reservationId)
            .orElseThrow(() -> BusinessException.of(ErrorCode.RESERVATION_NOT_FOUND, reservationId));
        if (r.getStatus() == ReservationStatus.RELEASED
            || r.getStatus() == ReservationStatus.EXPIRED) {
            log.info("Reservation {} already terminalized (idempotent retry)", reservationId);
            return;
        }
        if (r.getStatus() != ReservationStatus.COMMITTED) {
            throw BusinessException.of(ErrorCode.RESERVATION_INVALID_STATE, reservationId);
        }
        Inventory inv = inventoryRepository.findByProductIdForUpdate(r.getProductId())
            .orElseThrow(() -> BusinessException.of(ErrorCode.INVENTORY_NOT_FOUND, r.getProductId()));
        inv.setAvailableQuantity(inv.getAvailableQuantity() + r.getQuantity());
        inv.setLastUpdated(Instant.now());
        r.setStatus(ReservationStatus.RELEASED);
        r.setReleasedAt(Instant.now());
        inventoryRepository.save(inv);
        reservationRepository.save(r);
        publisher.publishReleased(inv, r, "COMMITTED");
        cacheService.evictAfterCommit(r.getProductId());
    }

    @Override
    @Transactional(readOnly = true)
    public ReservationResponse getState(UUID reservationId) {
        Reservation r = reservationRepository.findById(reservationId)
            .orElseThrow(() -> BusinessException.of(ErrorCode.RESERVATION_NOT_FOUND, reservationId));
        return mapper.toReservationResponse(r);
    }

}
