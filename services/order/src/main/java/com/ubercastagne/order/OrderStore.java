package com.ubercastagne.order;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.OffsetDateTime;
import java.util.*;

import static com.ubercastagne.order.OrderModels.*;
import static com.ubercastagne.security.ApiSupport.notFound;

@Repository
class OrderStore {
    private final JdbcClient jdbc;
    private final ObjectMapper json;

    OrderStore(JdbcClient jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    Optional<Replay> replay(String subject, String operation, UUID key) {
        return jdbc.sql("""
                SELECT request_hash, response::text FROM order_requests
                WHERE subject = :subject AND operation = :operation AND request_key = :key AND expires_at > now()
                """).param("subject", subject).param("operation", operation).param("key", key)
                .query((row, i) -> new Replay(row.getString("request_hash"), accepted(row.getString("response"))))
                .optional();
    }

    void lockRequest(String subject, String operation, UUID key) {
        jdbc.sql("SELECT pg_advisory_xact_lock(hashtext(:request))")
                .param("request", subject + ":" + operation + ":" + key).query().singleRow();
    }

    void record(String subject, String operation, UUID key, String hash, Accepted response) {
        jdbc.sql("""
                INSERT INTO order_requests(subject, operation, request_key, request_hash, order_id, response)
                VALUES (:subject, :op, :key, :hash, :order, cast(:response as jsonb))
                ON CONFLICT (subject, operation, request_key) DO UPDATE SET request_hash = EXCLUDED.request_hash,
                    order_id = EXCLUDED.order_id, response = EXCLUDED.response, expires_at = EXCLUDED.expires_at
                """).param("subject", subject).param("op", operation).param("key", key).param("hash", hash)
                .param("order", response.id()).param("response", encode(response)).update();
    }

    void purgeRequests() {
        jdbc.sql("DELETE FROM order_requests WHERE expires_at <= now()").update();
    }

    UUID create(String subject, String hash, UUID requestKey, Creation creation, Quote quote, String correlation) {
        var price = quote.price();
        UUID id = jdbc.sql("""
                INSERT INTO orders (client_user_id, package, status, venue_slot_id, venue_id, venue_name, venue_city,
                    discipline, referee_id, fight_at, ends_at, capture_at, price_fighters_cents, price_venue_cents,
                    price_referee_cents, price_insurance_cents, price_fees_cents, idempotency_key, request_hash,
                    payment_token, correlation_id)
                VALUES (:subject, cast(:package as package_type), 'IN_PROGRESS', :slot, :venue, :name, :city,
                    :discipline, :referee, :start, :end, :capture, :fightersPrice, :venuePrice, :refereePrice,
                    :insurance, :fees, :key, :hash, :token, :correlation) RETURNING id
                """).param("subject", subject).param("package", creation.packageType()).param("slot", quote.slotId())
                .param("venue", quote.venue().id()).param("name", quote.venue().name()).param("city", quote.venue().city())
                .param("discipline", creation.discipline()).param("referee", quote.referee().id())
                .param("start", quote.startsAt()).param("end", quote.endsAt()).param("capture", quote.startsAt().minusHours(48))
                .param("fightersPrice", price.fighters().amount()).param("venuePrice", price.venue().amount())
                .param("refereePrice", price.referee().amount()).param("insurance", price.insurance().amount())
                .param("fees", price.fees().amount()).param("key", requestKey).param("hash", hash)
                .param("token", creation.paymentToken()).param("correlation", correlation).query(UUID.class).single();

        int position = 1;
        for (Fighter fighter : quote.fighters()) {
            String step = quote.fighters().size() == 1 ? "FIGHTER" : position == 1 ? "FIGHTER_A" : "FIGHTER_B";
            insertStep(id, step, position++);
            jdbc.sql("""
                    INSERT INTO order_fighters (order_id, fighter_id, step, price_cents, display_name)
                    VALUES (:order, :fighter, :step, :price, :name)
                    """).param("order", id).param("fighter", fighter.id()).param("step", step)
                    .param("price", fighter.priceCents()).param("name", fighter.displayName()).update();
        }
        for (String step : List.of("VENUE", "REFEREE", "INSURANCE", "PREAUTH", "VENUE_CONFIRM", "CAPTURE", "RESULT", "PAYOUT")) {
            insertStep(id, step, position++);
        }
        timeline(load(id), "ORDER_CREATED", null, null);
        return id;
    }

    void insertCompensationStep(UUID id, String action) {
        jdbc.sql("""
                INSERT INTO saga_steps(order_id,name,position)
                SELECT :id,:step,coalesce(max(position),0) + 1 FROM saga_steps WHERE order_id = :id
                ON CONFLICT DO NOTHING
                """).param("id", id).param("step", action).update();
    }

    private void insertStep(UUID id, String step, int position) {
        jdbc.sql("INSERT INTO saga_steps(order_id,name,position) VALUES (:id,:step,:position)")
                .param("id", id).param("step", step).param("position", position).update();
    }

    Referee quoteReferee(OrderParticipants.VenueQuote slot, String discipline) {
        return jdbc.sql("""
                SELECT r.id,r.fee_cents FROM referees r
                WHERE r.active AND lower(r.city) = lower(:city) AND :discipline = ANY(r.disciplines)
                  AND NOT EXISTS (SELECT 1 FROM referee_assignments a WHERE a.referee_id = r.id AND a.active
                         AND a.period && tstzrange(:start,:end,'[)'))
                ORDER BY r.fee_cents,r.id LIMIT 1
                """).param("city", slot.city()).param("discipline", discipline).param("start", slot.startsAt())
                .param("end", slot.endsAt()).query((row, i) -> new Referee(row.getObject("id", UUID.class),
                        row.getInt("fee_cents"))).optional()
                .orElseThrow(() -> com.ubercastagne.security.ApiSupport.conflict("No referee is available in this city for this discipline."));
    }

    boolean assignReferee(Stored order) {
        return jdbc.sql("""
                INSERT INTO referee_assignments(order_id,referee_id,period)
                SELECT :id,id,tstzrange(:start,:end,'[)') FROM referees WHERE id = :referee AND active
                ON CONFLICT DO NOTHING
                """).param("id", order.id()).param("referee", order.refereeId())
                .param("start", order.startsAt()).param("end", order.endsAt()).update() == 1;
    }

    void releaseReferee(UUID orderId) {
        jdbc.sql("UPDATE referee_assignments SET active = false WHERE order_id = :id AND active")
                .param("id", orderId).update();
    }

    boolean assignedReferee(Stored order, String subject) {
        if (order.refereeId() == null) return false;
        return jdbc.sql("SELECT EXISTS (SELECT 1 FROM referees WHERE id = :id AND user_id = :subject)")
                .param("id", order.refereeId()).param("subject", subject).query(Boolean.class).single();
    }

    void saveResult(Stored order, Result result) {
        jdbc.sql("""
                INSERT INTO fight_results(order_id,referee_id,winner_fighter_id,outcome,decision,rounds)
                VALUES (:id,:referee,:winner,:outcome,:decision,:rounds)
                """).param("id", order.id()).param("referee", order.refereeId())
                .param("winner", result.winnerFighterId(), Types.OTHER).param("outcome", result.outcome())
                .param("decision", result.decision()).param("rounds", result.rounds(), Types.INTEGER).update();
    }

    List<Summary> list(String subject, OffsetDateTime before, UUID previousId, int limit) {
        return jdbc.sql("""
                SELECT * FROM orders WHERE client_user_id = :subject AND (created_at,id) < (:before,:previousId)
                ORDER BY created_at DESC,id DESC LIMIT :limit
                """).param("subject", subject).param("before", before).param("previousId", previousId).param("limit", limit)
                .query((row, i) -> new Summary(row.getObject("id", UUID.class), row.getString("package"),
                        row.getString("status"), row.getObject("fight_at", OffsetDateTime.class), price(row))).list();
    }

    OffsetDateTime createdAt(UUID id) {
        return jdbc.sql("SELECT created_at FROM orders WHERE id = :id").param("id", id).query(OffsetDateTime.class).single();
    }

    Stored load(UUID id) {
        return find(id, false);
    }

    Stored lock(UUID id) {
        return find(id, true);
    }

    private Stored find(UUID id, boolean lock) {
        String sql = "SELECT * FROM orders WHERE id = :id" + (lock ? " FOR UPDATE" : "");
        return jdbc.sql(sql).param("id", id).query((row, i) -> new Stored(id, row.getString("client_user_id"),
                row.getString("package"), row.getString("status"), row.getString("workflow_mode"),
                row.getObject("venue_slot_id", UUID.class), new Venue(row.getObject("venue_id", UUID.class),
                        row.getString("venue_name"), row.getString("venue_city")),
                row.getObject("referee_id", UUID.class), row.getString("discipline"), date(row, "fight_at"),
                date(row, "ends_at"), date(row, "capture_at"), price(row), row.getString("payment_token"),
                row.getString("correlation_id"), row.getString("failure_reason")))
                .optional().orElseThrow(() -> notFound("Unknown order."));
    }

    Detail detail(Stored order, boolean canCancel, boolean canRecordResult) {
        return new Detail(order.id(), order.packageType(), order.status(), order.startsAt(), order.price(),
                new ArrayList<>(fighters(order.id()).values()), order.venue(), new ArrayList<>(steps(order.id()).values()),
                jdbc.sql("""
                        SELECT id,type,step,detail->>'reason' reason,occurred_at FROM timeline_events
                        WHERE order_id = :id ORDER BY id
                        """).param("id", order.id()).query((row, i) -> new TimelineEvent(row.getLong("id"),
                        row.getString("type"), row.getString("step"), row.getString("reason"), date(row, "occurred_at"))).list(),
                order.failureReason(), canCancel, canRecordResult);
    }

    Map<String, Fighter> fighters(UUID id) {
        Map<String, Fighter> results = new LinkedHashMap<>();
        jdbc.sql("SELECT * FROM order_fighters WHERE order_id = :id ORDER BY step").param("id", id)
                .query((row, i) -> Map.entry(row.getString("step"), new Fighter(row.getObject("fighter_id", UUID.class),
                        row.getString("display_name"), row.getInt("price_cents"))))
                .list().forEach(entry -> results.put(entry.getKey(), entry.getValue()));
        return results;
    }

    Map<String, Step> steps(UUID id) {
        Map<String, Step> steps = new LinkedHashMap<>();
        jdbc.sql("SELECT * FROM saga_steps WHERE order_id = :id ORDER BY position")
                .param("id", id).query((row, i) -> new Step(row.getString("name"), row.getString("status"),
                        row.getString("reason"), date(row, "updated_at"), date(row, "deadline"),
                        row.getObject("resource_id", UUID.class), row.getInt("last_sequence"))).list()
                .forEach(step -> steps.put(step.name(), step));
        return steps;
    }

    void transition(Stored order, String status, String mode, String reason) {
        int changed = jdbc.sql("""
                UPDATE orders SET status = cast(:status as order_status),workflow_mode = :mode,failure_reason = :reason,
                    updated_at = now() WHERE id = :id AND (status::text,workflow_mode,failure_reason)
                        IS DISTINCT FROM (:status,:mode,:reason)
                """).param("id", order.id()).param("status", status).param("mode", mode)
                .param("reason", reason, Types.VARCHAR).update();
        if (changed > 0) timeline(order, status, null, reason);
    }

    void step(Stored order, String step, String status, String reason) {
        int changed = jdbc.sql("""
                UPDATE saga_steps SET status = cast(:status as step_status),reason = :reason,updated_at = now()
                WHERE order_id = :id AND name = :step AND (status::text,reason) IS DISTINCT FROM (:status,:reason)
                """).param("id", order.id()).param("step", step).param("status", status).param("reason", reason, Types.VARCHAR)
                .update();
        if (changed > 0) timeline(order, status, step, reason);
    }

    void observe(UUID order, String step, UUID resource, OffsetDateTime deadline, Integer sequence) {
        jdbc.sql("""
                UPDATE saga_steps SET resource_id = coalesce(:resource,resource_id),
                    deadline = coalesce(:deadline,deadline),last_sequence = coalesce(:sequence,last_sequence),updated_at = now()
                WHERE order_id = :id AND name = :step
                """).param("id", order).param("step", step).param("resource", resource, Types.OTHER)
                .param("deadline", deadline, Types.TIMESTAMP_WITH_TIMEZONE).param("sequence", sequence, Types.INTEGER).update();
    }

    boolean register(Event event) {
        return jdbc.sql("""
                INSERT INTO received_events(event_id,order_id,step,sequence) VALUES (:event,:order,:step,:sequence)
                ON CONFLICT DO NOTHING
                """).param("event", event.eventId()).param("order", event.orderId()).param("step", event.step())
                .param("sequence", event.sequence()).update() == 1;
    }

    void timeline(Stored order, String type, String step, String reason) {
        jdbc.sql("""
                INSERT INTO timeline_events(order_id,type,step,detail,correlation_id)
                VALUES (:id,:type,:step,jsonb_build_object('reason',cast(:reason as text)),:correlation)
                """).param("id", order.id()).param("type", type).param("step", step, Types.VARCHAR)
                .param("reason", reason, Types.VARCHAR).param("correlation", order.correlation(), Types.VARCHAR).update();
    }

    void erasePaymentToken(UUID id) {
        jdbc.sql("UPDATE orders SET payment_token = NULL WHERE id = :id AND payment_token IS NOT NULL")
                .param("id", id).update();
    }

    void enqueue(UUID id, String action, OffsetDateTime due) {
        jdbc.sql("""
                INSERT INTO order_jobs(order_id,action,due_at) VALUES (:id,:action,:due)
                ON CONFLICT(order_id,action) DO NOTHING
                """).param("id", id).param("action", action).param("due", due).update();
    }

    void dropUnstarted(UUID id, String keep) {
        jdbc.sql("""
                UPDATE order_jobs SET done = true WHERE order_id = :id AND attempts = 0 AND NOT done AND action <> :keep
                  AND action IN ('FIGHTER','FIGHTER_A','FIGHTER_B','VENUE','PREAUTH','VENUE_CONFIRM','CAPTURE')
                """).param("id", id).param("keep", keep).update();
    }

    boolean open(UUID id, String action) {
        return jdbc.sql("SELECT EXISTS (SELECT 1 FROM order_jobs WHERE order_id = :id AND action = :action AND NOT done)")
                .param("id", id).param("action", action).query(Boolean.class).single();
    }

    Optional<Job> take() {
        return jdbc.sql("""
                WITH pending AS (
                    SELECT order_id,action FROM order_jobs WHERE NOT done AND due_at <= now()
                    ORDER BY due_at,order_id,action LIMIT 1 FOR UPDATE SKIP LOCKED
                )
                UPDATE order_jobs j SET due_at = now() + interval '30 seconds', lease_id = gen_random_uuid(),
                    attempts = attempts + 1
                FROM pending p WHERE (j.order_id,j.action) = (p.order_id,p.action)
                RETURNING j.order_id,j.action,j.idempotency_key,j.lease_id,j.attempts
                """).query((row, i) -> new Job(row.getObject("order_id", UUID.class), row.getString("action"),
                row.getObject("idempotency_key", UUID.class), row.getObject("lease_id", UUID.class), row.getInt("attempts")))
                .optional();
    }

    boolean ownLease(Job job) {
        return jdbc.sql("""
                SELECT lease_id FROM order_jobs WHERE order_id = :id AND action = :action AND NOT done FOR UPDATE
                """).param("id", job.orderId()).param("action", job.action()).query(UUID.class)
                .optional().filter(job.lease()::equals).isPresent();
    }

    void close(UUID id, String action) {
        jdbc.sql("UPDATE order_jobs SET done = true WHERE order_id = :id AND action = :action AND NOT done")
                .param("id", id).param("action", action).update();
    }

    void defer(Job job, int seconds) {
        jdbc.sql("""
                UPDATE order_jobs SET due_at = now() + make_interval(secs => :seconds),lease_id = NULL
                WHERE order_id = :id AND action = :action AND lease_id = :lease
                """).param("id", job.orderId()).param("action", job.action()).param("lease", job.lease())
                .param("seconds", seconds).update();
    }

    private Accepted accepted(String value) {
        try {
            return json.readValue(value, Accepted.class);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Cannot read stored response", e);
        }
    }

    String encode(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Cannot serialize order data", e);
        }
    }

    private static OffsetDateTime date(ResultSet row, String name) throws SQLException {
        return row.getObject(name, OffsetDateTime.class);
    }

    private static Price price(ResultSet row) throws SQLException {
        return new Price(Money.eur(row.getInt("price_fighters_cents")), Money.eur(row.getInt("price_venue_cents")),
                Money.eur(row.getInt("price_referee_cents")), Money.eur(row.getInt("price_insurance_cents")),
                Money.eur(row.getInt("price_fees_cents")), Money.eur(row.getInt("price_total_cents")));
    }

    record Replay(String hash, Accepted response) {}
    record Stored(UUID id, String subject, String packageType, String status, String mode, UUID slotId, Venue venue,
                  UUID refereeId, String discipline, OffsetDateTime startsAt, OffsetDateTime endsAt,
                  OffsetDateTime captureAt, Price price, String paymentToken, String correlation, String failureReason) {}
}
