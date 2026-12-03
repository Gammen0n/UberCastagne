package com.ubercastagne.catalogue;

import com.ubercastagne.security.CastagneSecurity;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.net.URI;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.ubercastagne.security.ApiSupport.*;

@RestController
class BookingController {
    private final JdbcClient jdbc;
    private final String orderBase;

    BookingController(JdbcClient jdbc, @Value("${ORDER_BASE_URL:http://order:8080}") String orderBase) {
        this.jdbc = jdbc;
        this.orderBase = orderBase;
    }

    @GetMapping("/internal/catalogue/fighters/{id}/quote")
    Quote quote(@AuthenticationPrincipal Jwt caller, @PathVariable UUID id,
                @RequestParam("package") String packageType, @RequestParam String discipline,
                @RequestParam OffsetDateTime startsAt, @RequestParam OffsetDateTime endsAt) {
        CastagneSecurity.requireService(caller, "order");
        return quote(id, packageType, discipline, startsAt, endsAt);
    }

    private Quote quote(UUID fighter, String packageType, String discipline, OffsetDateTime start, OffsetDateTime end) {
        if (!List.of("DUEL","SHOW").contains(packageType) || !start.isBefore(end)) {
            throw badRequest("A valid package and time range are required.");
        }
        return jdbc.sql("""
                SELECT f.display_name, r.amount_cents, trim(r.currency) currency,
                    (EXISTS (SELECT 1 FROM availability a WHERE a.fighter_id = f.id AND a.status = 'AVAILABLE'
                             AND a.period @> tstzrange(:start, :end, '[)'))
                    AND NOT EXISTS (SELECT 1 FROM booking_requests b WHERE b.fighter_id = f.id AND b.status = 'ACCEPTED'
                             AND b.fight_period && tstzrange(:start, :end, '[)'))) available
                FROM fighters f JOIN fighter_rates r ON r.fighter_id = f.id
                WHERE f.id = :fighter AND f.status = 'APPROVED' AND :discipline = ANY(f.disciplines)
                  AND r.package::text = :package
                """).param("fighter", fighter).param("package", packageType).param("discipline", discipline)
                .param("start", start).param("end", end)
                .query((row, i) -> new Quote(fighter, row.getString("display_name"), row.getInt("amount_cents"),
                        row.getString("currency"), row.getBoolean("available")))
                .optional().orElseThrow(() -> notFound("No approved fighter matches this request."));
    }

    @PostMapping("/internal/catalogue/bookings")
    @Transactional
    ResponseEntity<Booking> create(@AuthenticationPrincipal Jwt caller, @RequestHeader("Idempotency-Key") UUID key,
                                   @RequestBody BookingRequest request) {
        CastagneSecurity.requireService(caller, "order");
        if (request.orderId() == null || request.fighterId() == null || request.step() == null
                || !List.of("FIGHTER", "FIGHTER_A", "FIGHTER_B").contains(request.step())
                || request.startsAt() == null || request.endsAt() == null
                || request.packageType() == null || request.discipline() == null) {
            throw badRequest("All booking fields are required.");
        }
        String fingerprint = hash(request.toString());
        jdbc.sql("SELECT pg_advisory_xact_lock(hashtext(:key))").param("key", "booking:" + key).query().singleRow();
        var existing = jdbc.sql("SELECT id, request_hash FROM booking_requests WHERE idempotency_key = :key")
                .param("key", key).query((row, i) -> new Replay(row.getObject("id", UUID.class),
                        row.getString("request_hash"))).optional();
        if (existing.isPresent()) {
            verifyReplay(existing.get().hash(), fingerprint);
            return accepted(booking(existing.get().id()));
        }
        if (!quote(request.fighterId(), request.packageType(), request.discipline(), request.startsAt(),
                request.endsAt()).available() || !request.startsAt().isAfter(OffsetDateTime.now())) {
            throw conflict("The fighter is no longer available.");
        }
        UUID id = jdbc.sql("""
                INSERT INTO booking_requests (order_id, step, fighter_id, fight_period, callback_url,
                                              idempotency_key, deadline, request_hash)
                VALUES (:orderId, :step, :fighter, tstzrange(:start, :end, '[)'), :callback, :key,
                        least(now() + interval '24 hours', :start), :hash)
                ON CONFLICT (order_id, step) DO NOTHING RETURNING id
                """).param("orderId", request.orderId()).param("step", request.step()).param("fighter", request.fighterId())
                .param("start", request.startsAt()).param("end", request.endsAt()).param("key", key)
                .param("hash", fingerprint).param("callback", orderBase + "/internal/orders/" + request.orderId() + "/events")
                .query(UUID.class).optional().orElseThrow(() -> conflict("A booking already exists for this step."));
        return accepted(booking(id));
    }

    @GetMapping("/internal/catalogue/bookings/{id}")
    Booking get(@AuthenticationPrincipal Jwt caller, @PathVariable UUID id) {
        CastagneSecurity.requireService(caller, "order");
        return booking(id);
    }

    @PostMapping("/internal/catalogue/bookings/{id}/release")
    @Transactional
    Booking release(@AuthenticationPrincipal Jwt caller, @PathVariable UUID id) {
        CastagneSecurity.requireService(caller, "order");
        jdbc.sql("""
                UPDATE booking_requests SET status = 'CANCELLED', answered_at = now()
                WHERE id = :id AND status IN ('PENDING','ACCEPTED')
                """).param("id", id).update();
        return booking(id);
    }

    @GetMapping("/api/v1/fighter-bookings")
    Map<String, List<Booking>> inbox(@AuthenticationPrincipal Jwt principal) {
        return Map.of("items", jdbc.sql("""
                SELECT b.id, b.order_id, b.step, b.status::text, b.deadline, b.reason,
                       lower(b.fight_period) starts_at, upper(b.fight_period) ends_at
                FROM booking_requests b JOIN fighters f ON b.fighter_id = f.id
                WHERE f.user_id = :user AND ((b.status = 'PENDING' AND b.deadline > now())
                      OR (b.status = 'ACCEPTED' AND lower(b.fight_period) > now()))
                ORDER BY b.deadline LIMIT 100
                """).param("user", principal.getSubject()).query(BookingController::mapBooking).list());
    }

    @PostMapping("/api/v1/fighter-bookings/{id}/decision")
    @Transactional
    Booking decide(@AuthenticationPrincipal Jwt principal, @PathVariable UUID id, @RequestBody Decision request) {
        if (request.accept() == null) {
            throw badRequest("An acceptance or refusal is required.");
        }
        lockOwnedBooking(id, principal.getSubject());
        String outcome = request.accept() ? "ACCEPTED" : "DECLINED";
        Booking current = booking(id);
        if (current.status().equals(outcome)) {
            return current;
        }
        if (!current.status().equals("PENDING") || !current.deadline().isAfter(OffsetDateTime.now())) {
            throw conflict("The decision window has closed.");
        }
        try {
            jdbc.sql("""
                    UPDATE booking_requests SET status = CAST(:status AS booking_status), answered_at = now()
                    WHERE id = :id
                    """).param("id", id).param("status", outcome).update();
        } catch (DataIntegrityViolationException exception) {
            throw conflict("The fighter already has a reservation at this time.");
        }
        emit(id, 1, outcome);
        return booking(id);
    }

    @PostMapping("/api/v1/fighter-bookings/{id}/withdraw")
    @Transactional
    Booking withdraw(@AuthenticationPrincipal Jwt principal, @PathVariable UUID id) {
        lockOwnedBooking(id, principal.getSubject());
        Booking current = booking(id);
        if (current.status().equals("CANCELLED")) return current;
        if (!current.status().equals("ACCEPTED") || !current.startsAt().isAfter(OffsetDateTime.now())) {
            throw conflict("Only an accepted upcoming booking can be withdrawn.");
        }
        jdbc.sql("UPDATE booking_requests SET status = 'CANCELLED', answered_at = now() WHERE id = :id")
                .param("id", id).update();
        emit(id, 2, "WITHDRAWN");
        return booking(id);
    }

    private void lockOwnedBooking(UUID id, String subject) {
        jdbc.sql("""
                SELECT b.id FROM booking_requests b JOIN fighters f ON b.fighter_id = f.id
                WHERE b.id = :id AND f.user_id = :user FOR UPDATE OF b
                """).param("id", id).param("user", subject).query(UUID.class).optional()
                .orElseThrow(() -> notFound("Unknown booking."));
    }

    @Scheduled(fixedDelay = 1000)
    @Transactional
    void expire() {
        List<UUID> expired = jdbc.sql("""
                UPDATE booking_requests SET status = 'EXPIRED', answered_at = now()
                WHERE id IN (SELECT id FROM booking_requests WHERE status = 'PENDING' AND deadline <= now()
                             ORDER BY deadline LIMIT 100 FOR UPDATE SKIP LOCKED) RETURNING id
                """).query(UUID.class).list();
        expired.forEach(id -> emit(id, 1, "EXPIRED"));
    }

    private void emit(UUID id, int sequence, String outcome) {
        jdbc.sql("""
                INSERT INTO outbox (event_id, order_id, step, callback_url, payload)
                SELECT event.id, b.order_id, b.step, b.callback_url,
                       jsonb_build_object('eventId', event.id, 'orderId', b.order_id, 'step', b.step,
                                          'sequence', cast(:sequence as int), 'outcome', cast(:outcome as text), 'resourceId', b.id,
                                          'occurredAt', b.answered_at)
                FROM booking_requests b CROSS JOIN (SELECT gen_random_uuid() id) event WHERE b.id = :id
                """).param("id", id).param("sequence", sequence).param("outcome", outcome).update();
    }

    private Booking booking(UUID id) {
        return jdbc.sql("""
                SELECT id, order_id, step, status::text, deadline, reason, lower(fight_period) starts_at,
                    upper(fight_period) ends_at FROM booking_requests WHERE id = :id
                """).param("id", id).query(BookingController::mapBooking).optional()
                .orElseThrow(() -> notFound("Unknown booking."));
    }

    private static Booking mapBooking(java.sql.ResultSet row, int i) throws java.sql.SQLException {
        return new Booking(row.getObject("id", UUID.class), row.getObject("order_id", UUID.class),
                row.getString("step"), row.getString("status"), row.getObject("deadline", OffsetDateTime.class),
                row.getObject("starts_at", OffsetDateTime.class), row.getObject("ends_at", OffsetDateTime.class));
    }

    private static ResponseEntity<Booking> accepted(Booking booking) {
        return ResponseEntity.accepted().location(URI.create("/internal/catalogue/bookings/" + booking.id())).body(booking);
    }

    record Quote(UUID fighterId, String displayName, int priceCents, String currency, boolean available) {}
    record BookingRequest(UUID orderId, UUID fighterId, String step, String packageType, String discipline,
                          OffsetDateTime startsAt, OffsetDateTime endsAt) {}
    record Decision(Boolean accept) {}
    record Booking(UUID id, UUID orderId, String step, String status, OffsetDateTime deadline,
                   OffsetDateTime startsAt, OffsetDateTime endsAt) {}
    record Replay(UUID id, String hash) {}
}
