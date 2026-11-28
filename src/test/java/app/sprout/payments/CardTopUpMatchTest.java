package app.sprout.payments;

import static org.assertj.core.api.Assertions.assertThat;

import app.sprout.payments.domain.CardTopUps;
import app.sprout.payments.domain.CardTopUps.TopUp;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** A captured Railpay payment may only complete the card top-up it was made for. */
class CardTopUpMatchTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private static TopUp topUp(long paise, String sessionId, String paymentId) {
        Instant now = Instant.parse("2026-11-28T10:00:00Z");
        return new TopUp(UUID.randomUUID(), UUID.randomUUID(), paise, null, null, "PENDING", null,
                sessionId, paymentId, 0, null, null, now, now);
    }

    private static JsonNode payment(String session, String currency, long amount) {
        return JSON.valueToTree(Map.of("id", "pay_1", "status", "captured", "checkoutSessionId", session,
                "currency", currency, "amount", amount));
    }

    @Test
    void matchingSessionCurrencyAndAmountIsAccepted() {
        assertThat(CardTopUps.paymentMatches(topUp(850_000, "cs_a", null), "pay_1", payment("cs_a", "inr", 850_000))).isTrue();
    }

    @Test
    void cheapPaymentFromAnotherSessionCannotCompleteALargeTopUp() {
        // Top-up A (₹1,00,000) is unpaid; payment pay_1 is a ₹100 payment made for top-up B's session.
        TopUp large = topUp(10_000_000, "cs_a", null);
        assertThat(CardTopUps.paymentMatches(large, "pay_1", payment("cs_b", "inr", 10_000))).isFalse();
    }

    @Test
    void sameSessionButDifferentAmountOrCurrencyIsRejected() {
        TopUp t = topUp(850_000, "cs_a", null);
        assertThat(CardTopUps.paymentMatches(t, "pay_1", payment("cs_a", "inr", 10_000))).isFalse();
        assertThat(CardTopUps.paymentMatches(t, "pay_1", payment("cs_a", "usd", 850_000))).isFalse();
    }

    @Test
    void aTopUpWithoutASessionOrBoundToAnotherPaymentIsRejected() {
        assertThat(CardTopUps.paymentMatches(topUp(850_000, null, null), "pay_1", payment("cs_a", "inr", 850_000))).isFalse();
        assertThat(CardTopUps.paymentMatches(topUp(850_000, "cs_a", "pay_other"), "pay_1", payment("cs_a", "inr", 850_000))).isFalse();
        assertThat(CardTopUps.paymentMatches(topUp(850_000, "cs_a", null), null, payment("cs_a", "inr", 850_000))).isFalse();
    }
}
