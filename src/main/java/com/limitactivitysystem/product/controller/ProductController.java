package com.limitactivitysystem.product.controller;

import com.limitactivitysystem.product.dto.*;
import com.limitactivitysystem.product.model.Sku;
import com.limitactivitysystem.product.service.*;
import jakarta.validation.constraints.Positive;
import org.springframework.web.bind.annotation.*;
import java.util.List;

@RestController
public class ProductController {
    private final ProductQueryService queries;private final ProductQualificationService qualification;
    public ProductController(ProductQueryService queries,ProductQualificationService qualification){this.queries=queries;this.qualification=qualification;}
    @GetMapping("/products/{productId}") public ProductResponse get(@PathVariable("productId") @Positive Long productId){return queries.get(productId);}
    @GetMapping("/activities/{activityId}/products")
    public List<ProductResponse> byActivity(@PathVariable("activityId") @Positive Long activityId,
            @RequestParam(name="afterId",required=false) @Positive Long after,
            @RequestParam(name="limit",required=false) @Positive @jakarta.validation.constraints.Max(100) Integer limit) {
        return after == null && limit == null ? queries.byActivity(activityId)
                : queries.page(activityId, after == null ? 0 : after, limit == null ? 50 : limit);
    }
    @GetMapping("/products/{productId}/skus/{skuId}")
    public Sku sku(@PathVariable("productId") @Positive Long productId,@PathVariable("skuId") @Positive Long skuId){return queries.sku(productId,skuId);}
    @GetMapping("/products/{productId}/qualification")
    public QualificationResult qualification(@PathVariable("productId") @Positive Long productId,@RequestParam(required=false) Long userId){
        if(userId!=null){throw new IllegalArgumentException("Qualification only previews the current account");}
        return qualification.previewCurrent(productId);
    }
}
