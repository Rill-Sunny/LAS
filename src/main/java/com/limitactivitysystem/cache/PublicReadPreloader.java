package com.limitactivitysystem.cache;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.limitactivitysystem.activity.controller.ActivityQueryController;
import com.limitactivitysystem.activity.dto.ActivityResponse;
import com.limitactivitysystem.product.controller.ProductController;
import com.limitactivitysystem.product.dto.ProductResponse;
import com.limitactivitysystem.product.service.ProductQueryService;
import jakarta.validation.Validator;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/** Resolve metadata only. Startup does not read the database or populate Redis. */
@Component
@ConditionalOnProperty(name = "cache.preload", havingValue = "true", matchIfMissing = true)
public record PublicReadPreloader(Validator validator, ObjectMapper json) implements ApplicationRunner {
    @Override
    public void run(ApplicationArguments args) {
        validator.getConstraintsForClass(ActivityQueryController.class);
        validator.getConstraintsForClass(ProductController.class);
        validator.getConstraintsForClass(ProductQueryService.class);
        for (var type : new Class<?>[]{ActivityResponse.class, ProductResponse.class}) {
            json.readerFor(type);
            json.writerFor(type);
        }
    }
}
