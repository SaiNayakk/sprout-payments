package app.sprout.payments.config;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** Settings under {@code sprout.payments} in payments.yml. */
@ConfigurationProperties("sprout.payments")
public record PaymentsProperties(
        String minimum,
        String maximum,
        Duration reconcileEvery,
        Duration reconcileAfter,
        String callbackUrl,
        String serviceKey,
        Accounts accounts,
        Ledger ledger,
        Bank bank,
        Cardrail cardrail) {

    public record Accounts(String url, String serviceKey) {}

    public record Ledger(String url) {}

    public record Bank(String url, String partnerKey, String webhookSecret) {}

    public record Cardrail(
            String url,
            String publicUrl,
            String secretKey,
            String webhookSecret,
            String returnBaseUrl,
            Integer webhookToleranceSeconds) {

        /** Enabled only when cardrail's base URL, API secret key and webhook signing secret are configured. */
        public boolean configured() {
            return hasText(url) && hasText(secretKey) && hasText(webhookSecret);
        }

        public String effectivePublicUrl() {
            if (hasText(publicUrl)) {
                return stripTrailingSlash(publicUrl);
            }
            if (!hasText(url)) {
                return "";
            }
            String clean = stripTrailingSlash(url);
            if (clean.endsWith("/api/railpay")) {
                return clean.substring(0, clean.length() - "/api/railpay".length());
            }
            return clean;
        }

        public int effectiveToleranceSeconds() {
            return webhookToleranceSeconds == null || webhookToleranceSeconds <= 0 ? 300 : webhookToleranceSeconds;
        }

        private static boolean hasText(String s) {
            return s != null && !s.isBlank();
        }

        private static String stripTrailingSlash(String s) {
            return s.endsWith("/") ? s.substring(0, s.length() - 1) : s;
        }
    }
}
