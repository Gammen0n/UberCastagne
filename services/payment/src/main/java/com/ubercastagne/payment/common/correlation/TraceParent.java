package com.ubercastagne.payment.common.correlation;

import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * W3C Trace Context {@code traceparent} header, version 00. The header is only propagated: there is no tracing backend
 * (SAD section 4.1), but the trace id ties the logs of every service together and a backend can be added later.
 */
public final class TraceParent {

    public static final String HEADER = "traceparent";

    private static final Pattern FORMAT = Pattern.compile("00-([0-9a-f]{32})-([0-9a-f]{16})-([0-9a-f]{2})");
    private static final String INVALID_TRACE_ID = "0".repeat(32);
    private static final String INVALID_SPAN_ID = "0".repeat(16);
    private static final String SAMPLED = "01";
    private static final SecureRandom RANDOM = new SecureRandom();

    private TraceParent() {
    }

    /** Context of this service for a request: the caller's trace with a span of our own, or a new trace. */
    public static String continueOrStart(String received) {
        Matcher matcher = parse(received);
        return matcher == null ? start() : format(matcher.group(1), matcher.group(3));
    }

    /** Header for an outgoing call: same trace, new span. Starts a trace when there is no valid parent. */
    public static String child(String parent) {
        return continueOrStart(parent);
    }

    public static String start() {
        return format(randomHex(16), SAMPLED);
    }

    /** The trace id, or null for a malformed header. */
    public static String traceId(String traceparent) {
        Matcher matcher = parse(traceparent);
        return matcher == null ? null : matcher.group(1);
    }

    private static Matcher parse(String value) {
        if (value == null) {
            return null;
        }
        Matcher matcher = FORMAT.matcher(value.trim());
        boolean valid = matcher.matches()
                && !INVALID_TRACE_ID.equals(matcher.group(1))
                && !INVALID_SPAN_ID.equals(matcher.group(2));
        return valid ? matcher : null;
    }

    private static String format(String traceId, String flags) {
        return "00-" + traceId + "-" + randomHex(8) + "-" + flags;
    }

    private static String randomHex(int bytes) {
        byte[] value = new byte[bytes];
        RANDOM.nextBytes(value);
        return HexFormat.of().formatHex(value);
    }
}
