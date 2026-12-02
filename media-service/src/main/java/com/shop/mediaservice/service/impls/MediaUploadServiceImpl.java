package com.shop.mediaservice.service.impls;

import com.shop.common.core.constants.ApiPaths;
import com.shop.common.core.exception.BusinessException;
import com.shop.common.core.exception.ErrorCode;
import com.shop.common.storage.exception.StorageException;
import com.shop.common.storage.service.ObjectStorageService;
import com.shop.mediaservice.config.MediaProperties;
import com.shop.mediaservice.dto.response.MediaResponse;
import com.shop.mediaservice.dto.response.MediaVariantResponse;
import com.shop.mediaservice.entity.Media;
import com.shop.mediaservice.entity.MediaVariant;
import com.shop.mediaservice.metrics.MediaMetrics;
import com.shop.mediaservice.outbox.MediaEventService;
import com.shop.mediaservice.outbox.MediaEventType;
import com.shop.mediaservice.repository.MediaRepository;
import com.shop.mediaservice.service.MediaUploadService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.multipart.MultipartFile;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Semaphore;

@Service
@RequiredArgsConstructor
@Slf4j
public class MediaUploadServiceImpl implements MediaUploadService {

    private static final int SNIFF_LENGTH = 32;
    private static final String SHA_256 = "SHA-256";

    private final MediaRepository mediaRepository;
    private final ObjectStorageService storage;
    private final VariantRenderer renderer;
    private final MediaMetadataInspector metadataInspector;
    private final MediaMetrics metrics;
    private final MediaProperties properties;
    private final TransactionTemplate transactionTemplate;
    private final MediaEventService mediaEvents;
    private final Semaphore uploadPermits;

    @Override
    public MediaResponse upload(MultipartFile file) {
        if (!uploadPermits.tryAcquire()) {
            log.warn("Upload refused: all concurrent upload permits are in use");
            metrics.recordUpload(MediaMetrics.OUTCOME_REJECTED);
            throw BusinessException.of(ErrorCode.MEDIA_UPLOAD_BUSY);
        }
        try {
            return store(file);
        } finally {
            uploadPermits.release();
        }
    }

    private MediaResponse store(MultipartFile file) {
        if (file == null || file.isEmpty()) {
            metrics.recordUpload(MediaMetrics.OUTCOME_REJECTED);
            throw BusinessException.of(ErrorCode.MEDIA_INVALID_FILE);
        }

        String format = MediaFormats.formatOfContentType(file.getContentType());
        if (format == null) {
            log.warn("Upload rejected: content type '{}' not in allowlist", file.getContentType());
            metrics.recordUpload(MediaMetrics.OUTCOME_REJECTED);
            throw BusinessException.of(ErrorCode.MEDIA_TYPE_NOT_ALLOWED);
        }

        String sniffed = MediaFormats.sniff(headBytes(file));
        if (sniffed == null || !sniffed.equals(format)) {
            log.warn("Upload rejected: declared '{}' but magic bytes say '{}' (corrupt or lying upload)",
                    file.getContentType(), sniffed);
            metrics.recordUpload(MediaMetrics.OUTCOME_REJECTED);
            throw BusinessException.of(ErrorCode.MEDIA_INVALID_FILE);
        }

        if (file.getSize() > properties.maxUploadBytes()) {
            log.warn("Upload rejected: {} bytes exceed cap of {} bytes", file.getSize(), properties.maxUploadBytes());
            metrics.recordUpload(MediaMetrics.OUTCOME_REJECTED);
            throw BusinessException.of(ErrorCode.MEDIA_TOO_LARGE);
        }

        SourceBytes sourceBytes = readAllAndDigest(file);
        byte[] source = sourceBytes.bytes();

        String sha256 = sourceBytes.sha256();
        var existing = mediaRepository.findBySha256(sha256);
        if (existing.isPresent()) {
            log.info("Upload dedup hit: sha256={} resolves to existing media {}", sha256, existing.get().getId());
            metrics.recordUpload(MediaMetrics.OUTCOME_DUPLICATE);
            return toResponse(existing.get(), true);
        }

        metadataInspector.inspect(source);

        List<VariantRenderer.Render> renders;
        try {
            renders = renderer.render(source, format, properties.displayWidth(), properties.thumbWidth());
        } catch (VariantRenderer.ImageTooLargeException e) {
            log.warn("Upload rejected: {} (budget {} bytes)", e.getMessage(), properties.maxDecodedHeapBytes());
            metrics.recordUpload(MediaMetrics.OUTCOME_REJECTED);
            throw BusinessException.of(ErrorCode.MEDIA_TOO_LARGE);
        } catch (VariantRenderer.InvalidImageException e) {
            log.warn("Upload rejected: magic-valid '{}' bytes are not decodable — {}", format, e.getMessage());
            metrics.recordUpload(MediaMetrics.OUTCOME_REJECTED);
            throw BusinessException.of(ErrorCode.MEDIA_TYPE_NOT_ALLOWED);
        }

        UUID mediaId = UUID.randomUUID();
        List<MediaVariant> variants = new ArrayList<>(renders.size());
        for (VariantRenderer.Render render : renders) {
            String objectKey = objectKey(mediaId, render.variant(), render.format());
            variants.add(MediaVariant.builder()
                    .variant(render.variant())
                    .format(render.format())
                    .width(render.width())
                    .bytes(render.bytes().length)
                    .objectKey(objectKey)
                    .build());
        }

        Set<String> writtenKeys = new LinkedHashSet<>();
        try {
            for (int i = 0; i < renders.size(); i++) {
                VariantRenderer.Render render = renders.get(i);
                MediaVariant variant = variants.get(i);
                storage.upload(properties.bucket(), variant.getObjectKey(),
                        new ByteArrayInputStream(render.bytes()), render.bytes().length,
                        MediaFormats.contentTypeOf(variant.getFormat()));
                writtenKeys.add(variant.getObjectKey());
            }
        } catch (StorageException e) {
            log.error("Object storage failed mid-upload — purging {} orphan object(s)", writtenKeys.size(), e);
            purgeOrphans(writtenKeys);
            metrics.recordUpload(MediaMetrics.OUTCOME_REJECTED);
            throw BusinessException.of(ErrorCode.MEDIA_STORAGE_UNAVAILABLE);
        }

        Media media = Media.builder()
                .id(mediaId)
                .sha256(sha256)
                .contentType(MediaFormats.contentTypeOf(format))
                .sizeBytes(source.length)
                .build();
        variants.forEach(variant -> {
            variant.setMedia(media);
            media.getVariants().add(variant);
        });
        try {
            Media saved = transactionTemplate.execute(tx -> {
                Media persisted = mediaRepository.saveAndFlush(media);

                mediaEvents.record(persisted, MediaEventType.MediaCreated);
                return persisted;
            });
            metrics.recordUpload(MediaMetrics.OUTCOME_CREATED);
            log.info("Media {} stored: sha256={}, {} variants, {} source bytes",
                    saved.getId(), sha256, saved.getVariants().size(), source.length);
            return toResponse(saved, false);
        } catch (DataIntegrityViolationException race) {
            log.info("Dedup race lost for sha256={} — resolving to the winner's media", sha256);
            purgeOrphans(writtenKeys);
            Media winner = mediaRepository.findBySha256(sha256)
                    .orElseThrow(() -> race);
            metrics.recordUpload(MediaMetrics.OUTCOME_DUPLICATE);
            return toResponse(winner, true);
        } catch (RuntimeException persistFailure) {
            log.error("Media row persist failed after S3 writes — purging {} orphan object(s)",
                    writtenKeys.size(), persistFailure);
            purgeOrphans(writtenKeys);
            throw persistFailure;
        }
    }

    private byte[] headBytes(MultipartFile file) {
        try (InputStream in = file.getInputStream()) {
            return in.readNBytes(SNIFF_LENGTH);
        } catch (IOException e) {
            throw BusinessException.of(ErrorCode.MEDIA_INVALID_FILE);
        }
    }

    private SourceBytes readAllAndDigest(MultipartFile file) {
        MessageDigest digest = sha256Digest();
        try (InputStream in = new DigestInputStream(file.getInputStream(), digest)) {
            byte[] bytes = in.readAllBytes();
            return new SourceBytes(bytes, HexFormat.of().formatHex(digest.digest()));
        } catch (IOException e) {
            log.warn("Upload rejected: multipart bytes unreadable", e);
            metrics.recordUpload(MediaMetrics.OUTCOME_REJECTED);
            throw BusinessException.of(ErrorCode.MEDIA_INVALID_FILE);
        }
    }

    private static MessageDigest sha256Digest() {
        try {
            return MessageDigest.getInstance(SHA_256);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 digest unavailable", e);
        }
    }

    private record SourceBytes(byte[] bytes, String sha256) {
    }

    private String objectKey(UUID mediaId, String variant, String format) {
        return mediaId + "/" + variant + "." + MediaFormats.extOf(format);
    }

    private void purgeOrphans(Set<String> writtenKeys) {
        for (String key : writtenKeys) {
            try {
                storage.delete(properties.bucket(), key);
                log.info("Orphan object deleted: {}", key);
            } catch (Exception deleteFailure) {
                log.warn("Best-effort orphan delete failed for {} — left for the purge job", key, deleteFailure);
            }
        }
    }

    private MediaResponse toResponse(Media media, boolean duplicate) {
        List<MediaVariantResponse> variants = media.getVariants().stream()
                .map(v -> new MediaVariantResponse(v.getVariant(), v.getFormat(), v.getWidth(), v.getBytes(),
                        v.getObjectKey()))
                .toList();
        String canonicalPath = ApiPaths.MEDIAS + "/" + media.getId();
        return new MediaResponse(media.getId(), media.getSha256(), media.getContentType(), media.getSizeBytes(),
                canonicalPath, variants, duplicate);
    }
}
