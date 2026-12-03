package com.ubercastagne.readapi;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.web.ErrorResponseException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice
public class ReadApiErrors {
    private static final Logger LOG = LoggerFactory.getLogger(ReadApiErrors.class);

    public static ErrorResponseException invalid(String parameter, String detail) {
        return new ErrorResponseException(HttpStatus.BAD_REQUEST,
                problem(HttpStatus.BAD_REQUEST, "Invalid " + parameter, detail), null);
    }

    public static ErrorResponseException notFound(String resource) {
        return new ErrorResponseException(HttpStatus.NOT_FOUND,
                problem(HttpStatus.NOT_FOUND, resource + " not found",
                        "No " + resource.toLowerCase(java.util.Locale.ROOT) + " matches this id."), null);
    }

    @ExceptionHandler(DataAccessException.class)
    ProblemDetail databaseError(DataAccessException exception) {
        LOG.error("Read query failed", exception);
        return problem(HttpStatus.INTERNAL_SERVER_ERROR, "Internal error",
                "Something went wrong. Please try again later.");
    }

    private static ProblemDetail problem(HttpStatus status, String title, String detail) {
        var problem = ProblemDetail.forStatusAndDetail(status, detail);
        problem.setTitle(title);
        return problem;
    }
}
