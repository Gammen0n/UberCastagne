package com.ubercastagne.venues;

import com.ubercastagne.readapi.ReadQueries.Money;
import com.ubercastagne.readapi.ReadQueries.Page;
import com.ubercastagne.readapi.ReadQueries.Row;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import static com.ubercastagne.readapi.ReadApiErrors.notFound;
import static com.ubercastagne.readapi.ReadQueries.cursor;
import static com.ubercastagne.readapi.ReadQueries.date;
import static com.ubercastagne.readapi.ReadQueries.invalidCursor;
import static com.ubercastagne.readapi.ReadQueries.limit;
import static com.ubercastagne.readapi.ReadQueries.page;
import static com.ubercastagne.readapi.ReadQueries.strings;
import static com.ubercastagne.readapi.ReadQueries.timestamp;
import static com.ubercastagne.readapi.ReadQueries.uuid;

@RestController
class VenueController {
    private static final String FREE_SLOT = """
            NOT EXISTS (SELECT 1 FROM holds h WHERE h.slot_id = s.id AND (h.status = 'CONFIRMED' OR (h.status = 'HELD' AND h.expires_at > now())))
            """;
    private static final String VENUES = """
            SELECT v.id, v.name, v.address, v.postal_code, v.city, v.capacity, v.disciplines,
                   count(s.id)::int AS upcoming_slots, min(s.price_cents) AS price_from
            FROM venues v
            LEFT JOIN slots s ON s.venue_id = v.id AND s.status = 'OPEN' AND lower(s.period) > now()
                 AND %s
            """.formatted(FREE_SLOT);

    private final JdbcClient jdbc;

    VenueController(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @GetMapping({"/api/v1/venues", "/api/venues", "/api/v1/venues/", "/api/venues/"})
    Page<Venue> list(@RequestParam Map<String, String> query) {
        int limit = limit(query.get("limit"), 20);
        var cursor = cursor(query.get("cursor"));
        String city = query.getOrDefault("city", "");
        String discipline = query.getOrDefault("discipline", "");
        var filters = new StringBuilder("WHERE true");
        Map<String, Object> parameters = new LinkedHashMap<>();
        if (!city.isEmpty()) {
            filters.append(" AND lower(v.city) = lower(:city)");
            parameters.put("city", city);
        }
        if (!discipline.isEmpty()) {
            filters.append(" AND :discipline = ANY(v.disciplines)");
            parameters.put("discipline", discipline.toUpperCase(Locale.ROOT));
        }

        String after = "";
        if (cursor != null) {
            after = "WHERE id > :id";
            parameters.put("id", cursor.id());
        }
        parameters.put("limit", limit + 1);

        String sql = """
                SELECT * FROM (
                    SELECT venues.*, count(*) OVER () AS total
                    FROM (%s %s GROUP BY v.id) venues
                ) matches
                %s
                ORDER BY id
                LIMIT :limit
                """.formatted(VENUES, filters, after);
        return page(jdbc.sql(sql).params(parameters)
                .query((row, index) -> new Row<>(venue(row), row.getString("id"),
                        row.getObject("id", UUID.class), row.getLong("total"))).list(), limit);
    }

    @GetMapping({"/api/v1/venues/{id}", "/api/venues/{id}", "/api/v1/venues/{id}/", "/api/venues/{id}/"})
    Venue detail(@PathVariable String id) {
        return jdbc.sql(VENUES + " WHERE v.id = :id GROUP BY v.id")
                .param("id", venueId(id)).query((row, index) -> venue(row)).optional()
                .orElseThrow(() -> notFound("Venue"));
    }

    @GetMapping({"/api/v1/venues/{id}/slots", "/api/venues/{id}/slots",
            "/api/v1/venues/{id}/slots/", "/api/venues/{id}/slots/"})
    Page<Slot> slots(@PathVariable String id, @RequestParam Map<String, String> query) {
        UUID venueId = venueId(id);
        int limit = limit(query.get("limit"), 50);
        OffsetDateTime from = date(query.get("from"), "from");
        OffsetDateTime to = date(query.get("to"), "to");
        var cursor = cursor(query.get("cursor"));

        if (jdbc.sql("SELECT 1 FROM venues WHERE id = :id").param("id", venueId)
                .query(Integer.class).optional().isEmpty()) {
            throw notFound("Venue");
        }
        Map<String, Object> parameters = new LinkedHashMap<>();
        parameters.put("venueId", venueId);
        parameters.put("limit", limit + 1);
        String start = "now()";
        if (from != null) {
            start = ":from";
            parameters.put("from", from);
        }
        String end = "";
        if (to != null) {
            end = "AND lower(s.period) < :to";
            parameters.put("to", to);
        }

        String after = "";
        if (cursor != null) {
            after = "WHERE (sort_key, id) > (:key, :id)";
            try {
                parameters.put("key", OffsetDateTime.parse(cursor.key()));
            } catch (DateTimeParseException exception) {
                throw invalidCursor();
            }
            parameters.put("id", cursor.id());
        }
        String sql = """
                SELECT * FROM (
                    SELECT s.id, lower(s.period) AS sort_key, upper(s.period) AS ends_at,
                           s.price_cents, %s AS available, count(*) OVER () AS total
                    FROM slots s
                    WHERE s.venue_id = :venueId AND s.status = 'OPEN'
                      AND lower(s.period) > %s %s
                ) matches
                %s
                ORDER BY sort_key, id
                LIMIT :limit
                """.formatted(FREE_SLOT, start, end, after);
        return page(jdbc.sql(sql).params(parameters)
                .query((row, index) -> new Row<>(slot(row), row.getObject("sort_key", OffsetDateTime.class).toString(),
                        row.getObject("id", UUID.class), row.getLong("total"))).list(), limit);
    }

    private static UUID venueId(String id) {
        UUID value = uuid(id);
        if (value == null) {
            throw notFound("Venue");
        }
        return value;
    }

    private static Venue venue(ResultSet row) throws SQLException {
        return new Venue(row.getObject("id", UUID.class), row.getString("name"), row.getString("address"),
                row.getString("postal_code"), row.getString("city"), row.getInt("capacity"),
                strings(row, "disciplines"), row.getInt("upcoming_slots"),
                Money.eur(row.getObject("price_from", Integer.class)));
    }

    private static Slot slot(ResultSet row) throws SQLException {
        return new Slot(row.getObject("id", UUID.class), timestamp(row, "sort_key"), timestamp(row, "ends_at"),
                Money.eur(row.getInt("price_cents")), row.getBoolean("available"));
    }

    record Venue(UUID id, String name, String address, String postalCode, String city, int capacity,
                 String[] disciplines, int upcomingSlots, Money priceFrom) {
    }

    record Slot(UUID id, String startsAt, String endsAt, Money price, boolean available) {
    }
}
