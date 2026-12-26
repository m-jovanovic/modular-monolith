package io.modularmonolith.common;

import io.modularmonolith.common.domain.DomainError;

public final class AppException extends RuntimeException {
    public AppException(String requestName, DomainError error) {
        super("Application operation '" + requestName + "' failed with error " + error);
    }
}
