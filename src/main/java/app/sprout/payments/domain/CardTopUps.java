package app.sprout.payments.domain;

import app.sprout.payments.config.PaymentsProperties;
import app.sprout.payments.domain.Upstreams.Leg;
import app.sprout.payments.domain.Upstreams.Reply;
import app.sprout.payments.domain.Upstreams.Unreachable;
import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/**
 * Wallet top-ups funded by USD cards via cardrail (Railpay hosted card form).
 *
 * <p>Disabled unless cardrail's base URL and keys are configured. Credits {@code customer:{userId}:cash} once per
 * Railpay payment id ({@code card-topup:<pay_id>}), and handles duplicate/out-of-order webhooks, refunds and
 * chargeback disputes ({@code dispute-hold} / {@code dues}) against the ledger.
 */
@Service
public class CardTopUps {

    private static final Logger log = LoggerFactory.getLogger(CardTopUps.class);

    public record Quote(long inrPaise, long usdCents, String conversionRate, int markupBps) {}

    public record TopUp(UUID id, UUID userId, long amountPaise, Long usdCents, String conversionRate, String status,
                        String checkoutUrl, String railpaySessionId, String railpayPaymentId, long refundedPaise,
                        String disputeStatus, String failureReason, Instant createdAt, Instant updatedAt) {}

    public record Created(TopUp value, boolean created) {}

    private record DisputeRow(String id, UUID topupId, long amountPaise, long heldCashPaise, String status) {}

    private static final String SELECT_SQL = """
            SELECT id, user_id, amount_paise, usd_cents, conversion_rate, status, checkout_url,
                   railpay_session_id, railpay_payment_id, refunded_paise, dispute_status, failure_reason,
                   created_at, updated_at
            FROM card_topups""";

    private final JdbcClient db;
    private final Clock clock;
    private final Upstreams up;
    private final PaymentsProperties props;
    private final long minimum;
    private final long maximum;

    public CardTopUps(JdbcClient db, Clock clock, Upstreams up, PaymentsProperties props) {
        this.db = db;
        this.clock = clock;
        this.up = up;
        this.props = props;
        this.minimum = Money.paise(props.minimum());
        this.maximum = Money.paise(props.maximum());
    }

    public boolean enabled() {
        return props.cardrail() != null && props.cardrail().configured();
    }

    private void requireEnabled() {
        if (!enabled()) {
            throw new ApiException(ErrorCode.NOT_FOUND, "Card top-ups are not enabled in this environment.");
        }
    }

    private long validateAmount(String rupees) {
        long paise = Money.paise(rupees);
        if (paise < minimum || paise > maximum) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED,
                    "Each top-up is between ₹" + Money.rupees(minimum) + " and ₹" + Money.rupees(maximum) + ".");
        }
        return paise;
    }

    public Quote quote(String rupees) {
        requireEnabled();
        long paise = validateAmount(rupees);
        try {
            Reply r = up.railpayQuote(paise);
            if (!r.ok() || r.body() == null) {
                throw Upstreams.unavailable();
            }
            long usdCents = r.body().path("billingAmount").asLong();
            String rate = formatRate(r.body().path("conversionRate").asText(null));
            int markupBps = r.body().path("markupBps").asInt(0);
            return new Quote(paise, usdCents, rate, markupBps);
        } catch (Unreachable e) {
            throw Upstreams.unavailable();
        }
    }

    public Created create(UUID user, String idempotencyKey, String rupees, String originHint) {
        requireEnabled();
        if (idempotencyKey == null || idempotencyKey.length() < 8 || idempotencyKey.length() > 100) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED,
                    "Send an Idempotency-Key header (8 to 100 characters, e.g. a UUID).");
        }
        long paise = validateAmount(rupees);
        Optional<TopUp> existing = byKey(user, idempotencyKey);
        if (existing.isPresent()) {
            return new Created(existing.get(), false);
        }
        try {
            up.account(user);
        } catch (Unreachable e) {
            throw Upstreams.unavailable();
        }

        UUID id = UUID.randomUUID();
        Instant now = clock.instant();
        try {
            db.sql("""
                    INSERT INTO card_topups (id, user_id, idempotency_key, amount_paise, status, created_at, updated_at)
                    VALUES (?, ?, ?, ?, 'PENDING', ?, ?)""")
                    .params(id, user, idempotencyKey, paise, ts(now), ts(now)).update();
        } catch (DuplicateKeyException e) {
            return new Created(byKey(user, idempotencyKey).orElseThrow(), false);
        }

        String returnUrl = buildReturnUrl(id, originHint);
        try {
            Reply r = up.railpayCreateCheckoutSession(paise, "sprout-topup-" + id,
                    "Add money to Sprout wallet", id.toString(), returnUrl);
            if (!r.ok() || r.body() == null) {
                fail(id, "Railpay refused the checkout session.");
                throw Upstreams.unavailable();
            }
            String sessionId = r.body().path("id").asText();
            long usdCents = r.body().path("billingAmount").asLong();
            String rate = formatRate(r.body().path("conversionRate").asText(null));
            String relativeOrAbs = r.body().path("url").asText();
            String checkoutUrl = relativeOrAbs.startsWith("http") ? relativeOrAbs
                    : props.cardrail().effectivePublicUrl() + relativeOrAbs;
            db.sql("""
                    UPDATE card_topups
                    SET railpay_session_id = ?, usd_cents = ?, conversion_rate = ?, checkout_url = ?, updated_at = ?
                    WHERE id = ?""")
                    .params(sessionId, usdCents > 0 ? usdCents : null, rate, checkoutUrl, ts(clock.instant()), id).update();
            return new Created(byId(id), true);
        } catch (Unreachable e) {
            fail(id, "Card gateway couldn't be reached. Nothing was charged; try again.");
            throw Upstreams.unavailable();
        }
    }

    public List<TopUp> list(UUID user) {
        return db.sql(SELECT_SQL + " WHERE user_id = ? ORDER BY created_at DESC LIMIT 20")
                .param(user).query(CardTopUps::mapRow).list();
    }

    public TopUp mine(UUID user, UUID id) {
        return db.sql(SELECT_SQL + " WHERE id = ? AND user_id = ?").params(id, user).query(CardTopUps::mapRow)
                .optional().orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "No such card top-up."));
    }

    public TopUp sync(UUID user, UUID id) {
        TopUp topUp = mine(user, id);
        return syncInternal(topUp, null, null);
    }

    public TopUp handleReturn(UUID id, String sessionId, String paymentId) {
        TopUp topUp = db.sql(SELECT_SQL + " WHERE id = ?").param(id).query(CardTopUps::mapRow)
                .optional().orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "No such card top-up."));
        return syncInternal(topUp, sessionId, paymentId);
    }

    private TopUp syncInternal(TopUp topUp, String hintSessionId, String hintPaymentId) {
        if (!enabled()) {
            return topUp;
        }
        // The return URL is unauthenticated, so its session_id / payment_id are only hints and are never trusted:
        // the payment is found through this top-up's own Railpay session, and creditCapturedPayment checks it again.
        String payId = topUp.railpayPaymentId();
        String sessId = topUp.railpaySessionId();
        try {
            if (payId == null && sessId != null) {
                Reply sr = up.railpayCheckoutSession(sessId);
                if (sr.ok() && sr.body() != null) {
                    String foundPayId = sr.body().path("payment").asText(null);
                    if (foundPayId != null && !foundPayId.isBlank()) {
                        payId = foundPayId;
                    } else if ("expired".equalsIgnoreCase(sr.body().path("status").asText())) {
                        markTerminalIfPending(topUp.id(), "FAILED", "Checkout session expired.");
                    }
                }
            }
            if (payId != null) {
                Reply pr = up.railpayPayment(payId);
                if (pr.ok() && pr.body() != null) {
                    applyPaymentSnapshot(topUp.id(), pr.body());
                }
            }
        } catch (Unreachable e) {
            throw Upstreams.unavailable();
        }
        return byId(topUp.id());
    }

    /** Applies a verified Railpay webhook idempotently and safely regardless of event order. */
    public void receiveEvent(String eventId, String type, JsonNode data) {
        if (eventId != null && !eventId.isBlank() && db.sql("SELECT 1 FROM railpay_events WHERE event_id = ?")
                .param(eventId).query(Integer.class).optional().isPresent()) {
            return;
        }
        switch (type) {
            case "payment.captured" -> handlePaymentCaptured(data);
            case "payment.declined" -> handlePaymentFailure(data, "DECLINED", data.path("declineReason").asText("Card was declined."));
            case "payment.reversed", "payment.voided" -> handlePaymentFailure(data, "REVERSED", "Payment was reversed.");
            case "refund.succeeded" -> handleRefundSucceeded(data);
            case "dispute.created" -> handleDisputeCreated(data);
            case "dispute.won" -> handleDisputeResolved(data, "WON");
            case "dispute.lost" -> handleDisputeResolved(data, "LOST");
            default -> log.info("Ignoring unhandled Railpay event {} ({})", type, eventId);
        }
        if (eventId != null && !eventId.isBlank()) {
            db.sql("INSERT INTO railpay_events (event_id, event_type, received_at) VALUES (?, ?, ?) ON CONFLICT DO NOTHING")
                    .params(eventId, type, ts(clock.instant())).update();
        }
    }

    public int reconcilePending(Instant olderThan) {
        if (!enabled()) {
            return 0;
        }
        List<TopUp> pending = db.sql(SELECT_SQL + """
                 WHERE status = 'PENDING' AND railpay_session_id IS NOT NULL AND updated_at < ?
                 ORDER BY updated_at LIMIT 50""")
                .param(ts(olderThan)).query(CardTopUps::mapRow).list();
        int updated = 0;
        for (TopUp t : pending) {
            try {
                TopUp synced = syncInternal(t, null, null);
                if (!synced.status().equals(t.status())) {
                    updated++;
                }
            } catch (RuntimeException e) {
                log.info("Couldn't reconcile card top-up {} yet: {}", t.id(), e.getMessage());
            }
        }
        return updated;
    }

    // ── webhook / state transitions ─────────────────────────────────────────

    private void handlePaymentCaptured(JsonNode data) {
        String payId = data.path("id").asText(null);
        String sessionId = data.path("checkoutSessionId").asText(null);
        if (payId == null) {
            return;
        }
        Optional<TopUp> found = findTopUp(payId, sessionId);
        if (found.isEmpty()) {
            log.warn("Railpay payment.captured {} (session {}) matches no Sprout card top-up; ignoring", payId, sessionId);
            return;
        }
        creditCapturedPayment(found.get(), payId, data);
    }

    /**
     * A captured payment may only complete the top-up it was made for: the same Railpay checkout session, in rupees,
     * for exactly the top-up's amount. Otherwise a cheap payment could be attached to a large unpaid top-up.
     */
    public static boolean paymentMatches(TopUp topUp, String payId, JsonNode payment) {
        if (payId == null || payId.isBlank() || topUp.railpaySessionId() == null) {
            return false;
        }
        if (topUp.railpayPaymentId() != null && !topUp.railpayPaymentId().equals(payId)) {
            return false;
        }
        return topUp.railpaySessionId().equals(payment.path("checkoutSessionId").asText(null))
                && "inr".equalsIgnoreCase(payment.path("currency").asText(""))
                && payment.path("amount").canConvertToLong()
                && payment.path("amount").asLong() == topUp.amountPaise();
    }

    private void creditCapturedPayment(TopUp topUp, String payId, JsonNode paymentData) {
        if (!paymentMatches(topUp, payId, paymentData)) {
            log.warn("Railpay payment {} does not match card top-up {} (session, currency or amount); not crediting",
                    payId, topUp.id());
            return;
        }
        Reply r = up.post("card-topup:" + payId, "Money added by card via Railpay", payId,
                List.of(new Leg("sprout:bank", "DEBIT", topUp.amountPaise()),
                        new Leg(Payments.cash(topUp.userId()), "CREDIT", topUp.amountPaise())));
        if (!r.ok()) {
            throw new IllegalStateException("ledger refused card top-up " + topUp.id() + ": " + r.code());
        }
        long usdCents = paymentData.hasNonNull("billingAmount") ? paymentData.path("billingAmount").asLong() : 0L;
        String rate = formatRate(paymentData.path("conversionRate").asText(null));
        db.sql("""
                UPDATE card_topups
                SET railpay_payment_id = COALESCE(railpay_payment_id, ?),
                    usd_cents = COALESCE(NULLIF(?, 0), usd_cents),
                    conversion_rate = COALESCE(?, conversion_rate),
                    status = CASE WHEN status IN ('PENDING', 'FAILED', 'DECLINED', 'REVERSED') THEN 'COMPLETED' ELSE status END,
                    failure_reason = NULL,
                    updated_at = ?
                WHERE id = ?""")
                .params(payId, usdCents, rate, ts(clock.instant()), topUp.id()).update();
    }

    private void handlePaymentFailure(JsonNode data, String status, String reason) {
        String payId = data.path("id").asText(null);
        String sessionId = data.path("checkoutSessionId").asText(null);
        Optional<TopUp> found = findTopUp(payId, sessionId);
        if (found.isEmpty()) {
            return;
        }
        TopUp t = found.get();
        if (payId != null) {
            db.sql("UPDATE card_topups SET railpay_payment_id = COALESCE(railpay_payment_id, ?) WHERE id = ?")
                    .params(payId, t.id()).update();
        }
        markTerminalIfPending(t.id(), status, reason);
    }

    private void applyPaymentSnapshot(UUID topUpId, JsonNode payment) {
        String payId = payment.path("id").asText(null);
        String status = payment.path("status").asText("");
        TopUp topUp = byId(topUpId);
        switch (status) {
            case "captured" -> creditCapturedPayment(topUp, payId, payment);
            case "declined" -> handlePaymentFailure(payment, "DECLINED",
                    payment.path("declineReason").asText("Card was declined."));
            case "reversed", "voided" -> handlePaymentFailure(payment, "REVERSED", "Payment was reversed.");
            case "failed" -> handlePaymentFailure(payment, "FAILED",
                    payment.path("declineReason").asText("Card payment failed."));
            default -> { }
        }
    }

    private void handleRefundSucceeded(JsonNode data) {
        String refundId = data.path("id").asText(null);
        String payId = data.path("payment").asText(null);
        long amountPaise = data.path("amount").asLong(0);
        if (refundId == null || payId == null || amountPaise <= 0) {
            return;
        }
        if (db.sql("SELECT 1 FROM card_refunds WHERE railpay_refund_id = ?")
                .param(refundId).query(Integer.class).optional().isPresent()) {
            return;
        }
        TopUp topUp = ensureCapturedTopUpForPayment(payId);
        if (topUp == null) {
            log.warn("Railpay refund.succeeded {} for unknown payment {}; ignoring", refundId, payId);
            return;
        }
        debitWallet(topUp.userId(), "card-refund:" + refundId, "Card refund " + refundId, refundId, amountPaise);
        db.sql("INSERT INTO card_refunds (railpay_refund_id, topup_id, amount_paise, applied_at) VALUES (?, ?, ?, ?) ON CONFLICT DO NOTHING")
                .params(refundId, topUp.id(), amountPaise, ts(clock.instant())).update();
        db.sql("""
                UPDATE card_topups
                SET refunded_paise = refunded_paise + ?,
                    status = CASE WHEN status IN ('COMPLETED', 'REFUNDED') AND refunded_paise + ? >= amount_paise THEN 'REFUNDED' ELSE status END,
                    updated_at = ?
                WHERE id = ?""")
                .params(amountPaise, amountPaise, ts(clock.instant()), topUp.id()).update();
    }

    private void handleDisputeCreated(JsonNode data) {
        String disputeId = data.path("id").asText(null);
        String payId = data.path("payment").asText(null);
        long amountPaise = data.path("amount").asLong(0);
        if (disputeId == null || payId == null || amountPaise <= 0) {
            return;
        }
        Optional<DisputeRow> existing = disputeById(disputeId);
        if (existing.isPresent()) {
            // Out-of-order: dispute.won or dispute.lost already arrived first, or duplicate delivery.
            return;
        }
        TopUp topUp = ensureCapturedTopUpForPayment(payId);
        if (topUp == null) {
            log.warn("Railpay dispute.created {} for unknown payment {}; ignoring", disputeId, payId);
            return;
        }
        long availableCash = up.balance(Payments.cash(topUp.userId()));
        long heldCash = Math.min(availableCash, amountPaise);
        if (heldCash > 0) {
            Reply r = up.post("card-dispute-hold:" + disputeId, "Card chargeback hold " + disputeId, disputeId,
                    List.of(new Leg(Payments.cash(topUp.userId()), "DEBIT", heldCash),
                            new Leg(disputeHold(topUp.userId()), "CREDIT", heldCash)));
            if (!r.ok()) {
                throw new IllegalStateException("ledger refused dispute hold " + disputeId + ": " + r.code());
            }
        }
        Instant now = clock.instant();
        db.sql("""
                INSERT INTO card_disputes (railpay_dispute_id, topup_id, amount_paise, held_cash_paise, status, created_at, updated_at)
                VALUES (?, ?, ?, ?, 'OPEN', ?, ?) ON CONFLICT DO NOTHING""")
                .params(disputeId, topUp.id(), amountPaise, heldCash, ts(now), ts(now)).update();
        db.sql("UPDATE card_topups SET dispute_status = 'OPEN', status = 'DISPUTED', updated_at = ? WHERE id = ?")
                .params(ts(now), topUp.id()).update();
    }

    private void handleDisputeResolved(JsonNode data, String outcomeStatus) {
        String disputeId = data.path("id").asText(null);
        String payId = data.path("payment").asText(null);
        long amountPaise = data.path("amount").asLong(0);
        if (disputeId == null || payId == null) {
            return;
        }
        Optional<DisputeRow> existingOpt = disputeById(disputeId);
        TopUp topUp = ensureCapturedTopUpForPayment(payId);
        if (topUp == null) {
            log.warn("Railpay dispute.{} {} for unknown payment {}; ignoring", outcomeStatus, disputeId, payId);
            return;
        }
        if (existingOpt.isEmpty()) {
            Instant now = clock.instant();
            long amt = amountPaise > 0 ? amountPaise : topUp.amountPaise();
            if ("LOST".equals(outcomeStatus)) {
                debitWallet(topUp.userId(), "card-dispute-loss:" + disputeId, "Card chargeback lost " + disputeId, disputeId, amt);
                db.sql("""
                        INSERT INTO card_disputes (railpay_dispute_id, topup_id, amount_paise, held_cash_paise, status, created_at, updated_at)
                        VALUES (?, ?, ?, 0, 'LOST', ?, ?) ON CONFLICT DO NOTHING""")
                        .params(disputeId, topUp.id(), amt, ts(now), ts(now)).update();
                db.sql("UPDATE card_topups SET dispute_status = 'LOST', status = 'DISPUTED', updated_at = ? WHERE id = ?")
                        .params(ts(now), topUp.id()).update();
            } else {
                db.sql("""
                        INSERT INTO card_disputes (railpay_dispute_id, topup_id, amount_paise, held_cash_paise, status, created_at, updated_at)
                        VALUES (?, ?, ?, 0, 'WON', ?, ?) ON CONFLICT DO NOTHING""")
                        .params(disputeId, topUp.id(), amt, ts(now), ts(now)).update();
                db.sql("UPDATE card_topups SET dispute_status = 'WON', updated_at = ? WHERE id = ?")
                        .params(ts(now), topUp.id()).update();
            }
            return;
        }
        DisputeRow existing = existingOpt.get();
        if (!"OPEN".equals(existing.status())) {
            return;
        }
        if ("WON".equals(outcomeStatus)) {
            if (existing.heldCashPaise() > 0) {
                Reply r = up.post("card-dispute-release:" + disputeId, "Card chargeback won " + disputeId, disputeId,
                        List.of(new Leg(disputeHold(topUp.userId()), "DEBIT", existing.heldCashPaise()),
                                new Leg(Payments.cash(topUp.userId()), "CREDIT", existing.heldCashPaise())));
                if (!r.ok()) {
                    throw new IllegalStateException("ledger refused dispute release " + disputeId + ": " + r.code());
                }
            }
            db.sql("UPDATE card_disputes SET status = 'WON', held_cash_paise = 0, updated_at = ? WHERE railpay_dispute_id = ?")
                    .params(ts(clock.instant()), disputeId).update();
            db.sql("""
                    UPDATE card_topups
                    SET dispute_status = 'WON',
                        status = CASE WHEN refunded_paise >= amount_paise THEN 'REFUNDED' ELSE 'COMPLETED' END,
                        updated_at = ?
                    WHERE id = ?""")
                    .params(ts(clock.instant()), topUp.id()).update();
        } else {
            long fromHold = existing.heldCashPaise();
            long shortfall = Math.max(0L, existing.amountPaise() - fromHold);
            long availableCash = shortfall > 0 ? up.balance(Payments.cash(topUp.userId())) : 0L;
            long fromCash = Math.min(availableCash, shortfall);
            long fromDues = shortfall - fromCash;
            List<Leg> legs = new ArrayList<>();
            if (fromHold > 0) {
                legs.add(new Leg(disputeHold(topUp.userId()), "DEBIT", fromHold));
            }
            if (fromCash > 0) {
                legs.add(new Leg(Payments.cash(topUp.userId()), "DEBIT", fromCash));
            }
            if (fromDues > 0) {
                legs.add(new Leg(dues(topUp.userId()), "DEBIT", fromDues));
            }
            legs.add(new Leg("sprout:bank", "CREDIT", existing.amountPaise()));
            Reply r = up.post("card-dispute-loss:" + disputeId, "Card chargeback lost " + disputeId, disputeId, legs);
            if (!r.ok()) {
                throw new IllegalStateException("ledger refused dispute loss " + disputeId + ": " + r.code());
            }
            db.sql("UPDATE card_disputes SET status = 'LOST', held_cash_paise = 0, updated_at = ? WHERE railpay_dispute_id = ?")
                    .params(ts(clock.instant()), disputeId).update();
            db.sql("UPDATE card_topups SET dispute_status = 'LOST', status = 'DISPUTED', updated_at = ? WHERE id = ?")
                    .params(ts(clock.instant()), topUp.id()).update();
        }
    }

    private TopUp ensureCapturedTopUpForPayment(String payId) {
        Optional<TopUp> found = findTopUp(payId, null);
        if (found.isPresent()) {
            TopUp t = found.get();
            if ("PENDING".equals(t.status())) {
                Reply pr = up.railpayPayment(payId);
                if (pr.ok() && pr.body() != null && "captured".equals(pr.body().path("status").asText())) {
                    creditCapturedPayment(t, payId, pr.body());
                    return byId(t.id());
                }
            }
            return t;
        }
        if (!enabled()) {
            return null;
        }
        Reply pr = up.railpayPayment(payId);
        if (!pr.ok() || pr.body() == null) {
            return null;
        }
        String sessionId = pr.body().path("checkoutSessionId").asText(null);
        found = findTopUp(payId, sessionId);
        if (found.isEmpty()) {
            return null;
        }
        TopUp t = found.get();
        if ("captured".equals(pr.body().path("status").asText())) {
            creditCapturedPayment(t, payId, pr.body());
        } else {
            db.sql("UPDATE card_topups SET railpay_payment_id = COALESCE(railpay_payment_id, ?), updated_at = ? WHERE id = ?")
                    .params(payId, ts(clock.instant()), t.id()).update();
        }
        return byId(t.id());
    }

    private void debitWallet(UUID userId, String key, String description, String reference, long paise) {
        long availableCash = up.balance(Payments.cash(userId));
        long fromCash = Math.min(availableCash, paise);
        long fromDues = paise - fromCash;
        List<Leg> legs = new ArrayList<>();
        if (fromCash > 0) {
            legs.add(new Leg(Payments.cash(userId), "DEBIT", fromCash));
        }
        if (fromDues > 0) {
            legs.add(new Leg(dues(userId), "DEBIT", fromDues));
        }
        legs.add(new Leg("sprout:bank", "CREDIT", paise));
        Reply r = up.post(key, description, reference, legs);
        if (!r.ok()) {
            throw new IllegalStateException("ledger refused wallet debit " + key + ": " + r.code());
        }
    }

    static String disputeHold(UUID user) {
        return "customer:" + user + ":dispute-hold";
    }

    static String dues(UUID user) {
        return "customer:" + user + ":dues";
    }

    static String formatRate(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        if (raw.matches("[0-9]{8}")) {
            int scale = raw.charAt(0) - '0';
            long mantissa = Long.parseLong(raw.substring(1));
            return BigDecimal.valueOf(mantissa, scale).toPlainString();
        }
        return raw;
    }

    private String buildReturnUrl(UUID topUpId, String originHint) {
        String configured = props.cardrail().returnBaseUrl();
        if (configured != null && !configured.isBlank()) {
            String clean = configured.endsWith("/") ? configured.substring(0, configured.length() - 1) : configured;
            if (clean.contains("/money")) {
                return clean + (clean.contains("?") ? "&" : "?") + "cardTopUp=" + topUpId;
            }
            return clean + "/v1/card-topups/" + topUpId + "/return";
        }
        if (originHint != null && (originHint.startsWith("https://") || originHint.startsWith("http://"))) {
            String cleanOrigin = originHint.endsWith("/") ? originHint.substring(0, originHint.length() - 1) : originHint;
            return cleanOrigin + "/money?cardTopUp=" + topUpId;
        }
        return "/v1/card-topups/" + topUpId + "/return";
    }

    private Optional<TopUp> findTopUp(String paymentId, String sessionId) {
        if (paymentId != null && !paymentId.isBlank()) {
            Optional<TopUp> byPay = db.sql(SELECT_SQL + " WHERE railpay_payment_id = ?")
                    .param(paymentId).query(CardTopUps::mapRow).optional();
            if (byPay.isPresent()) {
                return byPay;
            }
        }
        if (sessionId != null && !sessionId.isBlank()) {
            return db.sql(SELECT_SQL + " WHERE railpay_session_id = ?")
                    .param(sessionId).query(CardTopUps::mapRow).optional();
        }
        return Optional.empty();
    }

    private Optional<TopUp> byKey(UUID user, String key) {
        return db.sql(SELECT_SQL + " WHERE user_id = ? AND idempotency_key = ?")
                .params(user, key).query(CardTopUps::mapRow).optional();
    }

    public TopUp byId(UUID id) {
        return db.sql(SELECT_SQL + " WHERE id = ?").param(id).query(CardTopUps::mapRow).single();
    }

    private Optional<DisputeRow> disputeById(String disputeId) {
        return db.sql("""
                SELECT railpay_dispute_id as id, topup_id, amount_paise, held_cash_paise, status
                FROM card_disputes WHERE railpay_dispute_id = ?""")
                .param(disputeId).query(DisputeRow.class).optional();
    }

    private void fail(UUID id, String reason) {
        markTerminalIfPending(id, "FAILED", reason);
    }

    private void markTerminalIfPending(UUID id, String status, String reason) {
        db.sql("""
                UPDATE card_topups SET status = ?, failure_reason = ?, updated_at = ?
                WHERE id = ? AND status IN ('PENDING', 'FAILED')""")
                .params(status, reason, ts(clock.instant()), id).update();
    }

    private static TopUp mapRow(ResultSet rs, int row) throws SQLException {
        long usd = rs.getLong("usd_cents");
        return new TopUp(
                rs.getObject("id", UUID.class),
                rs.getObject("user_id", UUID.class),
                rs.getLong("amount_paise"),
                rs.wasNull() ? null : usd,
                rs.getString("conversion_rate"),
                rs.getString("status"),
                rs.getString("checkout_url"),
                rs.getString("railpay_session_id"),
                rs.getString("railpay_payment_id"),
                rs.getLong("refunded_paise"),
                rs.getString("dispute_status"),
                rs.getString("failure_reason"),
                rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant());
    }

    private static Timestamp ts(Instant t) {
        return Timestamp.from(t);
    }
}
