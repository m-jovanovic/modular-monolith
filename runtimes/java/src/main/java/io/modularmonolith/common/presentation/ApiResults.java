package io.modularmonolith.common.presentation;

import io.modularmonolith.common.domain.DomainError;
import io.modularmonolith.common.domain.ErrorType;
import io.modularmonolith.common.domain.Result;
import io.modularmonolith.common.domain.ValidationDomainError;
import java.net.URI;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

public final class ApiResults {
    public record ValidationErrorItemDto(String code, String description, int type) {
    }

    private ApiResults() {
    }

    public static ResponseEntity<Object> problem(Result<?> result) {
        if (result.isSuccess()) {
            throw new IllegalArgumentException("Cannot convert a successful result into a problem response.");
        }
        return problem(result.error());
    }

    public static ResponseEntity<Object> problem(DomainError error) {
        int status = statusCode(error.type());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("type", typeUri(error.type()));
        body.put("title", title(error));
        body.put("status", status);
        body.put("detail", detail(error));

        if (error instanceof ValidationDomainError validationError) {
            List<ValidationErrorItemDto> items = validationError.errors().stream()
                    .map(e -> new ValidationErrorItemDto(e.code(), e.description(), e.type().code()))
                    .toList();
            body.put("errors", items);
        }

        return ResponseEntity.status(status)
                .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .body(body);
    }

    public static <T> ResponseEntity<Object> ok(Result<T> result) {
        return result.match(ResponseEntity::ok, ApiResults::problem);
    }

    public static ResponseEntity<Object> noContent(Result<Void> result) {
        return result.matchVoid(() -> ResponseEntity.noContent().build(), ApiResults::problem);
    }

    public static ResponseEntity<Object> created(String location, Object payload) {
        return ResponseEntity.created(URI.create(location)).body(payload);
    }

    private static String title(DomainError error) {
        return switch (error.type()) {
            case VALIDATION, PROBLEM, NOT_FOUND, CONFLICT -> error.code();
            case FAILURE -> "Server failure";
        };
    }

    private static String detail(DomainError error) {
        return switch (error.type()) {
            case VALIDATION, PROBLEM, NOT_FOUND, CONFLICT -> error.description();
            case FAILURE -> "An unexpected error occurred.";
        };
    }

    private static String typeUri(ErrorType type) {
        return switch (type) {
            case VALIDATION, PROBLEM -> "https://tools.ietf.org/html/rfc7231#section-6.5.1";
            case NOT_FOUND -> "https://tools.ietf.org/html/rfc7231#section-6.5.4";
            case CONFLICT -> "https://tools.ietf.org/html/rfc7231#section-6.5.8";
            case FAILURE -> "https://tools.ietf.org/html/rfc7231#section-6.6.1";
        };
    }

    private static int statusCode(ErrorType type) {
        return switch (type) {
            case VALIDATION, PROBLEM -> 400;
            case NOT_FOUND -> 404;
            case CONFLICT -> 409;
            case FAILURE -> 500;
        };
    }
}
