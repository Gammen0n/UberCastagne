package com.ubercastagne.payment.common.error;

import com.ubercastagne.payment.common.correlation.CorrelationFilter;
import java.net.URI;
import org.slf4j.MDC;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ProblemDetail;

/** RFC 9457 errors as described in SAD section 3.1. */
public final class Problems {

    private static final String TYPE_BASE = "https://castagne.local/errors/";

    private Problems() {
    }

    public static ProblemDetail of(HttpStatusCode status, String slug, String title, String detail) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(status, detail);
        problem.setType(URI.create(TYPE_BASE + slug));
        problem.setTitle(title);
        problem.setProperty("correlationId", MDC.get(CorrelationFilter.MDC_KEY));
        return problem;
    }

    public static ApiException badRequest(String slug, String title, String detail) {
        return new ApiException(HttpStatus.BAD_REQUEST, slug, title, detail);
    }

    public static ApiException notFound() {
        return new ApiException(HttpStatus.NOT_FOUND, "payment-not-found", "Payment not found",
                "No payment matches this id.");
    }

    public static ApiException wrongState(String detail) {
        return new ApiException(HttpStatus.CONFLICT, "wrong-state", "Operation not allowed in this state", detail);
    }
}
