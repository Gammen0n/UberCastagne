package com.ubercastagne.payment.common.correlation;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.Test;

/** W3C traceparent, version 00 (https://www.w3.org/TR/trace-context/). */
class TraceParentTest {

    private static final String FORMAT = "00-[0-9a-f]{32}-[0-9a-f]{16}-[0-9a-f]{2}";
    private static final String TRACE = "4bf92f3577b34da6a3ce929d0e0e4736";
    private static final String SPAN = "00f067aa0ba902b7";
    private static final String CALLER = "00-" + TRACE + "-" + SPAN + "-01";

    @Test
    void aValidHeaderKeepsTheTraceAndTheFlagsWithANewSpan() {
        String ours = TraceParent.continueOrStart(CALLER);

        assertThat(ours).matches(FORMAT).startsWith("00-" + TRACE + "-").endsWith("-01").doesNotContain(SPAN);
    }

    @Test
    void theNotSampledFlagIsKept() {
        assertThat(TraceParent.continueOrStart("00-" + TRACE + "-" + SPAN + "-00")).endsWith("-00");
    }

    @Test
    void eachOutgoingCallGetsItsOwnSpan() {
        String first = TraceParent.child(CALLER);
        String second = TraceParent.child(CALLER);

        assertThat(TraceParent.traceId(first)).isEqualTo(TRACE).isEqualTo(TraceParent.traceId(second));
        assertThat(first).isNotEqualTo(second);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {
        "garbage",
        "01-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01",      // unknown version
        "00-00000000000000000000000000000000-00f067aa0ba902b7-01",      // invalid trace id (all zeros)
        "00-4bf92f3577b34da6a3ce929d0e0e4736-0000000000000000-01",      // invalid span id (all zeros)
        "00-4BF92F3577B34DA6A3CE929D0E0E4736-00f067aa0ba902b7-01",      // upper case is not allowed
        "00-4bf92f3577b34da6a3ce929d0e0e47-00f067aa0ba902b7-01",        // trace id too short
    })
    void anInvalidHeaderStartsANewTrace(String received) {
        String started = TraceParent.continueOrStart(received);

        assertThat(started).matches(FORMAT).endsWith("-01");
        assertThat(TraceParent.traceId(started)).isNotEqualTo(TRACE).doesNotContain("00000000000000000000000000000000");
        assertThat(TraceParent.traceId(received)).isNull();
    }

    @Test
    void twoNewTracesAreDifferent() {
        assertThat(TraceParent.traceId(TraceParent.start())).isNotEqualTo(TraceParent.traceId(TraceParent.start()));
    }

    @Test
    void surroundingSpacesAreTolerated() {
        assertThat(TraceParent.traceId("  " + CALLER + " ")).isEqualTo(TRACE);
    }
}
