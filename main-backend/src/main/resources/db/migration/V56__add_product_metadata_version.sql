ALTER TABLE products
    ADD COLUMN metadata_version BIGINT NOT NULL DEFAULT 0,
    ADD CONSTRAINT chk_products_metadata_version
        CHECK (metadata_version >= 0);
