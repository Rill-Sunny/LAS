package com.limitactivitysystem.product.service;

import com.limitactivitysystem.cache.CacheAsideService;
import com.limitactivitysystem.product.dto.ProductResponse;
import com.limitactivitysystem.product.exception.ProductException;
import com.limitactivitysystem.product.model.Sku;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionException;
import org.springframework.validation.annotation.Validated;

import com.limitactivitysystem.product.mapper.ProductMapper;
import java.util.*;
import java.util.function.Supplier;

import static com.limitactivitysystem.product.exception.ProductErrorCode.PRODUCT_NOT_FOUND;
import static com.limitactivitysystem.product.exception.ProductErrorCode.PRODUCT_VISIBILITY_UNAVAILABLE;
import static com.limitactivitysystem.product.exception.ProductErrorCode.SKU_NOT_FOUND;

@Service
@Validated
public class ProductQueryService {
    private final ProductQueryTransactionService database;
    private final CacheAsideService cache;
    @org.springframework.beans.factory.annotation.Value("${cache.product.bypass:false}")
    private boolean bypassCache;

    public ProductQueryService(ProductQueryTransactionService database, CacheAsideService cache) {
        this.database = database;
        this.cache = cache;
    }

    public ProductResponse own(@NotNull @Positive Long id) {
        return database.own(id);
    }

    public List<ProductResponse> ownList() {
        return database.ownList();
    }

    public ProductResponse get(@NotNull @Positive Long id) {
        return publicRead(() -> {
            Long activityId = database.publicActivityId(id);
            if (activityId == null) throw missing();
            return detail(id, activityId);
        });
    }

    public List<ProductResponse> byActivity(@NotNull @Positive Long id) {
        return publicRead(() -> list(id, database.publicIdsByActivity(id)));
    }

    public List<ProductResponse> page(@NotNull @Positive Long id, long after, int limit) {
        return publicRead(() -> list(id, database.publicPage(id, after, limit)));
    }

    private List<ProductResponse> list(Long activity, List<ProductMapper.PublicVersion> rows) {
        var result = new ArrayList<ProductResponse>(rows.size());
        for (int start = 0; start < rows.size(); start += 100) {
            var batch = rows.subList(start, Math.min(start + 100, rows.size()));
            Map<String, Long> versions = new LinkedHashMap<>();
            batch.forEach(r -> versions.put("las:product:" + r.id(), r.generation()));
            Map<String, ProductResponse> hits = bypassCache ? Map.of() : cache.readMany(versions, ProductResponse.class);
            var missingIds = batch.stream().map(ProductMapper.PublicVersion::id)
                    .filter(id -> !hits.containsKey("las:product:" + id)).toList();
            var details = new HashMap<>(hits);
            if (!missingIds.isEmpty()) {
                cache.loadBatch(() -> database.publicDetails(activity, missingIds)).forEach(p -> details.put("las:product:" + p.productId(), p));
            }
            for (var row : batch) {
                result.add(verify(details.get("las:product:" + row.id()), row.id(), activity));
            }
        }
        return List.copyOf(result);
    }

    private ProductResponse detail(Long id, Long activityId) {
        var result = cache.get("las:product:" + id, ProductResponse.class,
                () -> database.publicDetail(id), bypassCache);
        return verify(result, id, activityId);
    }

    private ProductResponse verify(ProductResponse result, Long id, Long activityId) {
        if (result == null || !id.equals(result.productId()) || !activityId.equals(result.activityId())
                || !"ON_SALE".equals(result.status())) throw missing();
        return result;
    }

    private static ProductException missing() {
        return new ProductException(PRODUCT_NOT_FOUND, "Product is not publicly on sale");
    }

    private static <T> T publicRead(Supplier<T> read) {
        try {
            return read.get();
        } catch (DataAccessException | TransactionException unavailable) {
            throw new ProductException(PRODUCT_VISIBILITY_UNAVAILABLE,
                    "Product visibility cannot be verified at this time", unavailable);
        }
    }

    public Sku sku(@NotNull @Positive Long id, @NotNull @Positive Long skuId) {
        return get(id).skus().stream().filter(sku -> skuId.equals(sku.skuId())).findFirst()
                .orElseThrow(() -> new ProductException(SKU_NOT_FOUND, "SKU not found in this product"));
    }

    public List<Long> members(@NotNull @Positive Long id) {
        return database.members(id);
    }
}
