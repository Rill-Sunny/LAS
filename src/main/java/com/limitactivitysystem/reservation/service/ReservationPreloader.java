package com.limitactivitysystem.reservation.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.limitactivitysystem.activity.mapper.ActivitySessionMapper;
import com.limitactivitysystem.reservation.controller.ReservationController;
import com.limitactivitysystem.reservation.dto.ReservationResponse;
import com.limitactivitysystem.reservation.mapper.FreeReservationMapper;
import jakarta.validation.Validator;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/** Resolve shared metadata before serving a burst. Never create an account or reserve a slot. */
@Component
@ConditionalOnProperty(name = "reservation.preload", havingValue = "true")
public class ReservationPreloader implements ApplicationRunner {
    private final Validator validator;
    private final ObjectMapper json;
    private final ActivitySessionMapper sessions;
    private final FreeReservationMapper reservations;

    public ReservationPreloader(Validator validator, ObjectMapper json, ActivitySessionMapper sessions,
                                FreeReservationMapper reservations) {
        this.validator = validator;
        this.json = json;
        this.sessions = sessions;
        this.reservations = reservations;
    }

    @Override
    @Transactional(readOnly = true)
    public void run(ApplicationArguments args) {
        validator.getConstraintsForClass(ReservationController.class);
        validator.getConstraintsForClass(FreeReservationService.class);
        json.writerFor(ReservationResponse.class);
        // Prime the transaction, MyBatis parameter binding and database time mapping, without row locks.
        sessions.findById(0L);
        reservations.currentTime();
    }
}
