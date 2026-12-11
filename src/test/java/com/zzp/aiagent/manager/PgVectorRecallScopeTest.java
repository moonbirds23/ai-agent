package com.zzp.aiagent.manager;

import com.zzp.aiagent.repository.GalleryPictureRepository;
import com.zzp.aiagent.security.UserExecutionContext;
import com.zzp.aiagent.security.VerifiedIdentity;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.filter.Filter;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * G3.1: the semantic recall filter is the acting user's personal scope only (launch-plan §5.2).
 * Team-space membership and the public gallery must never be part of the default candidate set.
 */
class PgVectorRecallScopeTest {

    @Test
    void semanticRecallFiltersOnTheActingUsersOwnerIdAlone() {
        Filter.Expression filter = recallFilterFor(42);

        // A single equality on ownerUserId: no OR arm can admit a space or public picture.
        assertThat(filter.type()).isEqualTo(Filter.ExpressionType.EQ);
        assertThat(((Filter.Key) filter.left()).key()).isEqualTo("ownerUserId");
        assertThat(String.valueOf(((Filter.Value) filter.right()).value())).isEqualTo("42");
    }

    @Test
    void recallFilterNeverMixesSpacesOrThePublicGallery() {
        String filter = recallFilterFor(43).toString();

        assertThat(filter)
                .contains("ownerUserId", "43")
                .doesNotContain("42")
                .doesNotContain("spaceId")
                .doesNotContain("PUBLIC")
                .doesNotContain("OR");
    }

    private static Filter.Expression recallFilterFor(long actor) {
        var vectors = mock(VectorStore.class);
        var pictures = mock(GalleryPictureRepository.class);
        when(vectors.similaritySearch(any(SearchRequest.class))).thenReturn(List.of());
        var service = new PgVectorIndexService(vectors, pictures);
        try (var scope = UserExecutionContext.open(new VerifiedIdentity(actor, "test", () -> {}))) {
            assertThat(service.search("sunset over the lake", 5, 0.1)).isEmpty();
        }
        var request = ArgumentCaptor.forClass(SearchRequest.class);
        verify(vectors).similaritySearch(request.capture());
        assertThat(request.getValue().hasFilterExpression()).isTrue();
        return request.getValue().getFilterExpression();
    }
}
