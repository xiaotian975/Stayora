ALTER TABLE user_coupon
    ADD COLUMN grant_no VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin,
    ADD UNIQUE KEY uq_coupon_grant (grant_no);
