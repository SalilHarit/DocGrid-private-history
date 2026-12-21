package com.codeforgelabs.docgrid.document.api;

import com.codeforgelabs.docgrid.processing.ProcessingFailure;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Lazy;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.HandlerExceptionResolver;
import org.springframework.web.servlet.ModelAndView;

@ControllerAdvice
@Profile("dev")
public class ProcessingFailureHttpAdapter {

    private final HandlerExceptionResolver resolver;

    public ProcessingFailureHttpAdapter(
            @Lazy
            @Qualifier("handlerExceptionResolver")
            HandlerExceptionResolver resolver) {

        this.resolver = resolver;
    }

    public static HttpStatus statusFor(ProcessingFailure.Code code) {
        return switch (code) {
            case VERSION_NOT_FOUND ->
                    HttpStatus.NOT_FOUND;

            case INPUT_LIMIT_EXCEEDED,
                 PROCESSING_LIMIT_EXCEEDED,
                 INVALID_PDF,
                 PROCESSING_IO_FAILURE ->
                    HttpStatus.UNPROCESSABLE_CONTENT;

            case STORAGE_UNAVAILABLE,
                 DATABASE_UNAVAILABLE,
                 CAPACITY_UNAVAILABLE ->
                    HttpStatus.SERVICE_UNAVAILABLE;

            case CONTENT_INTEGRITY_FAILURE,
                 INTERNAL_ERROR ->
                    HttpStatus.INTERNAL_SERVER_ERROR;
        };
    }

    @ExceptionHandler(ProcessingFailure.class)
    public ModelAndView handle(
            ProcessingFailure failure,
            HttpServletRequest request,
            HttpServletResponse response) {

        var mapped = new ResponseStatusException(
                statusFor(failure.code()),
                failure.getMessage(),
                failure);

        var resolved = resolver.resolveException(
                request, response, null, mapped);

        if (resolved == null) {
            throw mapped;
        }

        return resolved;
    }
}
