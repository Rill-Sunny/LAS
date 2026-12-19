package com.limitactivitysystem.ticketorder.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.limitactivitysystem.product.controller.ProductOrderController;
import com.limitactivitysystem.product.dto.ProductOrderResponse;
import com.limitactivitysystem.product.service.ProductPaymentService;
import com.limitactivitysystem.product.service.ProductPaymentTransactionService;
import com.limitactivitysystem.ticketorder.controller.TicketOrderController;
import com.limitactivitysystem.ticketorder.dto.TicketPaymentResponse;
import com.limitactivitysystem.ticketorder.dto.TicketResponse;
import jakarta.validation.Validator;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ProblemDetail;
import org.springframework.stereotype.Component;

/** Prepare both success and business-rejection metadata before accepting a burst. */
@Component
@ConditionalOnProperty(name = "payment.preload", havingValue = "true")
public class PaymentPreloader implements ApplicationRunner {
    private final Validator validator;
    private final ObjectMapper json;
    private final StringRedisTemplate redis;

    public PaymentPreloader(Validator validator, ObjectMapper json, StringRedisTemplate redis) {
        this.validator = validator;
        this.json = json;
        this.redis = redis;
    }

    @Override
    public void run(ApplicationArguments args) {
        validator.getConstraintsForClass(TicketOrderController.class);
        validator.getConstraintsForClass(TicketPaymentService.class);
        validator.getConstraintsForClass(TicketPaymentTransactionService.class);
        validator.getConstraintsForClass(TicketPaymentResourceService.class);
        validator.getConstraintsForClass(ProductOrderController.class);
        validator.getConstraintsForClass(ProductPaymentService.class);
        validator.getConstraintsForClass(ProductPaymentTransactionService.class);
        json.writerFor(ProductOrderResponse.class);
        json.writerFor(ProductOrderResponse.Item.class);
        json.writerFor(TicketResponse.class);
        json.writerFor(TicketPaymentResponse.class);
        json.writerFor(ProblemDetail.class);

        // Readiness deliberately excludes Redis. Open the shared connection once before
        // traffic arrives without touching a lease, a rate counter or any business data.
        try {
            redis.execute((RedisCallback<String>) connection -> connection.ping());
        } catch (DataAccessException unavailable) {
            LoggerFactory.getLogger(PaymentPreloader.class).warn(
                    "Payment cache warm-up skipped: {}", unavailable.getClass().getSimpleName());
        }
    }
}
