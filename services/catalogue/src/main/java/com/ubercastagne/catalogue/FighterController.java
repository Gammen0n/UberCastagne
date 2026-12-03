package com.ubercastagne.catalogue;

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ubercastagne.readapi.ReadQueries.Cursor;
import com.ubercastagne.readapi.ReadQueries.Money;
import com.ubercastagne.readapi.ReadQueries.Page;
import com.ubercastagne.readapi.ReadQueries.Row;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import static com.ubercastagne.readapi.ReadApiErrors.invalid;
import static com.ubercastagne.readapi.ReadApiErrors.notFound;
import static com.ubercastagne.readapi.ReadQueries.cursor;
import static com.ubercastagne.readapi.ReadQueries.decimal;
import static com.ubercastagne.readapi.ReadQueries.invalidCursor;
import static com.ubercastagne.readapi.ReadQueries.limit;
import static com.ubercastagne.readapi.ReadQueries.page;
import static com.ubercastagne.readapi.ReadQueries.strings;
import static com.ubercastagne.readapi.ReadQueries.timestamp;
import static com.ubercastagne.readapi.ReadQueries.uuid;

@RestController
class FighterController {
    private static final String FIGHTER_COLUMNS = """
            f.id, f.display_name, f.first_name, f.last_name, f.city, f.disciplines, f.weight_class,
            f.weight_kg, f.declared_level, f.wins, f.losses, f.draws, f.rating, f.review_count, f.bio,
            rates.rates, rates.min_rate
            """;
    private static final String FIGHTERS = """
            FROM fighters f
            LEFT JOIN LATERAL (
                SELECT json_object_agg(package, amount_cents) AS rates, min(amount_cents) AS min_rate
                FROM fighter_rates WHERE fighter_id = f.id
            ) rates ON true
            WHERE f.status = 'APPROVED'
            """;

    private final JdbcClient jdbc;
    private final ObjectMapper json;

    FighterController(JdbcClient jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    @GetMapping("/api/health")
    Map<String, String> health() {
        return Map.of("status", "ok");
    }

    @GetMapping({"/api/v1/fighters", "/api/fighters", "/api/v1/fighters/", "/api/fighters/"})
    Page<Fighter> list(@RequestParam Map<String, String> query) {
        int limit = limit(query.get("limit"), 20);
        Sort sort = Sort.parse(query.get("sort"));
        var cursor = cursor(query.get("cursor"));
        var filters = new StringBuilder(FIGHTERS);
        Map<String, Object> parameters = new LinkedHashMap<>();
        String city = query.getOrDefault("city", "");
        String discipline = query.getOrDefault("discipline", "");
        String weightClass = query.getOrDefault("weightClass", "");
        BigDecimal minRating = decimal(query.get("minRating"), "minRating", 0, 5);
        BigDecimal maxPrice = decimal(query.get("maxPrice"), "maxPrice", 0, null);

        if (!city.isEmpty()) {
            filters.append(" AND lower(f.city) = lower(:city)");
            parameters.put("city", city);
        }
        if (!discipline.isEmpty()) {
            filters.append(" AND :discipline = ANY(f.disciplines)");
            parameters.put("discipline", discipline.toUpperCase(Locale.ROOT));
        }
        if (!weightClass.isEmpty()) {
            filters.append(" AND f.weight_class::text = :weightClass");
            parameters.put("weightClass", weightClass.toUpperCase(Locale.ROOT));
        }
        if (minRating != null) {
            filters.append(" AND f.rating >= :minRating");
            parameters.put("minRating", minRating);
        }
        if (maxPrice != null) {
            if (maxPrice.stripTrailingZeros().scale() > 0) {
                throw invalid("maxPrice", "maxPrice must be an integer at least 0.");
            }
            filters.append(" AND rates.min_rate <= :maxPrice");
            parameters.put("maxPrice", maxPrice);
        }

        String after = "";
        if (cursor != null) {
            String comparison = sort == Sort.RATING ? "<" : ">";
            after = "WHERE sort_key " + comparison + " :key OR (sort_key = :key AND id > :id)";
            parameters.put("key", sort.cursorKey(cursor));
            parameters.put("id", cursor.id());
        }
        parameters.put("limit", limit + 1);

        String sql = """
                SELECT * FROM (
                    SELECT %s, %s AS sort_key, count(*) OVER () AS total
                    %s
                ) matches
                %s
                ORDER BY sort_key %s, id
                LIMIT :limit
                """.formatted(FIGHTER_COLUMNS, sort.expression, filters, after, sort.direction);
        return page(jdbc.sql(sql).params(parameters)
                .query((row, index) -> new Row<>(fighter(row), sort.readKey(row),
                        row.getObject("id", UUID.class), row.getLong("total")))
                .list(), limit);
    }

    @GetMapping({"/api/v1/fighters/{id}", "/api/fighters/{id}", "/api/v1/fighters/{id}/", "/api/fighters/{id}/"})
    FighterProfile detail(@PathVariable String id) {
        UUID fighterId = uuid(id);
        if (fighterId == null) {
            throw notFound("Fighter");
        }
        Fighter fighter = jdbc.sql("SELECT " + FIGHTER_COLUMNS + FIGHTERS + " AND f.id = :id")
                .param("id", fighterId).query((row, index) -> fighter(row)).optional()
                .orElseThrow(() -> notFound("Fighter"));
        List<Availability> availability = jdbc.sql("""
                SELECT id, lower(period) AS starts_at, upper(period) AS ends_at
                FROM availability
                WHERE fighter_id = :id AND status = 'AVAILABLE' AND lower(period) > now()
                ORDER BY lower(period) LIMIT 8
                """).param("id", fighterId).query((row, index) -> new Availability(
                row.getObject("id", UUID.class), timestamp(row, "starts_at"), timestamp(row, "ends_at"))).list();
        List<Review> reviews = jdbc.sql("""
                SELECT id, rating, comment, created_at FROM reviews
                WHERE fighter_id = :id ORDER BY created_at DESC LIMIT 10
                """).param("id", fighterId).query((row, index) -> new Review(
                row.getObject("id", UUID.class), row.getInt("rating"), row.getString("comment"),
                timestamp(row, "created_at"))).list();
        return new FighterProfile(fighter, availability, reviews);
    }

    private Fighter fighter(ResultSet row) throws SQLException {
        var record = new FightRecord(row.getInt("wins"), row.getInt("losses"), row.getInt("draws"));
        return new Fighter(row.getObject("id", UUID.class), row.getString("display_name"),
                row.getString("first_name"), row.getString("last_name"), row.getString("city"),
                strings(row, "disciplines"), row.getString("weight_class"), row.getBigDecimal("weight_kg"),
                row.getInt("declared_level"), record, row.getBigDecimal("rating"), row.getInt("review_count"),
                rates(row.getString("rates")), Money.eur(row.getObject("min_rate", Integer.class)),
                row.getString("bio"));
    }

    private Map<String, Money> rates(String value) throws SQLException {
        if (value == null) {
            return Map.of();
        }
        try {
            Map<String, Integer> amounts = json.readValue(value, new TypeReference<>() {});
            Map<String, Money> rates = new LinkedHashMap<>();
            amounts.forEach((name, amount) -> rates.put(name, Money.eur(amount)));
            return rates;
        } catch (JsonProcessingException exception) {
            throw new SQLException("Cannot read fighter rates", exception);
        }
    }

    private enum Sort {
        DEFAULT("f.id::text", "ASC"),
        RATING("coalesce(f.rating, 0)", "DESC"),
        PRICE("coalesce(rates.min_rate, 2147483647)", "ASC"),
        NAME("lower(f.display_name)", "ASC");

        private final String expression;
        private final String direction;

        Sort(String expression, String direction) {
            this.expression = expression;
            this.direction = direction;
        }

        static Sort parse(String raw) {
            return switch (raw == null ? "" : raw) {
                case "", "default" -> DEFAULT;
                case "rating" -> RATING;
                case "price" -> PRICE;
                case "name" -> NAME;
                default -> throw invalid("sort", "sort must be one of: rating, price, name.");
            };
        }

        Object cursorKey(Cursor cursor) {
            try {
                return switch (this) {
                    case RATING -> new BigDecimal(cursor.key());
                    case PRICE -> Integer.valueOf(cursor.key());
                    case DEFAULT, NAME -> cursor.key();
                };
            } catch (NumberFormatException exception) {
                throw invalidCursor();
            }
        }

        Object readKey(ResultSet row) throws SQLException {
            return switch (this) {
                case PRICE -> row.getInt("sort_key");
                case RATING, DEFAULT, NAME -> row.getString("sort_key");
            };
        }
    }

    record Fighter(UUID id, String displayName, String firstName, String lastName, String city,
                   String[] disciplines, String weightClass, BigDecimal weightKg, int declaredLevel,
                   FightRecord record, BigDecimal rating, int reviewCount, Map<String, Money> rates,
                   Money priceFrom, String bio) {
    }

    record FightRecord(int wins, int losses, int draws) {
    }

    record Availability(UUID id, String startsAt, String endsAt) {
    }

    record Review(UUID id, int rating, String comment, String createdAt) {
    }

    record FighterProfile(@JsonUnwrapped Fighter fighter,
                          List<Availability> upcomingAvailability, List<Review> reviews) {
    }
}
