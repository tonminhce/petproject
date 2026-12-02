package com.shop.mediaservice.service.impls;

import com.shop.common.core.exception.BusinessException;
import com.shop.common.storage.service.ObjectStorageService;
import com.shop.mediaservice.config.MediaProperties;
import com.shop.mediaservice.metrics.MediaMetrics;
import com.shop.mediaservice.outbox.MediaEventService;
import com.shop.mediaservice.repository.MediaRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.unit.DataSize;
import org.springframework.web.multipart.MultipartFile;

import java.time.Duration;
import java.util.concurrent.Semaphore;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

class MediaUploadConcurrencyTest {

    private final MediaRepository mediaRepository = mock(MediaRepository.class);
    private final ObjectStorageService storage = mock(ObjectStorageService.class);
    private final VariantRenderer renderer = mock(VariantRenderer.class);
    private final MediaMetadataInspector metadataInspector = mock(MediaMetadataInspector.class);
    private final MediaEventService mediaEvents = mock(MediaEventService.class);
    private final TransactionTemplate transactionTemplate = mock(TransactionTemplate.class);
    private final Semaphore permits = new Semaphore(1);
    private MediaUploadServiceImpl service;

    @org.junit.jupiter.api.BeforeEach
    void setUp() {
        MediaProperties properties = new MediaProperties(
                "media", Duration.ofDays(7), DataSize.ofMegabytes(10), Duration.ofDays(30), 1200, 320,
                DataSize.ofMegabytes(64));
        service = new MediaUploadServiceImpl(mediaRepository, storage, renderer, metadataInspector,
                new MediaMetrics(new SimpleMeterRegistry()), properties, transactionTemplate, mediaEvents, permits);
    }

    private MultipartFile jpeg() {
        byte[] head = new byte[16];
        head[0] = (byte) 0xFF; head[1] = (byte) 0xD8; head[2] = (byte) 0xFF; head[3] = (byte) 0xE0;
        return new MockMultipartFile("file", "a.jpg", "image/jpeg", head);
    }

    @Test
    @DisplayName("an upload is refused with MED-12008 while every render permit is held, touching nothing")
    void uploadIsRefusedWhileEveryPermitIsHeld() throws InterruptedException {
        permits.acquire();
        try {
            assertThatThrownBy(() -> service.upload(jpeg()))
                .isInstanceOfSatisfying(BusinessException.class,
                    ex -> assertThat(ex.getErrorCode()).isEqualTo("MED-12008"));
        } finally {
            permits.release();
        }
        verifyNoInteractions(mediaRepository, storage, renderer, metadataInspector);
    }

    @Test
    @DisplayName("the permit is returned even when the upload is rejected early")
    void permitIsReturnedAfterARejectedUpload() {
        MultipartFile text = new MockMultipartFile("file", "a.txt", "text/plain", new byte[] {1, 2, 3});

        assertThatThrownBy(() -> service.upload(text)).isInstanceOf(BusinessException.class);

        assertThat(permits.availablePermits()).isEqualTo(1);
    }
}
