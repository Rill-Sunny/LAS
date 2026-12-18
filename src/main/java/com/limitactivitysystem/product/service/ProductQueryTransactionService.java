package com.limitactivitysystem.product.service;

import com.limitactivitysystem.product.dto.ProductResponse;
import com.limitactivitysystem.product.mapper.ProductMapper;
import org.springframework.stereotype.Service;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/** Authoritative reads use a fresh committed view, independent of a caller’s snapshot. */
@Service
@Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED, readOnly = true)
public class ProductQueryTransactionService {
    private final ProductScopeService scope;
    private final ProductMapper products;
    private final JdbcTemplate jdbc;

    public ProductQueryTransactionService(ProductScopeService scope, ProductMapper products, JdbcTemplate jdbc) {
        this.scope = scope;
        this.products = products;
        this.jdbc = jdbc;
    }

    public ProductResponse own(Long id) {
        return response(scope.owned(id, false), false);
    }

    public List<ProductResponse> ownList() {
        return products.ownedIds(scope.requirePublisher()).stream()
                .map(id -> response(scope.owned(id, false), false)).toList();
    }

    // Suspend any caller snapshot. A single autocommit SELECT sees committed state and
    // releases its connection before the cache lookup, even on the hot path.
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public Long publicActivityId(Long productId) {
        return jdbc.query("""
                SELECT p.activity_id FROM product p
                JOIN activity a ON a.activity_id=p.activity_id AND a.publisher_id=p.publisher_id
                WHERE p.product_id=? AND p.status='ON_SALE' AND a.status IN ('PUBLISHED','FINISHED')
                """, rs -> rs.next() ? rs.getLong(1) : null, productId);
    }

    public ProductResponse publicDetail(Long id) {
        var resolved = scope.resolveForPublicRead(id);
        return scope.visible(resolved) ? response(resolved, true) : null;
    }

    public List<ProductMapper.PublicVersion> publicIdsByActivity(Long id) {
        return loadPage(id, 0, null);
    }

    public List<ProductMapper.PublicVersion> publicPage(Long id, long after, int limit) {
        return loadPage(id, after, limit);
    }

    private List<ProductMapper.PublicVersion> loadPage(Long id, long after, Integer limit) {
        var activity = scope.activity(id);
        if (!List.of("PUBLISHED", "FINISHED").contains(activity.getStatus())) return List.of();
        return products.publicVersions(id, after, limit);
    }

    public List<ProductResponse> publicDetails(Long id, List<Long> ids) {
        if (ids.isEmpty()) return List.of();
        if (ids.size() > 100) throw new IllegalArgumentException("At most 100 products per batch");
        var activity = scope.activity(id);
        if (!List.of("PUBLISHED", "FINISHED").contains(activity.getStatus())) return List.of();
        var items = products.publicProducts(id, ids);
        var byProduct = products.activeSkus(ids).stream().collect(java.util.stream.Collectors.groupingBy(
                com.limitactivitysystem.product.model.Sku::productId));
        return items.stream().filter(p -> p.publisherId().equals(activity.getPublisherId()))
                .map(p -> ProductResponse.from(p, byProduct.getOrDefault(p.productId(), List.of()))).toList();
    }

    public List<Long> members(Long id) {
        scope.owned(id, false);
        return products.members(id);
    }

    private ProductResponse response(ProductScopeService.Scope resolved, boolean publiclyVisible) {
        var skus = products.skus(resolved.product().productId());
        return ProductResponse.from(resolved.product(), publiclyVisible
                ? skus.stream().filter(sku -> "ACTIVE".equals(sku.status())).toList()
                : skus);
    }
}
