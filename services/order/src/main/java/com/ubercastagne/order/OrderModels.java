package com.ubercastagne.order;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

final class OrderModels {
    private OrderModels() {}

    record Selection(@JsonProperty("package") String packageType, List<UUID> fighterIds, UUID slotId, String discipline) {}
    record Creation(@JsonProperty("package") String packageType, List<UUID> fighterIds, UUID slotId, String discipline,
                    String paymentToken, Integer quotedTotalCents) {
        Selection selection() {
            return new Selection(packageType, fighterIds, slotId, discipline);
        }
    }
    record Money(int amount, String currency) {
        static Money eur(int amount) {
            return new Money(amount, "EUR");
        }
    }
    record Price(Money fighters, Money venue, Money referee, Money insurance, Money fees, Money total) {}
    record Fighter(UUID id, String displayName, int priceCents) {}
    record Venue(UUID id, String name, String city) {}
    record Referee(UUID id, int priceCents) {}
    record Quote(Venue venue, UUID slotId, OffsetDateTime startsAt, OffsetDateTime endsAt,
                 List<Fighter> fighters, Referee referee, Price price) {}
    record Summary(UUID id, @JsonProperty("package") String packageType, String status, OffsetDateTime fightAt,
                   Price price) {}
    record Detail(UUID id, @JsonProperty("package") String packageType, String status, OffsetDateTime fightAt,
                  Price price, List<Fighter> fighters, Venue venue, List<Step> steps, List<TimelineEvent> timeline,
                  String failureReason, boolean canCancel, boolean canRecordResult) {}
    record Step(String name, String status, String reason, OffsetDateTime updatedAt, OffsetDateTime deadline,
                UUID resourceId, int sequence) {}
    record TimelineEvent(long id, String type, String step, String reason, OffsetDateTime occurredAt) {}
    record Accepted(UUID id, String status) {}
    record Result(String outcome, UUID winnerFighterId, String decision, Integer rounds) {}
    record Event(UUID eventId, UUID orderId, String step, String outcome, Integer sequence, UUID resourceId,
                 OffsetDateTime occurredAt, String reason) {}
    record Booking(UUID id, String status, OffsetDateTime deadline) {}
    record Hold(UUID id, String status, OffsetDateTime expiresAt) {}
    record Payment(UUID id, UUID orderId, String status, OffsetDateTime authorisationExpiresAt) {}
    record Job(UUID orderId, String action, UUID key, UUID lease, int attempts) {}
    record Observation(UUID resource, String outcome, OffsetDateTime deadline, String reason) {}
}
