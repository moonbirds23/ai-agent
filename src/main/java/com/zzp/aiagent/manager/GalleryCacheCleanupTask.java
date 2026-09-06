package com.zzp.aiagent.manager;

import com.zzp.aiagent.domain.gallery.GalleryProperties;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import java.time.LocalDateTime;

@Component
@Profile("legacy-gallery & !test")
@Slf4j
@RequiredArgsConstructor
public class GalleryCacheCleanupTask {
    private final ExpiredGalleryMaintenance maintenance;
    private final GalleryProperties properties;
    @Scheduled(cron="${app.gallery.cache-cleanup-cron:0 0 3 * * ?}")
    public void cleanupExpiredCache() {
        int deleted=maintenance.cleanupBefore(LocalDateTime.now().minusDays(properties.cacheMaxAgeDays()));
        log.info("[CacheCleanup] removed {} expired cache rows",deleted);
    }
}
