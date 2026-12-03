package com.ubercastagne.venues;

import com.ubercastagne.security.CastagneSecurity;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.net.URI;
import java.time.OffsetDateTime;
import java.util.UUID;

import static com.ubercastagne.security.ApiSupport.*;

@RestController
@RequestMapping("/internal/venues")
class HoldController {
    private final JdbcClient jdbc;

    HoldController(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @GetMapping("/slots/{id}/quote")
    SlotQuote quote(@AuthenticationPrincipal Jwt caller, @PathVariable UUID id) {
        CastagneSecurity.requireService(caller, "order");
        return jdbc.sql("""
                SELECT v.id venue_id, v.name, v.city, v.disciplines, s.price_cents, trim(s.currency) currency,
                       lower(s.period) starts_at, upper(s.period) ends_at,
                       (:now < lower(s.period) AND s.status = 'OPEN'
                         AND NOT EXISTS (SELECT 1 FROM holds h WHERE h.slot_id = s.id
                             AND (h.status = 'CONFIRMED' OR (h.status = 'HELD' AND h.expires_at > :now)))) available
                FROM slots s JOIN venues v ON v.id = s.venue_id WHERE s.id = :id
                """).param("id", id).param("now", OffsetDateTime.now()).query((row, i) -> new SlotQuote(
                id, row.getObject("venue_id", UUID.class), row.getString("name"), row.getString("city"),
                row.getInt("price_cents"), row.getString("currency"), row.getObject("starts_at", OffsetDateTime.class),
                row.getObject("ends_at", OffsetDateTime.class), row.getBoolean("available"),
                java.util.List.of(com.ubercastagne.readapi.ReadQueries.strings(row, "disciplines"))))
                .optional().orElseThrow(() -> notFound("Unknown venue slot."));
    }

    @PostMapping("/holds")
    @Transactional
    ResponseEntity<Hold> create(@AuthenticationPrincipal Jwt caller, @RequestHeader("Idempotency-Key") UUID key,
                                @RequestBody HoldRequest request) {
        CastagneSecurity.requireService(caller, "order");
        if (request.slotId() == null || request.orderId() == null) {
            throw badRequest("slotId and orderId are required.");
        }
        String fingerprint = hash(request.toString());
        jdbc.sql("SELECT pg_advisory_xact_lock(hashtext(:key))").param("key", "venue:" + key).query().singleRow();
        var existing = jdbc.sql("SELECT id, request_hash FROM holds WHERE idempotency_key = :key")
                .param("key", key).query((row, i) -> new Replay(row.getObject("id", UUID.class),
                        row.getString("request_hash"))).optional();
        if (existing.isPresent()) {
            verifyReplay(existing.get().hash(), fingerprint);
            return created(hold(existing.get().id()));
        }
        jdbc.sql("SELECT id FROM slots WHERE id = :id FOR UPDATE").param("id", request.slotId())
                .query(UUID.class).optional().orElseThrow(() -> notFound("Unknown venue slot."));
        jdbc.sql("""
                UPDATE holds SET status = 'EXPIRED' WHERE slot_id = :slot AND status = 'HELD' AND expires_at <= now()
                """).param("slot", request.slotId()).update();
        if (!quote(caller, request.slotId()).available()) {
            throw conflict("This venue slot is no longer available.");
        }
        UUID id = jdbc.sql("""
                INSERT INTO holds (slot_id, order_id, idempotency_key, expires_at, request_hash)
                SELECT id, :orderId, :key, least(now() + interval '72 hours', lower(period)), :hash
                FROM slots WHERE id = :slot RETURNING id
                """).param("slot", request.slotId()).param("orderId", request.orderId())
                .param("key", key).param("hash", fingerprint).query(UUID.class).single();
        return created(hold(id));
    }

    @GetMapping("/holds/{id}")
    Hold get(@AuthenticationPrincipal Jwt caller, @PathVariable UUID id) {
        CastagneSecurity.requireService(caller, "order");
        return hold(id);
    }

    @PostMapping("/holds/{id}/confirm")
    @Transactional
    Hold confirm(@AuthenticationPrincipal Jwt caller, @PathVariable UUID id) {
        CastagneSecurity.requireService(caller, "order");
        jdbc.sql("""
                UPDATE holds SET status = 'CONFIRMED' WHERE id = :id AND status = 'HELD' AND expires_at > now()
                """).param("id", id).update();
        Hold result = hold(id);
        if (!"CONFIRMED".equals(result.status())) {
            throw conflict("This hold has expired or been released.");
        }
        return result;
    }

    @PostMapping("/holds/{id}/release")
    @Transactional
    Hold release(@AuthenticationPrincipal Jwt caller, @PathVariable UUID id) {
        CastagneSecurity.requireService(caller, "order");
        jdbc.sql("""
                UPDATE holds SET status = 'RELEASED' WHERE id = :id AND status IN ('HELD', 'CONFIRMED')
                """).param("id", id).update();
        return hold(id);
    }

    @Scheduled(fixedDelay = 30000)
    void expire() {
        jdbc.sql("UPDATE holds SET status = 'EXPIRED' WHERE status = 'HELD' AND expires_at <= now()").update();
    }

    private Hold hold(UUID id) {
        return jdbc.sql("""
                SELECT id, slot_id, order_id, CASE WHEN status = 'HELD' AND expires_at <= now()
                    THEN 'EXPIRED' ELSE status::text END status, expires_at FROM holds WHERE id = :id
                """).param("id", id).query((row, i) -> new Hold(id, row.getObject("slot_id", UUID.class),
                row.getObject("order_id", UUID.class), row.getString("status"),
                row.getObject("expires_at", OffsetDateTime.class))).optional().orElseThrow(() -> notFound("Unknown hold."));
    }

    private static ResponseEntity<Hold> created(Hold hold) {
        return ResponseEntity.created(URI.create("/internal/venues/holds/" + hold.id())).body(hold);
    }

    record SlotQuote(UUID slotId, UUID venueId, String name, String city, int priceCents, String currency,
                     OffsetDateTime startsAt, OffsetDateTime endsAt, boolean available, java.util.List<String> disciplines) {}
    record HoldRequest(UUID slotId, UUID orderId) {}
    record Hold(UUID id, UUID slotId, UUID orderId, String status, OffsetDateTime expiresAt) {}
    record Replay(UUID id, String hash) {}
}
