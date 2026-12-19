package com.limitactivitysystem.ticketorder.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.validation.Validator;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.Mockito.*;

class PaymentPreloaderTest {
    @Test void pingOnlyAndRedisFailureDoesNotBlockStartup() {
        var redis = mock(StringRedisTemplate.class);
        var connection = mock(RedisConnection.class);
        var preloader = new PaymentPreloader(mock(Validator.class), new ObjectMapper(), redis);
        when(redis.execute(org.mockito.ArgumentMatchers.<RedisCallback<String>>any()))
                .thenAnswer(call -> call.<RedisCallback<String>>getArgument(0).doInRedis(connection))
                .thenThrow(new RedisConnectionFailureException("offline"));
        preloader.run(null);
        verify(connection).ping();
        verifyNoMoreInteractions(connection);
        assertThatCode(() -> preloader.run(null)).doesNotThrowAnyException();
        verify(redis, times(2)).execute(org.mockito.ArgumentMatchers.<RedisCallback<String>>any());
        verifyNoMoreInteractions(redis);
    }
}
