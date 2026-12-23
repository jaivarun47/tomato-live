package com.tomato.live.web;

import java.util.List;
import org.springframework.http.HttpStatusCode;

public record ApiError(int status, String code, String message, String path, List<Violation> violations) {

    public record Violation(String field, String message) {
    }

    public static ApiError forStatus(HttpStatusCode status, String path) {
        return switch (status.value()) {
            case 400 -> of(status, "INVALID_REQUEST", "The request is invalid.", path);
            case 401 -> of(status, "UNAUTHORIZED", "A valid bearer token is required.", path);
            case 403 -> of(status, "FORBIDDEN", "You do not have permission to perform this action.", path);
            case 404 -> of(status, "NOT_FOUND", "The requested resource was not found.", path);
            case 405 -> of(status, "METHOD_NOT_ALLOWED", "The HTTP method is not supported for this resource.", path);
            case 406 -> of(status, "NOT_ACCEPTABLE", "The requested response format is unavailable.", path);
            case 415 -> of(status, "UNSUPPORTED_MEDIA_TYPE", "The request must use a supported content type.", path);
            default -> of(status, status.is5xxServerError() ? "INTERNAL_ERROR" : "REQUEST_FAILED",
                    status.is5xxServerError() ? "The request could not be completed." : "The request was rejected.", path);
        };
    }

    static ApiError of(HttpStatusCode status, String code, String message, String path) {
        return new ApiError(status.value(), code, message, path, List.of());
    }
}
