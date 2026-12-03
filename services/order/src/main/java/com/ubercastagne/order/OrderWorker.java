package com.ubercastagne.order;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClientResponseException;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static com.ubercastagne.order.OrderModels.*;
import static com.ubercastagne.order.OrderParticipants.Share;

@Component
class OrderWorker implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(OrderWorker.class);
    private final ExecutorService executor = Executors.newFixedThreadPool(4);
    private final OrderStore store;
    private final OrderParticipants participants;
    private final OrderWorkflow workflow;

    OrderWorker(OrderStore store, OrderParticipants participants, OrderWorkflow workflow) {
        this.store = store;
        this.participants = participants;
        this.workflow = workflow;
    }

    @Scheduled(fixedDelay = 300)
    void tick() {
        var batch = new ArrayList<CompletableFuture<Void>>();
        for (int i = 0; i < 4; i++) {
            var job = store.take();
            if (job.isEmpty()) break;
            batch.add(CompletableFuture.runAsync(() -> perform(job.get()), executor));
        }
        CompletableFuture.allOf(batch.toArray(CompletableFuture[]::new)).join();
    }

    @Scheduled(fixedDelay = 3600000)
    void purgeRequests() {
        store.purgeRequests();
    }

    private void perform(Job job) {
        try {
            var order = store.load(job.orderId());
            var steps = store.steps(job.orderId());
            var step = steps.get(job.action());
            if (step.resourceId() != null && isPayment(job.action())) {
                Event latest = participants.latestPaymentEvent(step.resourceId(), job.action());
                if (latest != null && latest.sequence() > step.sequence()) {
                    workflow.receive(job.orderId(), latest);
                }
            }
            Observation observation = switch (job.action()) {
                case "FIGHTER", "FIGHTER_A", "FIGHTER_B" -> participants.booking(job, order,
                        store.fighters(order.id()).get(job.action()).id(), steps.get(job.action()).resourceId());
                case "RELEASE_FIGHTER", "RELEASE_FIGHTER_A", "RELEASE_FIGHTER_B" -> participants.releaseFighter(job,
                        steps.get(job.action().substring("RELEASE_".length())).resourceId(), order.correlation());
                case "VENUE" -> participants.hold(job, order);
                case "VENUE_CONFIRM", "VENUE_RELEASE" -> participants.venueAction(job, steps.get("VENUE").resourceId(),
                        order.correlation());
                case "PREAUTH", "CAPTURE", "RELEASE", "REFUND", "PAYOUT" -> participants.payment(job, order,
                        steps.get("PREAUTH").resourceId(), steps.get(job.action()).resourceId() != null,
                        job.action().equals("PAYOUT") ? shares(order) : null);
                default -> throw new IllegalStateException("Unknown order job.");
            };
            workflow.settled(job, observation);
        } catch (RestClientResponseException error) {
            workflow.rejected(job, error.getStatusCode().value());
        } catch (RuntimeException error) {
            LOG.warn("Order {} action {} attempt {} failed ({})", job.orderId(), job.action(), job.attempts(),
                    error.getClass().getSimpleName());
            workflow.retry(job);
        }
    }

    private static boolean isPayment(String action) {
        return switch (action) {
            case "PREAUTH", "CAPTURE", "RELEASE", "REFUND", "PAYOUT" -> true;
            default -> false;
        };
    }

    private List<Share> shares(OrderStore.Stored order) {
        var shares = new ArrayList<Share>();
        store.fighters(order.id()).values().forEach(fighter ->
                shares.add(new Share("FIGHTER", fighter.id(), Money.eur(fighter.priceCents()))));
        shares.add(new Share("VENUE", order.venue().id(), order.price().venue()));
        shares.add(new Share("REFEREE", order.refereeId(), order.price().referee()));
        int platform = Math.addExact(order.price().insurance().amount(), order.price().fees().amount());
        if (platform > 0) shares.add(new Share("PLATFORM", null, Money.eur(platform)));
        return shares;
    }

    @Override
    public void close() {
        executor.shutdown();
    }
}
