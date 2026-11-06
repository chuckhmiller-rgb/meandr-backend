/*
 * Click nbfs://nbhost/SystemFileSystem/Templates/Licenses/license-default.txt to change this license
 * Click nbfs://nbhost/SystemFileSystem/Templates/Classes/Class.java to edit this template
 */
package com.meandr.meandrDataServices.exception;

import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.async.AsyncRequestNotUsableException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

/**
 *
 * @author chuck
 */
@RestControllerAdvice
@ControllerAdvice
@Slf4j
public class GlobalExceptionHandler {

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<Map<String, String>> handleResponseStatus(ResponseStatusException ex) {
        log.info("{} {}", ex.getStatusCode(), ex.getReason() != null ? ex.getReason() : "");
        String message = ex.getReason() != null ? ex.getReason() : ex.getStatusCode().toString();
        return ResponseEntity.status(ex.getStatusCode()).body(Map.of("message", message));
    }

    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public ResponseEntity<Map<String, String>> handleBadArgument(MethodArgumentTypeMismatchException ex) {
        log.warn("Bad value for parameter '{}'", ex.getName());
        return ResponseEntity.badRequest().body(Map.of("message", "Invalid value for " + ex.getName()));
    }

    @ExceptionHandler(AsyncRequestNotUsableException.class)
    public void handleClientGone(AsyncRequestNotUsableException ex) {
        log.debug("Client closed the connection before the response finished");
    }

// existing catch-all stays last and keeps the stack trace:
// log.error("An unexpected error occurred", ex);
    @ExceptionHandler(RouteNotFoundException.class)
    public ResponseEntity<Object> handleRouteNotFound(RouteNotFoundException ex) {
        Map<String, Object> body = new HashMap<>();
        body.put("timestamp", LocalDateTime.now());
        body.put("message", ex.getMessage());
        body.put("status", HttpStatus.NOT_FOUND.value());
        //log.error("An unexpected error occurred", ex.getCause().getMessage() + Arrays.toString(ex.getStackTrace()));
        log.error("An unexpected error occurred", ex);
        return new ResponseEntity<>(body, HttpStatus.NOT_FOUND);
    }

    // Catch-all for database errors or parsing errors during saveRoute
    @ExceptionHandler(Exception.class)
    public ResponseEntity<Object> handleGeneralException(Exception ex) {
        Map<String, Object> body = new HashMap<>();
        body.put("message", "An unexpected error occurred");
        body.put("status", HttpStatus.INTERNAL_SERVER_ERROR.value());
        log.error("An unexpected error occurred", ex);
        //log.error("An unexpected error occurred", ex.getCause().getMessage() + Arrays.toString(ex.getStackTrace()));

        return new ResponseEntity<>(body, HttpStatus.INTERNAL_SERVER_ERROR);
    }

    @ExceptionHandler(NoResourceFoundException.class)
    public ResponseEntity<String> handleNotFound(NoResourceFoundException ex) {
        // Just log a tiny warning instead of the whole stack trace
        log.error("An unexpected error occurred", ex);
        //log.error("An unexpected error occurred", ex.getCause().getMessage() + Arrays.toString(ex.getStackTrace()));
        return ResponseEntity.status(HttpStatus.NOT_FOUND).body("Resource not found");
    }

    /*@ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public ResponseEntity<Map<String, String>> handleBadArgument(MethodArgumentTypeMismatchException ex) {
        return ResponseEntity.badRequest()
                .body(Map.of("message", "Invalid value for " + ex.getName()));
    }*/

}
