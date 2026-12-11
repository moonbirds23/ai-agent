-- Every new gallery row must carry the verified owner; never fall back to the historical single user.
ALTER TABLE gallery_picture ALTER COLUMN user_id DROP DEFAULT;
