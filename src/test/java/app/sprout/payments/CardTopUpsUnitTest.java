package app.sprout.payments;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import app.sprout.payments.config.PaymentsProperties;
import app.sprout.payments.domain.ApiException;
import app.sprout.payments.domain.AutoPay;
import app.sprout.payments.domain.CardTopUps;
import app.sprout.payments.domain.ErrorCode;
import app.sprout.payments.domain.Onward;
import app.sprout.payments.domain.Payments;
import app.sprout.payments.domain.RailpaySignature;
import app.sprout.payments.domain.Upstreams;
import app.sprout.payments.web.PaymentsController;
import app.sprout.payments.web.ProblemHandler;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.propagation.Propagator;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/** Fast unit tests (no Docker) for Railpay signature verification, FX conversion rate decoding, feature gating and HTTP client. */
class CardTopUpsUnitTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private static Onward testOnward() {
        var none = new StaticListableBeanFactory();
        return new Onward(none.getBeanProvider(Tracer.class), none.getBeanProvider(Propagator.class));
    }

    @Test
    void offByDefaultUnlessUrlAndKeysConfigured() {
        var offProps = new PaymentsProperties("1.00", "100000.00", Duration.ofSeconds(15), Duration.ofSeconds(10),
                "", "svc", new PaymentsProperties.Accounts("http://127.0.0.1:1", "svc"),
                new PaymentsProperties.Ledger("http://127.0.0.1:1"),
                new PaymentsProperties.Bank("http://127.0.0.1:1", "p", "w"),
                new PaymentsProperties.Cardrail("http://127.0.0.1:8201", "", "", "", "", 300));
        var service = new CardTopUps(mock(JdbcClient.class), Clock.systemUTC(),
                new Upstreams(offProps, JSON, testOnward()), offProps);

        assertThat(service.enabled()).isFalse();
        assertThatThrownBy(() -> service.quote("500.00"))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> assertThat(((ApiException) ex).code()).isEqualTo(ErrorCode.NOT_FOUND));
    }

    @Test
    void verifiesRailpayHmacSignatureWithReplayWindow() {
        String secret = "whsec_unit_test_secret";
        Instant now = Instant.ofEpochSecond(1_760_000_000L);
        String body = "{\"id\":\"evt_123\",\"type\":\"payment.captured\"}";
        String good = RailpaySignature.header(secret, now.getEpochSecond(), body);
        String stale = RailpaySignature.header(secret, now.minusSeconds(301).getEpochSecond(), body);
        String wrongSecret = RailpaySignature.header("whsec_other", now.getEpochSecond(), body);

        assertThat(RailpaySignature.verify(secret, good, body, now, Duration.ofMinutes(5))).isTrue();
        assertThat(RailpaySignature.verify(secret, good, body + " ", now, Duration.ofMinutes(5))).isFalse();
        assertThat(RailpaySignature.verify(secret, stale, body, now, Duration.ofMinutes(5))).isFalse();
        assertThat(RailpaySignature.verify(secret, wrongSecret, body, now, Duration.ofMinutes(5))).isFalse();
        assertThat(RailpaySignature.verify(secret, null, body, now, Duration.ofMinutes(5))).isFalse();
        assertThat(RailpaySignature.verify("", good, body, now, Duration.ofMinutes(5))).isFalse();
    }

    @Test
    void talksToFaithfulFakeRailpayWithIdempotencyKeyAndDecodesField10Rates() throws Exception {
        Map<String, String> sessionsByKey = new ConcurrentHashMap<>();
        AtomicInteger creations = new AtomicInteger();
        HttpServer railpay = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            railpay.createContext("/v3/fx/quote", ex -> {
                assertThat(ex.getRequestHeaders().getFirst("Authorization")).isEqualTo("Bearer sk_test_sprout_123");
                byte[] out = JSON.writeValueAsBytes(Map.of(
                        "transactionAmount", 850_000,
                        "transactionCurrency", "inr",
                        "billingAmount", 10_200,
                        "billingCurrency", "usd",
                        "conversionRate", "70120000",
                        "markupBps", 200));
                ex.getResponseHeaders().set("Content-Type", "application/json");
                ex.sendResponseHeaders(200, out.length);
                ex.getResponseBody().write(out);
                ex.close();
            });
            railpay.createContext("/v3/checkout-sessions", ex -> {
                String idem = ex.getRequestHeaders().getFirst("Idempotency-Key");
                assertThat(idem).isNotBlank();
                String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                JsonNode req = JSON.readTree(body);
                assertThat(req.path("currency").asText()).isEqualTo("inr");
                assertThat(req.path("amount").asLong()).isEqualTo(850_000);
                String csId = sessionsByKey.computeIfAbsent(idem, k -> {
                    creations.incrementAndGet();
                    return "cs_fake_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
                });
                byte[] out = JSON.writeValueAsBytes(Map.of(
                        "id", csId,
                        "status", "open",
                        "amount", 850_000,
                        "currency", "inr",
                        "billingAmount", 10_200,
                        "billingCurrency", "usd",
                        "conversionRate", "70120000",
                        "url", "/hosted/checkout/" + csId));
                ex.getResponseHeaders().set("Content-Type", "application/json");
                ex.sendResponseHeaders(201, out.length);
                ex.getResponseBody().write(out);
                ex.close();
            });
            railpay.start();

            String base = "http://127.0.0.1:" + railpay.getAddress().getPort();
            var props = new PaymentsProperties("1.00", "100000.00", Duration.ofSeconds(15), Duration.ofSeconds(10),
                    "", "svc", new PaymentsProperties.Accounts(base, "svc"),
                    new PaymentsProperties.Ledger(base),
                    new PaymentsProperties.Bank(base, "p", "w"),
                    new PaymentsProperties.Cardrail(base, "", "sk_test_sprout_123", "whsec_test_123", "", 300));
            Upstreams up = new Upstreams(props, JSON, testOnward());
            var service = new CardTopUps(mock(JdbcClient.class),
                    Clock.fixed(Instant.parse("2026-11-02T10:00:00Z"), ZoneOffset.UTC), up, props);

            assertThat(service.enabled()).isTrue();
            CardTopUps.Quote q = service.quote("8500.00");
            assertThat(q.inrPaise()).isEqualTo(850_000);
            assertThat(q.usdCents()).isEqualTo(10_200);
            assertThat(q.conversionRate()).isEqualTo("0.0120000");

            Upstreams.Reply r1 = up.railpayCreateCheckoutSession(850_000, "sprout-topup-1", "Top-up", "1", "/money");
            Upstreams.Reply r2 = up.railpayCreateCheckoutSession(850_000, "sprout-topup-1", "Top-up", "1", "/money");
            assertThat(r1.body().path("id").asText()).isEqualTo(r2.body().path("id").asText());
            assertThat(creations.get()).isEqualTo(1);
        } finally {
            railpay.stop(0);
        }
    }

    @Test
    void controllerEnforcesWebhookSignatureAndHandlesReturn() throws Exception {
        Instant fixedNow = Instant.ofEpochSecond(1_760_000_000L);
        Clock fixedClock = Clock.fixed(fixedNow, ZoneOffset.UTC);
        String secret = "whsec_ctrl_secret";
        var props = new PaymentsProperties("1.00", "100000.00", Duration.ofSeconds(15), Duration.ofSeconds(10),
                "", "svc", new PaymentsProperties.Accounts("http://127.0.0.1:1", "svc"),
                new PaymentsProperties.Ledger("http://127.0.0.1:1"),
                new PaymentsProperties.Bank("http://127.0.0.1:1", "p", "w"),
                new PaymentsProperties.Cardrail("http://127.0.0.1:8201", "", "sk_test_1", secret, "", 300));
        CardTopUps cardTopUps = mock(CardTopUps.class);
        when(cardTopUps.enabled()).thenReturn(true);
        UUID topUpId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        var topUp = new CardTopUps.TopUp(topUpId, userId, 850_000, 10_200L, "0.0120000", "COMPLETED",
                "http://127.0.0.1:8201/hosted/checkout/cs_1", "cs_1", "pay_1", 0L, null, null, fixedNow, fixedNow);
        when(cardTopUps.handleReturn(topUpId, "cs_1", "pay_1")).thenReturn(topUp);

        MockMvc mvc = MockMvcBuilders.standaloneSetup(new PaymentsController(
                        mock(Payments.class), mock(AutoPay.class), cardTopUps, props, JSON, fixedClock))
                .setControllerAdvice(new ProblemHandler())
                .build();

        mvc.perform(get("/v1/card-topups/config"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.enabled").value(true));

        String body = "{\"id\":\"evt_ctrl_1\",\"type\":\"payment.captured\",\"data\":{\"id\":\"pay_1\"}}";
        mvc.perform(post("/internal/v1/railpay-events")
                        .header("Railpay-Signature", "t=" + fixedNow.getEpochSecond() + ",v1=deadbeef")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("INVALID_SIGNATURE"));

        String sig = RailpaySignature.header(secret, fixedNow.getEpochSecond(), body);
        mvc.perform(post("/internal/v1/railpay-events")
                        .header("Railpay-Signature", sig)
                        .header("Railpay-Event-Id", "evt_ctrl_1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isNoContent());
        verify(cardTopUps).receiveEvent(eq("evt_ctrl_1"), eq("payment.captured"), any(JsonNode.class));

        mvc.perform(get("/v1/card-topups/{id}/return", topUpId)
                        .param("session_id", "cs_1")
                        .param("payment_id", "pay_1"))
                .andExpect(status().isFound())
                .andExpect(header().string("Location", "/money?cardTopUp=" + topUpId + "&status=COMPLETED"));

        mvc.perform(get("/v1/card-topups/{id}/return", topUpId)
                        .param("session_id", "cs_1")
                        .param("payment_id", "pay_1")
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("COMPLETED"))
                .andExpect(jsonPath("$.railpayPaymentId").value("pay_1"));
    }
}
