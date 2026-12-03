package com.ubercastagne.order;

import com.ubercastagne.security.BackendClient;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.util.UriComponentsBuilder;

import java.net.URI;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

import static com.ubercastagne.order.OrderModels.*;

@Component
class OrderParticipants {
    private final BackendClient http;
    private final OrderProperties config;

    OrderParticipants(OrderProperties config, @Value("${castagne.auth.internal-secret:}") String secret) {
        this.config = config;
        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(1));
        factory.setReadTimeout(Duration.ofSeconds(2));
        http = new BackendClient(RestClient.builder().requestFactory(factory).build(), "order", secret);
    }

    VenueQuote venueQuote(UUID slot) {
        return http.get(config.venues().resolve("/internal/venues/slots/" + slot + "/quote"))
                .retrieve().body(VenueQuote.class);
    }

    FighterQuote fighterQuote(UUID fighter, Selection selection, VenueQuote slot) {
        URI uri = UriComponentsBuilder.fromUri(config.catalogue())
                .path("/internal/catalogue/fighters/{id}/quote")
                .queryParam("package", "{package}").queryParam("discipline", "{discipline}")
                .queryParam("startsAt", "{start}").queryParam("endsAt", "{end}").encode()
                .buildAndExpand(fighter, selection.packageType(), selection.discipline(), slot.startsAt(), slot.endsAt())
                .toUri();
        return http.get(uri).retrieve().body(FighterQuote.class);
    }

    Observation booking(Job job, OrderStore.Stored order, UUID fighter, UUID resource) {
        Booking result = resource == null
                ? post(config.catalogue(), "/internal/catalogue/bookings", job,
                    new BookingRequest(order.id(), fighter, job.action(), order.packageType(), order.discipline(),
                            order.startsAt(), order.endsAt()), order.correlation(), Booking.class)
                : http.get(config.catalogue().resolve("/internal/catalogue/bookings/" + resource))
                    .retrieve().body(Booking.class);
        return new Observation(result.id(), result.status(), result.deadline(), null);
    }

    Observation releaseFighter(Job job, UUID resource, String correlation) {
        Booking booking = post(config.catalogue(), "/internal/catalogue/bookings/" + resource + "/release",
                job, null, correlation, Booking.class);
        return new Observation(booking.id(), "DONE", null, null);
    }

    Observation hold(Job job, OrderStore.Stored order) {
        Hold hold = post(config.venues(), "/internal/venues/holds", job,
                new HoldRequest(order.id(), order.slotId()), order.correlation(), Hold.class);
        return new Observation(hold.id(), hold.status(), hold.expiresAt(), null);
    }

    Observation venueAction(Job job, UUID hold, String correlation) {
        String action = job.action().equals("VENUE_CONFIRM") ? "confirm" : "release";
        Hold result = post(config.venues(), "/internal/venues/holds/" + hold + "/" + action,
                job, null, correlation, Hold.class);
        return new Observation(result.id(), "DONE", result.expiresAt(), null);
    }

    Event latestPaymentEvent(UUID payment, String step) {
        return http.get(config.payment().resolve("/internal/payments/" + payment + "/events/" + step + "/latest"))
                .retrieve().body(Event.class);
    }

    Observation payment(Job job, OrderStore.Stored order, UUID payment, boolean submitted, List<Share> shares) {
        Payment result;
        String path = "/internal/payments";
        if (submitted) {
            result = http.get(config.payment().resolve(path + "/" + payment)).retrieve().body(Payment.class);
        } else if (job.action().equals("PREAUTH")) {
            result = post(config.payment(), path, job, new Preauth(order.id(), order.price().total(), order.paymentToken(),
                    order.captureAt(), config.callbackBase() + "/internal/orders/" + order.id() + "/events"),
                    order.correlation(), Payment.class);
        } else {
            String endpoint = switch (job.action()) {
                case "CAPTURE" -> "capture";
                case "RELEASE" -> "release";
                case "REFUND" -> "refund";
                case "PAYOUT" -> "payouts";
                default -> throw new IllegalArgumentException("Unexpected payment action " + job.action());
            };
            result = post(config.payment(), path + "/" + payment + "/" + endpoint, job,
                    shares == null ? null : new Payouts(shares), order.correlation(), Payment.class);
        }
        if (!order.id().equals(result.orderId()) || (payment != null && !payment.equals(result.id()))) {
            throw new IllegalStateException("Payment returned a different order or resource.");
        }
        return new Observation(result.id(), result.status(), null, null);
    }

    private <T> T post(URI base, String path, Job job, Object body, String correlation, Class<T> type) {
        return http.post(base.resolve(path), job.key().toString(), body, correlation).retrieve().body(type);
    }

    record VenueQuote(UUID slotId, UUID venueId, String name, String city, int priceCents, String currency,
                      OffsetDateTime startsAt, OffsetDateTime endsAt, boolean available, List<String> disciplines) {}
    record FighterQuote(UUID fighterId, String displayName, int priceCents, String currency, boolean available) {}
    record BookingRequest(UUID orderId, UUID fighterId, String step, String packageType, String discipline,
                          OffsetDateTime startsAt, OffsetDateTime endsAt) {}
    record HoldRequest(UUID orderId, UUID slotId) {}
    record Preauth(UUID orderId, Money amount, String paymentToken, OffsetDateTime captureAt, String callbackUrl) {}
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    record Share(String beneficiaryType, UUID beneficiaryId, Money amount) {}
    record Payouts(List<Share> shares) {}
}
