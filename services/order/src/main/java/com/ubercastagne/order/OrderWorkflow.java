package com.ubercastagne.order;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static com.ubercastagne.order.OrderModels.*;
import static com.ubercastagne.security.ApiSupport.*;

@Service
class OrderWorkflow {
    private static final Logger LOG = LoggerFactory.getLogger(OrderWorkflow.class);
    private static final Set<String> FIGHTERS = Set.of("FIGHTER", "FIGHTER_A", "FIGHTER_B");
    private static final Map<String, Set<String>> OUTCOMES = Map.of(
            "PREAUTH", Set.of("AUTHORISED", "REFUSED", "PENDING"),
            "PREAUTH_RENEWAL", Set.of("AUTHORISED", "REFUSED"),
            "CAPTURE", Set.of("CAPTURED", "REFUSED"),
            "RELEASE", Set.of("RELEASED", "FAILED"),
            "REFUND", Set.of("REFUNDED", "REFUSED"),
            "PAYOUT", Set.of("PAID_OUT", "FAILED"));
    private static final Map<String, String> PAYMENT_SUCCESS = Map.of("PREAUTH", "AUTHORISED", "CAPTURE", "CAPTURED",
            "RELEASE", "RELEASED", "REFUND", "REFUNDED", "PAYOUT", "PAID_OUT");

    private final OrderStore store;

    OrderWorkflow(OrderStore store) {
        this.store = store;
    }

    static String caller(String step) {
        if (FIGHTERS.contains(step)) return "catalogue";
        if (OUTCOMES.containsKey(step)) return "payment";
        throw badRequest("Unknown callback step.");
    }

    @Transactional
    public void receive(UUID id, Event event) {
        if (!id.equals(event.orderId()) || event.eventId() == null || event.resourceId() == null
                || event.sequence() == null || event.sequence() <= 0 || event.occurredAt() == null) {
            throw badRequest("Invalid callback event.");
        }
        String step = event.step();
        Set<String> outcomes = FIGHTERS.contains(step) ? Set.of("ACCEPTED", "DECLINED", "EXPIRED", "WITHDRAWN") : OUTCOMES.get(step);
        if (event.outcome() == null || outcomes == null || !outcomes.contains(event.outcome())) {
            throw badRequest("Invalid callback outcome.");
        }
        var order = store.lock(id);
        var steps = store.steps(id);
        String expectedStep = step.equals("PREAUTH_RENEWAL") ? "PREAUTH" : step;
        var current = steps.get(expectedStep);
        if (current == null || current.status().equals("NOT_STARTED")) {
            throw conflict("The callback step has not started.");
        }
        Step payment = steps.get("PREAUTH");
        UUID expectedResource = FIGHTERS.contains(step) ? current.resourceId() : payment.resourceId();
        if (expectedResource != null && !expectedResource.equals(event.resourceId())) {
            throw conflict("The callback resource does not belong to this order.");
        }
        if (!store.register(event)) return;
        if (step.equals("PREAUTH_RENEWAL")) {
            store.timeline(order, "PAYMENT_RENEWAL_" + event.outcome(), step, event.reason());
            return;
        }
        if (event.sequence() <= current.sequence()) return;
        if (event.outcome().equals("WITHDRAWN")) {
            store.observe(id, step, event.resourceId(), null, event.sequence());
            if (order.mode().equals("ACTIVE") && !order.status().equals("COMPLETED")
                    && steps.get("PAYOUT").status().equals("NOT_STARTED")) {
                finish(order, step, "FAILED", "The fighter withdrew.");
                stop(order, "REFUND", "The fighter withdrew. The order was cancelled.");
            }
            return;
        }
        if (!current.status().equals("PENDING")) {
            store.observe(id, step, event.resourceId(), null, event.sequence());
            return;
        }
        store.observe(id, step, event.resourceId(), null, event.sequence());
        if (step.equals("PREAUTH")) store.erasePaymentToken(id);
        String next = status(step, event.outcome());
        if (!next.equals("PENDING")) {
            finish(order, step, next, reason(step, event.outcome(), event.reason()));
        } else if (step.equals("PREAUTH") && order.mode().equals("ACTIVE")) {
            store.transition(order, "PAYMENT_PENDING", order.mode(), event.reason());
        }
        plan(store.load(id));
    }

    @Transactional
    public void settled(Job job, Observation observation) {
        var order = store.lock(job.orderId());
        if (!store.ownLease(job)) return;
        var current = store.steps(order.id()).get(job.action());
        if (current.resourceId() != null && !current.resourceId().equals(observation.resource())) {
            throw new IllegalStateException("The worker received a different resource.");
        }
        store.observe(order.id(), job.action(), observation.resource(), observation.deadline(), null);
        if (job.action().equals("PREAUTH")) store.erasePaymentToken(order.id());
        String next = status(job.action(), observation.outcome());
        if (next.equals("PENDING")) {
            store.defer(job, 5);
            if (job.action().equals("PREAUTH") && observation.outcome().equals("PENDING_PROVIDER")
                    && order.mode().equals("ACTIVE")) {
                store.transition(order, "PAYMENT_PENDING", order.mode(), "Waiting for the payment provider.");
            }
        } else {
            finish(order, job.action(), next, reason(job.action(), observation.outcome(), observation.reason()));
        }
        plan(store.load(order.id()));
    }

    private void finish(OrderStore.Stored order, String action, String status, String reason) {
        store.step(order, action, status, reason);
        store.close(order.id(), action);
        if (!status.equals("DONE")) return;
        String original = switch (action) {
            case "RELEASE" -> "PREAUTH";
            case "REFUND" -> "CAPTURE";
            case "VENUE_RELEASE" -> "VENUE";
            case "RELEASE_FIGHTER", "RELEASE_FIGHTER_A", "RELEASE_FIGHTER_B" -> action.substring("RELEASE_".length());
            default -> null;
        };
        if (original != null) store.step(order, original, "COMPENSATED", action + " completed.");
    }

    @Transactional
    public void rejected(Job job, int httpStatus) {
        var order = store.lock(job.orderId());
        if (!store.ownLease(job)) return;
        if (List.of(400, 404, 409, 422).contains(httpStatus) && !compensation(job.action())) {
            store.step(order, job.action(), "FAILED", "The participant refused " + job.action() + " (HTTP " + httpStatus + ").");
            store.close(order.id(), job.action());
            plan(order);
        } else {
            retryLocked(job, order);
        }
    }

    @Transactional
    public void retry(Job job) {
        var order = store.lock(job.orderId());
        if (store.ownLease(job)) retryLocked(job, order);
    }

    private void retryLocked(Job job, OrderStore.Stored order) {
        store.defer(job, Math.min(60, 1 << Math.min(job.attempts(), 6)));
        if (job.attempts() == 1) {
            LOG.warn("Order {} will retry {}", order.id(), job.action());
        }
        if (order.mode().equals("ACTIVE") && job.action().equals("PREAUTH")) {
            store.transition(order, "PAYMENT_PENDING", "ACTIVE", "Waiting for the payment service.");
        }
        plan(store.load(order.id()));
    }

    void plan(OrderStore.Stored order) {
        var steps = store.steps(order.id());
        if (!order.mode().equals("ACTIVE")) {
            compensate(order, steps);
            return;
        }
        var now = OffsetDateTime.now();
        var primary = steps.values().stream().filter(step -> !compensation(step.name())).toList();
        var failure = primary.stream().filter(step -> Set.of("FAILED", "EXPIRED").contains(step.status())
                && !step.name().equals("PAYOUT")).findFirst();
        if (failure.isPresent()) {
            stop(order, "FAIL", failure.get().reason());
            return;
        }
        if (!done(steps, "VENUE_CONFIRM")) {
            var hold = steps.get("VENUE");
            if (!now.isBefore(order.startsAt()) || (hold.deadline() != null && !now.isBefore(hold.deadline()))) {
                stop(order, "FAIL", "The time to confirm the reservation has expired.");
                return;
            }
        }

        List<Step> fighters = primary.stream().filter(step -> FIGHTERS.contains(step.name())).toList();
        if (fighters.stream().anyMatch(step -> !step.status().equals("DONE"))) {
            for (Step fighter : fighters) {
                if (fighter.status().equals("PENDING") && fighter.deadline() != null
                        && !now.isBefore(fighter.deadline())) {
                    stop(order, "FAIL", "A fighter did not respond before the booking deadline.");
                    return;
                }
                if (fighter.status().equals("NOT_STARTED")) {
                    store.observe(order.id(), fighter.name(), null, now.plusHours(24), null);
                    start(order, steps, fighter.name(), now);
                }
            }
            return;
        }
        if (!done(steps, "VENUE")) {
            start(order, steps, "VENUE", now);
            return;
        }
        if (!done(steps, "REFEREE")) {
            if (!store.assignReferee(order)) {
                store.step(order, "REFEREE", "FAILED", "The quoted referee is no longer available.");
                stop(order, "FAIL", "The quoted referee is no longer available.");
                return;
            }
            store.step(order, "REFEREE", "DONE", null);
            store.step(order, "INSURANCE", "DONE", "Insurance registered for the demonstration.");
        }
        if (!done(steps, "PREAUTH")) {
            start(order, steps, "PREAUTH", now);
        } else if (!done(steps, "VENUE_CONFIRM")) {
            start(order, steps, "VENUE_CONFIRM", now);
        } else if (!done(steps, "CAPTURE")) {
            store.transition(order, "CONFIRMED", "ACTIVE", null);
            start(order, steps, "CAPTURE", order.captureAt());
        } else if (!done(steps, "RESULT")) {
            store.transition(order, "PAID", "ACTIVE", null);
            store.step(order, "RESULT", "PENDING", "Waiting for the assigned referee.");
        } else if (done(steps, "PAYOUT")) {
            store.transition(order, "COMPLETED", "ACTIVE", null);
        } else {
            start(order, steps, "PAYOUT", now);
        }
    }

    void stop(OrderStore.Stored order, String mode, String reason) {
        // Keep the effective state until any in-flight call and its compensation are resolved.
        store.transition(order, order.status(), mode, reason);
        compensate(store.load(order.id()), store.steps(order.id()));
    }

    private void compensate(OrderStore.Stored order, Map<String, Step> steps) {
        UUID id = order.id();
        boolean charge = order.mode().equals("CANCEL") && done(steps, "VENUE_CONFIRM")
                && !OffsetDateTime.now().isBefore(order.captureAt()) && !"FAILED".equals(steps.get("CAPTURE").status());
        store.dropUnstarted(id, charge ? "CAPTURE" : "");
        if (store.open(id, "CAPTURE")) return;

        Step payment = steps.get("PREAUTH");
        if (compensationPending(order, payment, "PREAUTH")) return;
        if (done(steps, "CAPTURE") || done(steps, "REFUND")) {
            if (!order.mode().equals("CANCEL") && !finished(steps, "REFUND")) {
                enqueueCompensation(order, steps, "REFUND");
                return;
            }
        } else if (payment.resourceId() != null && !finished(steps, "RELEASE")) {
            enqueueCompensation(order, steps, "RELEASE");
            return;
        }

        // A hold must not be released before its confirmation call has settled.
        if (store.open(id, "VENUE_CONFIRM")) return;
        Step venue = steps.get("VENUE");
        if (compensationPending(order, venue, "VENUE")) return;
        store.releaseReferee(id);
        if (venue.resourceId() != null && !done(steps, "VENUE_RELEASE")) {
            enqueueCompensation(order, steps, "VENUE_RELEASE");
            return;
        }

        boolean waiting = false;
        for (Step fighter : steps.values()) {
            if (!FIGHTERS.contains(fighter.name())) continue;
            if (compensationPending(order, fighter, fighter.name())) {
                waiting = true;
            } else if (fighter.resourceId() != null && !Set.of("FAILED", "EXPIRED").contains(fighter.status())
                    && !done(steps, "RELEASE_" + fighter.name())) {
                enqueueCompensation(order, steps, "RELEASE_" + fighter.name());
                waiting = true;
            }
        }
        if (!waiting) {
            store.erasePaymentToken(id);
            boolean compensationFailed = failed(steps, "REFUND") || failed(steps, "RELEASE");
            store.transition(order, order.mode().equals("FAIL") || compensationFailed ? "FAILED" : "CANCELLED",
                    order.mode(), compensationFailed ? "An attempted payment compensation was refused." : order.failureReason());
        }
    }

    private boolean compensationPending(OrderStore.Stored order, Step step, String action) {
        if (!store.open(order.id(), action)) return false;
        if (step.resourceId() == null) return true;
        store.close(order.id(), action);
        return false;
    }

    private void enqueueCompensation(OrderStore.Stored order, Map<String, Step> steps, String action) {
        if (!steps.containsKey(action)) {
            store.insertCompensationStep(order.id(), action);
            var pending = store.steps(order.id());
            start(order, pending, action, OffsetDateTime.now());
        }
    }

    private void start(OrderStore.Stored order, Map<String, Step> steps, String name, OffsetDateTime due) {
        if (steps.get(name).status().equals("NOT_STARTED")) {
            store.step(order, name, "PENDING", null);
            store.enqueue(order.id(), name, due);
        }
    }

    static boolean done(Map<String, Step> steps, String step) {
        return steps.get(step) != null && steps.get(step).status().equals("DONE");
    }

    static boolean compensation(String action) {
        return action.startsWith("RELEASE") || action.equals("REFUND") || action.equals("VENUE_RELEASE");
    }

    private static boolean failed(Map<String, Step> steps, String name) {
        return steps.get(name) != null && steps.get(name).status().equals("FAILED");
    }

    private static boolean finished(Map<String, Step> steps, String name) {
        return done(steps, name) || failed(steps, name);
    }

    private static String status(String step, String outcome) {
        if (FIGHTERS.contains(step)) {
            return switch (outcome) {
                case "ACCEPTED" -> "DONE";
                case "EXPIRED" -> "EXPIRED";
                case "DECLINED", "CANCELLED" -> "FAILED";
                default -> "PENDING";
            };
        }
        if (step.equals("VENUE")) return outcome.equals("HELD") ? "DONE" : "EXPIRED";
        if (outcome.equals("DONE") || outcome.equals(PAYMENT_SUCCESS.get(step))) return "DONE";
        if (step.equals("PREAUTH") && outcome.equals("REFUSED")) return "FAILED";
        if (step.equals("PREAUTH") && outcome.equals("RELEASED")) return "FAILED";
        if (Set.of("CAPTURE", "PAYOUT", "REFUND", "RELEASE").contains(step)
                && Set.of("REFUSED", "FAILED").contains(outcome)) {
            return "FAILED";
        }
        return "PENDING";
    }

    private static String reason(String step, String outcome, String provided) {
        if (provided != null && !provided.isBlank()) return provided.substring(0, Math.min(provided.length(), 500));
        return switch (status(step, outcome)) {
            case "FAILED" -> step + " was refused.";
            case "EXPIRED" -> step + " expired.";
            default -> null;
        };
    }
}
