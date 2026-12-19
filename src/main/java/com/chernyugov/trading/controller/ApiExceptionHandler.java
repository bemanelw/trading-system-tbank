package com.chernyugov.trading.controller;

import com.chernyugov.trading.dto.ApiErrorDto;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.async.AsyncRequestTimeoutException;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import java.io.IOException;

@RestControllerAdvice
final class ApiExceptionHandler {
    private static final Logger LOG = LoggerFactory.getLogger(ApiExceptionHandler.class);

    @ExceptionHandler(IllegalArgumentException.class)
    ResponseEntity<ApiErrorDto> invalidArgument(IllegalArgumentException e) {
        return error(HttpStatus.BAD_REQUEST, e.getMessage() == null ? "Проверьте параметры запроса" : e.getMessage());
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    ResponseEntity<ApiErrorDto> invalidBody() {
        return error(HttpStatus.BAD_REQUEST, "Проверьте параметры запроса");
    }

    @ExceptionHandler(IllegalStateException.class)
    ResponseEntity<ApiErrorDto> conflict(IllegalStateException e) {
        return error(HttpStatus.CONFLICT, e.getMessage());
    }

    @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
    ResponseEntity<ApiErrorDto> unsupportedBody() {
        return error(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "Ожидается JSON");
    }

    @ExceptionHandler(NoResourceFoundException.class)
    ResponseEntity<ApiErrorDto> notFound() {
        return error(HttpStatus.NOT_FOUND, "Страница не найдена");
    }

    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    ResponseEntity<ApiErrorDto> unsupportedMethod() {
        return error(HttpStatus.METHOD_NOT_ALLOWED, "Метод запроса недоступен");
    }

    @ExceptionHandler(ResponseStatusException.class)
    ResponseEntity<ApiErrorDto> requestFailed(ResponseStatusException e) {
        return ResponseEntity.status(e.getStatusCode()).contentType(MediaType.APPLICATION_JSON)
                .body(new ApiErrorDto(e.getReason()));
    }

    @ExceptionHandler(AsyncRequestTimeoutException.class)
    void streamEnded(HttpServletResponse response) {
        if (!response.isCommitted()) {
            response.setStatus(HttpStatus.SERVICE_UNAVAILABLE.value());
        }
    }

    @ExceptionHandler({IOException.class, RuntimeException.class})
    ResponseEntity<ApiErrorDto> unavailable(Exception e) {
        LOG.warn("Dashboard request failed: {}", e.getClass().getSimpleName());
        return error(HttpStatus.SERVICE_UNAVAILABLE, "Команда временно недоступна");
    }

    private static ResponseEntity<ApiErrorDto> error(HttpStatus status, String message) {
        return ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON).body(new ApiErrorDto(message));
    }
}
