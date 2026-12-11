package com.zzp.aiagent.core;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zzp.aiagent.domain.gallery.GalleryQueryRequest;
import com.zzp.aiagent.service.ImageDownloadService;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.ApplicationEventPublisher;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * G3.1 contract: the catalog client always sends an explicit recall scope (launch-plan §5.2) so
 * the core side never falls back to a mixed personal/space/public candidate set.
 */
class CoreGalleryScopeTest {

    private static final String CATALOG = "/internal/v1/pictures/catalog";

    @SuppressWarnings("unchecked")
    private static CoreGalleryService service(CorePictureClient core) {
        return new CoreGalleryService(core, mock(ObjectProvider.class),
                mock(ImageDownloadService.class), mock(ApplicationEventPublisher.class));
    }

    private static void stubEmptyCatalog(CorePictureClient core) {
        var page = new ObjectMapper().createObjectNode();
        page.put("total", 0);
        page.putArray("records");
        when(core.request(eq(CATALOG), eq("POST"), any())).thenReturn(page);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> capturedCatalogBody(CorePictureClient core) {
        ArgumentCaptor<Object> captor = ArgumentCaptor.forClass(Object.class);
        verify(core).request(eq(CATALOG), eq("POST"), captor.capture());
        return (Map<String, Object>) captor.getValue();
    }

    @Test
    void defaultGalleryListingRequestsPersonalOwnedScope() {
        var core = mock(CorePictureClient.class);
        stubEmptyCatalog(core);
        var service = service(core);

        service.listAll(new GalleryQueryRequest(1, 20, null, null, List.of(), false, null));

        assertThat(capturedCatalogBody(core))
                .containsEntry("scope", "PERSONAL_OWNED")
                .containsEntry("favoritedOnly", false);
    }

    @Test
    void keywordListingAndCountRequestPersonalOwnedScope() {
        var core = mock(CorePictureClient.class);
        stubEmptyCatalog(core);
        var service = service(core);

        service.findAllPaged(0, 10, "sunset", null, List.of(), false, null);

        assertThat(capturedCatalogBody(core)).containsEntry("scope", "PERSONAL_OWNED");
    }

    @Test
    void favoritesViewRequestsPersonalFavoritesScope() {
        var core = mock(CorePictureClient.class);
        stubEmptyCatalog(core);
        var service = service(core);

        service.listAll(new GalleryQueryRequest(1, 20, null, null, List.of(), true, null));

        assertThat(capturedCatalogBody(core))
                .containsEntry("scope", "PERSONAL_FAVORITES")
                .containsEntry("favoritedOnly", true);
    }

    @Test
    void explicitReferenceRecallSendsDeduplicatedExplicitIds() {
        var core = mock(CorePictureClient.class);
        stubEmptyCatalog(core);
        var service = service(core);

        service.listExplicit(List.of(5L, 5L, 7L));

        assertThat(capturedCatalogBody(core))
                .containsEntry("scope", "EXPLICIT_IDS")
                .containsEntry("pictureIds", List.of(5L, 7L));
    }

    @Test
    void emptyExplicitReferenceRecallNeverCallsCore() {
        var core = mock(CorePictureClient.class);
        var service = service(core);

        assertThat(service.listExplicit(List.of())).isEmpty();
        assertThat(service.listExplicit(null)).isEmpty();
        verifyNoInteractions(core);
    }
}
