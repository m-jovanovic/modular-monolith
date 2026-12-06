package io.modularmonolith.common.presentation;

import io.modularmonolith.common.domain.DomainError;
import jakarta.servlet.http.HttpServletRequest;
import java.util.LinkedHashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

@RestControllerAdvice
public final class GlobalRestExceptionHandler {
    private static final Logger LOG = LoggerFactory.getLogger(GlobalRestExceptionHandler.class);

    @ExceptionHandler({
        HttpMessageNotReadableException.class,
        MethodArgumentTypeMismatchException.class,
        MissingServletRequestParameterException.class,
        IllegalArgumentException.class
    })
    public ResponseEntity<Object> handleBadRequest(Exception ex) {
        String detail = ex.getMessage() != null ? ex.getMessage() : "Malformed request payload or parameter.";
        return ApiResults.problem(DomainError.problem("General.BadRequest", detail));
    }

    @ExceptionHandler(NoResourceFoundException.class)
    public ResponseEntity<Object> handleNotFound(NoResourceFoundException ex) {
        return ApiResults.problem(DomainError.notFound("General.NotFound", ex.getMessage()));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Object> handleUnexpected(Exception ex, HttpServletRequest request) {
        LOG.error("Unhandled exception occurred on {} {}", request.getMethod(), request.getRequestURI(), ex);
        Map<String, Object> problem = new LinkedHashMap<>();
        problem.put("type", "https://datatracker.ietf.org/doc/html/rfc9110#section-15.6.1");
        problem.put("title", "Server failure");
        problem.put("status", 500);
        problem.put("detail", "An unexpected error occurred while processing your request.");
        return ResponseEntity.status(500)
                .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .body(problem);
    }
}
