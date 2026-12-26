package io.modularmonolith.common.web;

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
        List<ValidationErrorItemDto> items = error instanceof ValidationDomainError validationError
                ? validationError.errors().stream()
                        .map(e -> new ValidationErrorItemDto(e.code(), e.description(), e.type().code()))
                        .toList()
                : null;
        return problem(statusCode(error.type()), typeUri(error.type()), title(error), detail(error), items);
    }

    public static ResponseEntity<Object> problem(int status, String type, String title, String detail) {
        return problem(status, type, title, detail, null);
    }

    private static ResponseEntity<Object> problem(
            int status, String type, String title, String detail, List<ValidationErrorItemDto> errors) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("type", type);
        body.put("title", title);
        body.put("status", status);
        body.put("detail", detail);
        if (errors != null) {
            body.put("errors", errors);
        }
        return ResponseEntity.status(status).contentType(MediaType.APPLICATION_PROBLEM_JSON).body(body);
    }

    /** JSON whatever the {@code Accept} header says, as in every other runtime. */
    public static <T> ResponseEntity<Object> ok(Result<T> result) {
        return result.match(
                value -> ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(value), ApiResults::problem);
    }

    public static ResponseEntity<Object> noContent(Result<Void> result) {
        return result.matchVoid(() -> ResponseEntity.noContent().build(), ApiResults::problem);
    }

    public static ResponseEntity<Object> created(String location, Object payload) {
        return ResponseEntity.created(URI.create(location)).contentType(MediaType.APPLICATION_JSON).body(payload);
    }

    /** A dependency is unreachable right now. */
    public static ResponseEntity<Object> serviceUnavailable(String detail) {
        return problem(503, "https://tools.ietf.org/html/rfc7231#section-6.6.4", "General.ServiceUnavailable", detail);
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
