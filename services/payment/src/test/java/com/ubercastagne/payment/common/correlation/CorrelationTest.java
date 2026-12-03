package com.ubercastagne.payment.common.correlation;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;

class CorrelationTest {

    private static final String TRACEPARENT = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01";

    @AfterEach
    void clear() {
        MDC.clear();
    }

    @Test
    void identifiersGoOnTheLogsAndComeBack() {
        new Correlation("corr-1", TRACEPARENT).applyToLogs();

        assertThat(MDC.get(Correlation.MDC_ID)).isEqualTo("corr-1");
        assertThat(MDC.get(Correlation.MDC_TRACE_ID)).isEqualTo("4bf92f3577b34da6a3ce929d0e0e4736");
        assertThat(Correlation.current()).isEqualTo(new Correlation("corr-1", TRACEPARENT));
    }

    @Test
    void clearingRemovesOnlyTheCorrelationKeys() {
        MDC.put("orderId", "o-1");
        new Correlation("corr-1", TRACEPARENT).applyToLogs();

        Correlation.clearLogs();

        assertThat(Correlation.current()).isEqualTo(new Correlation(null, null));
        assertThat(MDC.get(Correlation.MDC_TRACE_ID)).isNull();
        assertThat(MDC.get("orderId")).isEqualTo("o-1");
    }

    @Test
    void workWithoutARequestGetsIdentifiersOfItsOwn() {
        Correlation filled = new Correlation(null, null).orNew();

        assertThat(filled.id()).isNotBlank();
        assertThat(TraceParent.traceId(filled.traceparent())).isNotNull();
    }

    @Test
    void existingIdentifiersAreKept() {
        Correlation correlation = new Correlation("corr-1", TRACEPARENT);

        assertThat(correlation.orNew()).isEqualTo(correlation);
    }

    @Test
    void aMissingValueRemovesTheKeyInsteadOfStoringNull() {
        MDC.put(Correlation.MDC_ID, "previous");

        new Correlation(null, null).applyToLogs();

        assertThat(MDC.get(Correlation.MDC_ID)).isNull();
    }
}
