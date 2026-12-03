package com.ubercastagne.readapi;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.math.BigDecimal;
import java.sql.Array;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.format.DateTimeParseException;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;

import static com.ubercastagne.readapi.ReadApiErrors.invalid;

public final class ReadQueries {
    private static final Pattern UUID_PATTERN = Pattern.compile(
            "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}", Pattern.CASE_INSENSITIVE);
    private static final DateTimeFormatter TIMESTAMP = new DateTimeFormatterBuilder().appendInstant(3).toFormatter();
    private static final ObjectMapper JSON = new ObjectMapper();

    private ReadQueries() {
    }

    public record Money(int amount, String currency) {
        public static Money eur(Integer amount) {
            return amount == null ? null : new Money(amount, "EUR");
        }
    }

    public record Page<T>(List<T> items, String nextCursor, long total) {
    }

    public record Row<T>(T item, Object key, UUID id, long total) {
    }

    public record Cursor(JsonNode k, UUID id) {
        public String key() {
            if (k.isTextual() || k.isNumber()) {
                return k.asText();
            }
            throw invalidCursor();
        }
    }

    public static <T> Page<T> page(List<Row<T>> rows, int limit) {
        List<Row<T>> visible = rows.subList(0, Math.min(limit, rows.size()));
        String nextCursor = rows.size() > limit ? encode(visible.getLast()) : null;
        return new Page<>(visible.stream().map(Row::item).toList(), nextCursor,
                rows.isEmpty() ? 0 : rows.getFirst().total());
    }

    public static Cursor cursor(String raw) {
        if (raw == null || raw.isEmpty()) {
            return null;
        }
        try {
            JsonNode node = JSON.readTree(Base64.getUrlDecoder().decode(raw));
            if (node != null && node.has("k") && node.path("id").isTextual()) {
                UUID id = uuid(node.path("id").asText());
                if (id != null) {
                    return new Cursor(node.get("k"), id);
                }
            }
        } catch (IOException | IllegalArgumentException exception) {
            throw invalidCursor();
        }
        throw invalidCursor();
    }

    public static RuntimeException invalidCursor() {
        return invalid("cursor", "cursor must be a value returned in nextCursor.");
    }

    private static String encode(Row<?> row) {
        try {
            var node = JSON.createObjectNode();
            node.set("k", JSON.valueToTree(row.key()));
            node.put("id", row.id().toString());
            return Base64.getUrlEncoder().withoutPadding().encodeToString(JSON.writeValueAsBytes(node));
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("Cannot serialize cursor", exception);
        }
    }

    public static UUID uuid(String raw) {
        return UUID_PATTERN.matcher(raw).matches() ? UUID.fromString(raw) : null;
    }

    public static int limit(String raw, int fallback) {
        BigDecimal value = decimal(raw, "limit", 1, 100);
        try {
            return value == null ? fallback : value.intValueExact();
        } catch (ArithmeticException exception) {
            throw invalid("limit", "limit must be an integer between 1 and 100.");
        }
    }

    public static BigDecimal decimal(String raw, String name, int min, Integer max) {
        if (raw == null || raw.isEmpty()) {
            return null;
        }
        try {
            BigDecimal value = new BigDecimal(raw.trim());
            if (value.compareTo(BigDecimal.valueOf(min)) >= 0
                    && (max == null || value.compareTo(BigDecimal.valueOf(max)) <= 0)) {
                return value;
            }
        } catch (NumberFormatException exception) {
            // Report the query parameter consistently for malformed and out-of-range values.
        }
        String range = max == null ? "at least " + min : "between " + min + " and " + max;
        throw invalid(name, name + " must be a number " + range + ".");
    }

    public static OffsetDateTime date(String raw, String name) {
        if (raw == null || raw.isEmpty()) {
            return null;
        }
        try {
            if (raw.length() == 10) {
                return LocalDate.parse(raw).atStartOfDay().atOffset(ZoneOffset.UTC);
            }
            return switch (DateTimeFormatter.ISO_DATE_TIME.parseBest(raw, OffsetDateTime::from, LocalDateTime::from)) {
                case OffsetDateTime offset -> offset;
                case LocalDateTime local -> local.atOffset(ZoneOffset.UTC);
                default -> throw invalid(name, name + " must be an ISO 8601 date-time.");
            };
        } catch (DateTimeParseException exception) {
            throw invalid(name, name + " must be an ISO 8601 date-time.");
        }
    }

    public static String timestamp(ResultSet row, String column) throws SQLException {
        Instant value = row.getObject(column, OffsetDateTime.class).toInstant();
        return TIMESTAMP.format(value);
    }

    public static String[] strings(ResultSet row, String column) throws SQLException {
        Array array = row.getArray(column);
        try {
            return (String[]) array.getArray();
        } finally {
            array.free();
        }
    }
}
