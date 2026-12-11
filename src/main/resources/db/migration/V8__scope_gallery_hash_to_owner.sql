ALTER TABLE gallery_picture DROP CONSTRAINT uq_gallery_pic_hash;
CREATE UNIQUE INDEX uq_gallery_owner_hash_active ON gallery_picture(user_id,pic_hash) WHERE is_delete=0;
