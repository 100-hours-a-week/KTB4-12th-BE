package com.gift.gift.domain.product.repository;

public record ProductDetailState(
        Integer quantity,
        Long metadataVersion
) {}
