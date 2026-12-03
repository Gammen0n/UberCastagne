package com.ubercastagne.payment;

import com.atlassian.oai.validator.OpenApiInteractionValidator;
import com.atlassian.oai.validator.model.Request;
import com.atlassian.oai.validator.model.SimpleResponse;
import com.atlassian.oai.validator.report.LevelResolver;
import com.atlassian.oai.validator.report.ValidationReport;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Contract test (SAD section 6.1): checks that what the service answers matches openapi/payment.yaml. Requests are not
 * checked, because some tests send invalid ones on purpose.
 */
final class Contract {

    private static final Path SPECIFICATION = Path.of("..", "..", "openapi", "payment.yaml").toAbsolutePath().normalize();

    private static final OpenApiInteractionValidator VALIDATOR = OpenApiInteractionValidator
            .createForSpecificationUrl(SPECIFICATION.toUri().toString())
            .withLevelResolver(LevelResolver.create()
                    .withLevel("validation.request", ValidationReport.Level.IGNORE)
                    .build())
            .build();

    /** Responses checked during the run, to show that the contract test really ran. */
    static final AtomicInteger CHECKED = new AtomicInteger();

    private Contract() {
    }

    /** Returns the deviations of this response from the contract; an empty list means it conforms. */
    static List<String> check(String method, String path, HttpResponse<String> response) {
        return check(method, path, response.statusCode(), response.headers().map(), response.body());
    }

    static List<String> check(String method, String path, int status, Map<String, List<String>> headers, String body) {
        SimpleResponse.Builder builder = SimpleResponse.Builder.status(status);
        headers.forEach(builder::withHeader);
        if (body != null && !body.isEmpty()) {
            builder.withBody(body);
        }
        ValidationReport report = VALIDATOR.validateResponse(path, Request.Method.valueOf(method), builder.build());
        CHECKED.incrementAndGet();
        return report.getMessages().stream()
                .map(message -> method + " " + path + " -> " + status + " : " + message.getMessage())
                .toList();
    }
}
