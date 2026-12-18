package com.limitactivitysystem.cache;

import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice
public class CacheExceptionHandler {
    @ExceptionHandler(CacheBackendBusyException.class)
    public ResponseEntity<ProblemDetail> busy() {
        var detail = ProblemDetail.forStatusAndDetail(HttpStatus.SERVICE_UNAVAILABLE, "Retry this read later");
        detail.setProperty("code", "CACHE_BACKEND_BUSY");
        return ResponseEntity.status(503).header("Retry-After", "1").body(detail);
    }
}
