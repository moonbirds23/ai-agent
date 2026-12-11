package com.zzp.aiagent.repository;

import com.zzp.aiagent.model.entity.GalleryPicture;
import com.zzp.aiagent.model.entity.PictureAiProfile;

import java.util.List;
import java.util.Optional;

public interface PictureAiProfileRepository {
    PictureAiProfile save(PictureAiProfile profile);
    Optional<PictureAiProfile> findByPictureId(Long pictureId);
    List<PictureAiProfile> findByPictureIds(List<Long> pictureIds);

    /**
     * Batch-loads profiles for already-authorized pictures without issuing a redundant
     * {@code core.authorize} round-trip. Implementations backed by PostgreSQL override this
     * to run a single batched SQL query filtered by {@code source_version}.
     */
    default List<PictureAiProfile> findByAuthorizedPictures(List<GalleryPicture> authorizedPictures) {
        if (authorizedPictures == null || authorizedPictures.isEmpty()) {
            return List.of();
        }
        return findByPictureIds(authorizedPictures.stream()
                .map(GalleryPicture::id)
                .filter(java.util.Objects::nonNull)
                .toList());
    }

    void deleteByPictureId(Long pictureId);
}
