package com.limitactivitysystem.cache;

public class CacheBackendBusyException extends RuntimeException {
    public CacheBackendBusyException() {
        super("Cache origin capacity exhausted");
    }
}
