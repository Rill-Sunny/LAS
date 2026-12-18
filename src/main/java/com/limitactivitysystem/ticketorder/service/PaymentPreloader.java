package com.limitactivitysystem.ticketorder.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.limitactivitysystem.ticketorder.controller.TicketOrderController;
import com.limitactivitysystem.ticketorder.dto.TicketPaymentResponse;
import com.limitactivitysystem.ticketorder.dto.TicketResponse;
import jakarta.validation.Validator;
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

    public PaymentPreloader(Validator validator, ObjectMapper json) {
        this.validator = validator;
        this.json = json;
    }

    @Override
    public void run(ApplicationArguments args) {
        validator.getConstraintsForClass(TicketOrderController.class);
        validator.getConstraintsForClass(TicketPaymentService.class);
        validator.getConstraintsForClass(TicketPaymentTransactionService.class);
        validator.getConstraintsForClass(TicketPaymentResourceService.class);
        json.writerFor(TicketResponse.class);
        json.writerFor(TicketPaymentResponse.class);
        json.writerFor(ProblemDetail.class);
    }
}
