package com.gift.gift.domain.product.cache;

import java.util.List;
import java.util.Optional;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.JacksonException;

import com.gift.gift.domain.product.dto.response.ProductDetailResponse;
import com.gift.gift.domain.product.dto.response.ProductImageResponse;
import com.gift.gift.domain.product.exception.ProductException;
import com.gift.gift.domain.product.repository.ProductDetailProjection;
import com.gift.gift.domain.product.repository.ProductDetailState;
import com.gift.gift.domain.product.repository.ProductRepository;
import com.gift.gift.domain.product.support.ImageUrlProvider;
import com.gift.gift.global.exception.ErrorCode;

@Slf4j
@Service
@RequiredArgsConstructor
public class ProductDetailCacheService {

    private final ProductRepository productRepository;
    private final ProductDetailCacheRepository cacheRepository;
    private final ImageUrlProvider imageUrlProvider;
    private final ProductDetailCacheMetrics metrics;
    private final SingleFlightCacheLoader singleFlightCacheLoader;

    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public ProductDetailResponse getProductDetail(Long productId) {
        ProductDetailState state = readDetailState(productId);
        ProductDetailCache cache = findOrLoad(productId, state.metadataVersion());

        return metrics.time(ProductDetailCacheMetrics.Stage.RESPONSE_BUILD, () -> {
            List<ProductImageResponse> images = cache.images().stream()
                    .map(image -> new ProductImageResponse(
                            image.imageId(),
                            imageUrlProvider.generateUrl(image.objectKey()),
                            image.displayOrder()
                    ))
                    .toList();

            return ProductDetailResponse.from(
                    cache,
                    state.quantity(),
                    images
            );
        });
    }

    private ProductDetailCache findOrLoad(Long productId, long metadataVersion) {
        Optional<ProductDetailCache> cached;

        try {
            cached = metrics.time(
                            ProductDetailCacheMetrics.Stage.CACHE_READ,
                            () -> cacheRepository.findById(productId))
                    .filter(value -> value.metadataVersion() == metadataVersion);
        } catch (DataAccessException exception) {
            metrics.read("error");
            log.warn(
                    "상품 캐시 조회 실패. DB로 조회합니다. productId={}",
                    productId,
                    exception
            );
            return loadFromDatabase(productId);
        }

        if (cached.isPresent()) {
            metrics.read("hit");
            return cached.get();
        }

        metrics.read("miss");
        return singleFlightCacheLoader.loadOnce(
                ProductCacheKeys.detail(productId),
                () -> findCachedAgain(productId),
                () -> loadFromDatabase(productId),
                this::saveToCache
        );
    }

    private Optional<ProductDetailCache> findCachedAgain(Long productId) {
        Optional<ProductDetailCache> cached;
        try {
            cached = cacheRepository.findById(productId);
        } catch (DataAccessException exception) {
            log.warn(
                    "상품 캐시 재조회 실패. DB로 조회합니다. productId={}",
                    productId,
                    exception
            );
            return Optional.empty();
        }

        if (cached.isEmpty()) {
            return Optional.empty();
        }

        long currentVersion = readDetailState(productId).metadataVersion();
        return cached.filter(value -> value.metadataVersion() == currentVersion);
    }

    private void saveToCache(ProductDetailCache loaded) {
        try {
            boolean saved = metrics.time(
                    ProductDetailCacheMetrics.Stage.CACHE_WRITE,
                    () -> cacheRepository.save(loaded)
            );
            metrics.write(saved ? "success" : "skipped_newer_version");
        } catch (DataAccessException | JacksonException | IllegalStateException exception) {
            metrics.write("error");
            log.warn(
                    "상품 캐시 저장 실패. DB 조회 결과를 반환합니다. productId={}",
                    loaded.productId(),
                    exception
            );
        }
    }

    private ProductDetailCache loadFromDatabase(Long productId) {
        return metrics.time(ProductDetailCacheMetrics.Stage.METADATA_DB,
                () -> readMetadataFromDatabase(productId));
    }

    private ProductDetailCache readMetadataFromDatabase(Long productId) {
        List<ProductDetailProjection> rows =
                productRepository.findActiveDetail(productId);

        if (rows.isEmpty()) {
            throw new ProductException(ErrorCode.PRODUCT_NOT_FOUND);
        }

        ProductDetailProjection product = rows.getFirst();

        List<ProductDetailCache.ImageMetadata> images = rows.stream()
                .filter(row -> row.imageId() != null)
                .map(row -> new ProductDetailCache.ImageMetadata(
                        row.imageId(),
                        row.objectKey(),
                        row.sortOrder()
                ))
                .toList();

        return new ProductDetailCache(
                product.productId(),
                product.brand(),
                product.name(),
                product.description(),
                product.price(),
                product.metadataVersion(),
                images
        );
    }

    private ProductDetailState readDetailState(Long productId) {
        return metrics.time(
                        ProductDetailCacheMetrics.Stage.STOCK_DB,
                        () -> productRepository.findActiveDetailStateById(productId))
                .orElseThrow(() -> new ProductException(ErrorCode.PRODUCT_NOT_FOUND));
    }
}
