package com.tomato.live.web;

import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.ServletWebRequest;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

@RestControllerAdvice
class ApiExceptionHandler extends ResponseEntityExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(ApiExceptionHandler.class);
    private static final Pattern CAMEL_CASE_BOUNDARY = Pattern.compile("([a-z0-9])([A-Z])");

    @Override
    protected ResponseEntity<Object> handleExceptionInternal(
            Exception exception, Object body, HttpHeaders headers, HttpStatusCode status, WebRequest request) {
        String path = ((ServletWebRequest) request).getRequest().getRequestURI();
        ApiError error = ApiError.forStatus(status, path);

        if (exception instanceof MethodArgumentNotValidException validation) {
            List<ApiError.Violation> violations = validation.getBindingResult().getFieldErrors().stream()
                    .map(field -> new ApiError.Violation(
                            CAMEL_CASE_BOUNDARY.matcher(field.getField()).replaceAll("$1_$2").toLowerCase(Locale.ROOT),
                            field.getDefaultMessage()))
                    .toList();
            error = new ApiError(status.value(), "VALIDATION_FAILED", "Request fields failed validation.", path, violations);
        } else if (exception instanceof HttpMessageNotReadableException) {
            error = ApiError.of(status, "MALFORMED_JSON", "Request body must be valid JSON with the expected field types.", path);
        } else if (status.is5xxServerError()) {
            log.error("Request processing failed", exception);
        }

        HttpHeaders responseHeaders = new HttpHeaders();
        responseHeaders.putAll(headers);
        responseHeaders.setContentType(MediaType.APPLICATION_JSON);
        return super.handleExceptionInternal(exception, error, responseHeaders, status, request);
    }

    @ExceptionHandler(AccessDeniedException.class)
    ResponseEntity<ApiError> denied(HttpServletRequest request) {
        return error(HttpStatus.FORBIDDEN, request);
    }

    @ExceptionHandler(ApiException.class)
    ResponseEntity<ApiError> applicationError(ApiException exception, HttpServletRequest request) {
        ApiError body = ApiError.of(exception.status(), exception.code(), exception.getMessage(), request.getRequestURI());
        return ResponseEntity.status(exception.status()).contentType(MediaType.APPLICATION_JSON).body(body);
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<ApiError> unexpected(Exception exception, HttpServletRequest request) {
        log.error("Request processing failed", exception);
        return error(HttpStatus.INTERNAL_SERVER_ERROR, request);
    }

    private static ResponseEntity<ApiError> error(HttpStatus status, HttpServletRequest request) {
        return ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON)
                .body(ApiError.forStatus(status, request.getRequestURI()));
    }
}
