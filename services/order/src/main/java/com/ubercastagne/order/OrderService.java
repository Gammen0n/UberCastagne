package com.ubercastagne.order;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.server.ResponseStatusException;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

import static com.ubercastagne.order.OrderModels.*;
import static com.ubercastagne.security.ApiSupport.*;

@Service
class OrderService {
    private final OrderStore store;
    private final OrderParticipants participants;
    private final OrderWorkflow workflow;
    private final OrderProperties config;
    private final TransactionTemplate transactions;

    OrderService(OrderStore store, OrderParticipants participants, OrderWorkflow workflow, OrderProperties config,
                 TransactionTemplate transactions) {
        this.store = store;
        this.participants = participants;
        this.workflow = workflow;
        this.config = config;
        this.transactions = transactions;
    }

    Quote quote(Selection input) {
        Selection selection = normalized(input);
        try {
            var slot = participants.venueQuote(selection.slotId());
            if (!slot.available() || !slot.startsAt().isAfter(OffsetDateTime.now())) {
                throw conflict("This venue slot is no longer available.");
            }
            if (!slot.disciplines().contains(selection.discipline())) {
                throw conflict("This venue does not support the requested discipline.");
            }
            requireEur(slot.currency());
            var fighters = new ArrayList<Fighter>();
            for (UUID id : selection.fighterIds()) {
                var fighter = participants.fighterQuote(id, selection, slot);
                if (!fighter.available()) throw conflict("A fighter is unavailable for this slot.");
                requireEur(fighter.currency());
                fighters.add(new Fighter(id, fighter.displayName(), fighter.priceCents()));
            }
            Referee referee = store.quoteReferee(slot, selection.discipline());
            int fightersPrice = fighters.stream().mapToInt(Fighter::priceCents).reduce(0, Math::addExact);
            int base = Math.addExact(Math.addExact(fightersPrice, slot.priceCents()), referee.priceCents());
            int fees = Math.toIntExact(((long) base * config.feeBasisPoints() + 5000) / 10000);
            int total = Math.addExact(Math.addExact(base, fees), config.insuranceCents());
            Price price = new Price(Money.eur(fightersPrice), Money.eur(slot.priceCents()), Money.eur(referee.priceCents()),
                    Money.eur(config.insuranceCents()), Money.eur(fees), Money.eur(total));
            return new Quote(new Venue(slot.venueId(), slot.name(), slot.city()), slot.slotId(), slot.startsAt(),
                    slot.endsAt(), fighters, referee, price);
        } catch (RestClientResponseException error) {
            if (Set.of(400, 404, 409).contains(error.getStatusCode().value())) {
                throw conflict("A fighter or a venue slot no longer matches the order.");
            }
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "A participant is temporarily unavailable.");
        } catch (RestClientException error) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "A participant is temporarily unavailable.");
        }
    }

    Accepted create(String subject, UUID key, Creation request, String correlation) {
        Selection selection = normalized(request.selection());
        if (request.paymentToken() == null || request.paymentToken().isBlank() || request.paymentToken().length() > 255
                || request.quotedTotalCents() == null || request.quotedTotalCents() <= 0) {
            throw badRequest("An opaque payment token and the accepted total are required.");
        }
        var body = new Creation(selection.packageType(), selection.fighterIds(), selection.slotId(), selection.discipline(),
                request.paymentToken(), request.quotedTotalCents());
        String hash = hash(store.encode(body));
        var existing = store.replay(subject, "CREATE", key);
        if (existing.isPresent()) return replay(existing.get(), hash);
        Quote quote;
        try {
            quote = quote(selection);
        } catch (ResponseStatusException exception) {
            var concurrent = store.replay(subject, "CREATE", key);
            if (concurrent.isPresent()) return replay(concurrent.get(), hash);
            throw exception;
        }
        Quote confirmedQuote = quote;
        return transactions.execute(status -> {
            store.lockRequest(subject, "CREATE", key);
            var prior = store.replay(subject, "CREATE", key);
            if (prior.isPresent()) return replay(prior.get(), hash);
            if (confirmedQuote.price().total().amount() != body.quotedTotalCents()) {
                throw conflict("The total changed. Request and accept a new quote.");
            }
            UUID id = store.create(subject, hash, key, body, confirmedQuote, correlation);
            var order = store.lock(id);
            workflow.plan(order);
            var response = new Accepted(id, store.load(id).status());
            store.record(subject, "CREATE", key, hash, response);
            return response;
        });
    }

    @Transactional(readOnly = true, isolation = org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    public Detail detail(String subject, UUID id, boolean referee) {
        var order = store.load(id);
        boolean owner = order.subject().equals(subject);
        boolean assigned = referee && store.assignedReferee(order, subject);
        if (!owner && !assigned) throw notFound("Unknown order.");
        return store.detail(order, owner && canCancel(order, OffsetDateTime.now()),
                assigned && canRecordResult(order, store.steps(id)));
    }

    @Transactional
    public Accepted cancel(String subject, UUID id, UUID key) {
        String operation = "CANCEL:" + id;
        String hash = hash(operation);
        store.lockRequest(subject, operation, key);
        var prior = store.replay(subject, operation, key);
        if (prior.isPresent()) return replay(prior.get(), hash);
        var order = store.lock(id);
        if (!order.subject().equals(subject)) throw notFound("Unknown order.");
        var now = OffsetDateTime.now();
        if (!canCancel(order, now)) throw conflict("This order can no longer be cancelled by the client.");
        String mode = now.isAfter(order.captureAt()) ? "CANCEL" : "REFUND";
        workflow.stop(order, mode, "Cancelled by the client.");
        var response = new Accepted(id, store.load(id).status());
        store.record(subject, operation, key, hash, response);
        return response;
    }

    @Transactional
    public Accepted platformCancel(String subject, UUID id, UUID key, String reason) {
        if (reason == null || reason.isBlank() || reason.length() > 500) {
            throw badRequest("An explanation of the cancellation is required.");
        }
        String operation = "PLATFORM_CANCEL:" + id;
        String hash = hash(reason);
        store.lockRequest(subject, operation, key);
        var prior = store.replay(subject, operation, key);
        if (prior.isPresent()) return replay(prior.get(), hash);
        var order = store.lock(id);
        if (!order.mode().equals("ACTIVE") || !store.steps(id).get("PAYOUT").status().equals("NOT_STARTED")) {
            throw conflict("This order can no longer be cancelled by the platform.");
        }
        workflow.stop(order, "REFUND", reason);
        var response = new Accepted(id, store.load(id).status());
        store.record(subject, operation, key, hash, response);
        return response;
    }

    private static boolean canCancel(OrderStore.Stored order, OffsetDateTime now) {
        return order.mode().equals("ACTIVE") && order.captureAt() != null && now.isBefore(order.startsAt())
                && !Set.of("FAILED", "CANCELLED", "COMPLETED").contains(order.status());
    }

    private static boolean canRecordResult(OrderStore.Stored order, java.util.Map<String, Step> steps) {
        return order.mode().equals("ACTIVE") && order.status().equals("PAID")
                && steps.containsKey("RESULT") && steps.get("RESULT").status().equals("PENDING")
                && !OffsetDateTime.now().isBefore(order.startsAt());
    }

    @Transactional
    public Accepted result(String subject, UUID id, UUID key, Result result) {
        validateResult(result);
        String operation = "RESULT:" + id;
        String hash = hash(store.encode(result));
        store.lockRequest(subject, operation, key);
        var prior = store.replay(subject, operation, key);
        if (prior.isPresent()) return replay(prior.get(), hash);
        var order = store.lock(id);
        if (!store.assignedReferee(order, subject)) throw notFound("Unknown order.");
        var steps = store.steps(id);
        if (!canRecordResult(order, steps)) {
            throw conflict("A result cannot be recorded at this stage.");
        }
        if (result.winnerFighterId() != null && store.fighters(id).values().stream()
                .noneMatch(fighter -> fighter.id().equals(result.winnerFighterId()))) {
            throw badRequest("The winner must be one of the booked fighters.");
        }
        store.saveResult(order, result);
        store.step(order, "RESULT", "DONE", null);
        if ("NO_SHOW".equals(result.outcome())) {
            workflow.stop(order, "REFUND", "Fighter no-show recorded by the referee.");
        } else {
            workflow.plan(order);
        }
        var response = new Accepted(id, store.load(id).status());
        store.record(subject, operation, key, hash, response);
        return response;
    }

    private static void validateResult(Result result) {
        if (result.outcome() == null || !Set.of("WIN", "DRAW", "NO_CONTEST", "NO_SHOW").contains(result.outcome())
                || result.decision() == null || result.decision().isBlank() || result.decision().length() > 500
                || ("WIN".equals(result.outcome()) != (result.winnerFighterId() != null))
                || (result.rounds() != null && (result.rounds() < 0 || result.rounds() > Short.MAX_VALUE))) {
            throw badRequest("Invalid fight result.");
        }
    }

    private static Selection normalized(Selection value) {
        String discipline = value.discipline() == null ? "" : value.discipline().strip().toUpperCase(Locale.ROOT);
        String type = value.packageType();
        if (type == null || !Set.of("DUEL", "SHOW").contains(type) || value.slotId() == null
                || !discipline.matches("[A-Z][A-Z_]{1,39}") || value.fighterIds() == null
                || value.fighterIds().size() != ("DUEL".equals(type) ? 1 : 2)
                || value.fighterIds().stream().anyMatch(java.util.Objects::isNull)
                || new HashSet<>(value.fighterIds()).size() != value.fighterIds().size()) {
            throw badRequest("Select a slot, a discipline and one fighter for Duel or two distinct fighters for Show.");
        }
        return new Selection(type, List.copyOf(value.fighterIds()), value.slotId(), discipline);
    }

    private static void requireEur(String currency) {
        if (!"EUR".equals(currency)) throw conflict("The order must be priced in EUR.");
    }

    private static Accepted replay(OrderStore.Replay replay, String hash) {
        verifyReplay(replay.hash(), hash);
        return replay.response();
    }
}
