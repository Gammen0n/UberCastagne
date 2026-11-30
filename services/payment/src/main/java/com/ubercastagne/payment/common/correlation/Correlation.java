package com.ubercastagne.payment.common.correlation;

import java.util.UUID;
import org.slf4j.MDC;

/**
 * Identifiers that follow one request through every service: X-Correlation-Id and the W3C traceparent. They are
 * stored with the work done later (provider operations, callbacks), so the asynchronous part keeps the same ids.
 */
public record Correlation(String id, String traceparent) {

    public static final String MDC_ID = "correlationId";
    public static final String MDC_TRACEPARENT = "traceparent";
    public static final String MDC_TRACE_ID = "traceId";

    /** The identifiers of the current request or job. */
    public static Correlation current() {
        return new Correlation(MDC.get(MDC_ID), MDC.get(MDC_TRACEPARENT));
    }

    /** Fills what is missing, for work that does not come from a request (a scheduled renewal). */
    public Correlation orNew() {
        return new Correlation(id != null ? id : UUID.randomUUID().toString(),
                traceparent != null ? traceparent : TraceParent.start());
    }

    /** Puts the identifiers on every log line written by the current thread. */
    public void applyToLogs() {
        put(MDC_ID, id);
        put(MDC_TRACEPARENT, traceparent);
        put(MDC_TRACE_ID, TraceParent.traceId(traceparent));
    }

    public static void clearLogs() {
        MDC.remove(MDC_ID);
        MDC.remove(MDC_TRACEPARENT);
        MDC.remove(MDC_TRACE_ID);
    }

    private static void put(String key, String value) {
        if (value == null) {
            MDC.remove(key);
        } else {
            MDC.put(key, value);
        }
    }
}
