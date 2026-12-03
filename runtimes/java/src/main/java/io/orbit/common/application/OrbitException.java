package io.orbit.common.application;

import io.orbit.common.domain.DomainError;

public final class OrbitException extends RuntimeException {
    private final String requestName;
    private final DomainError error;

    public OrbitException(String requestName, DomainError error) {
        super("Application operation '" + requestName + "' failed with error " + error);
        this.requestName = requestName;
        this.error = error;
    }

    public String requestName() {
        return requestName;
    }

    public DomainError error() {
        return error;
    }
}
