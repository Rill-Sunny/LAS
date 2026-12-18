package com.limitactivitysystem.reservation.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.limitactivitysystem.activity.mapper.ActivitySessionMapper;
import com.limitactivitysystem.reservation.controller.ReservationController;
import com.limitactivitysystem.reservation.dto.ReservationResponse;
import com.limitactivitysystem.reservation.mapper.FreeReservationMapper;
import jakarta.validation.Validator;
import org.junit.jupiter.api.Test;
import org.springframework.boot.DefaultApplicationArguments;

import static org.mockito.Mockito.*;

class ReservationPreloaderTest {
    @Test
    void onlyResolvesMetadataAndNonlockingReads() {
        var validator = mock(Validator.class);
        var json = mock(ObjectMapper.class);
        var sessions = mock(ActivitySessionMapper.class);
        var reservations = mock(FreeReservationMapper.class);
        new ReservationPreloader(validator, json, sessions, reservations).run(new DefaultApplicationArguments());
        verify(validator).getConstraintsForClass(ReservationController.class);
        verify(validator).getConstraintsForClass(FreeReservationService.class);
        verify(json).writerFor(ReservationResponse.class);
        verify(sessions).findById(0L);
        verify(reservations).currentTime();
        verifyNoMoreInteractions(validator, json, sessions, reservations);
    }
}
