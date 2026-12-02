package com.banking.apigateway.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Redis token-bucket limits, one bucket per key.
 *
 * <ul>
 *   <li>{@code user}: authenticated routes, keyed by the user id of the validated JWT.</li>
 *   <li>{@code auth}: login and register, keyed by client IP. Stricter.</li>
 *   <li>{@code refresh}: token refresh and logout, keyed by client IP. A separate, larger bucket,
 *       because a signed-in session refreshes every few minutes (per tab) and users behind one
 *       NAT must not exhaust each other's login budget or the reverse.</li>
 *   <li>{@code lookup}: username and email availability checks, keyed by client IP.</li>
 * </ul>
 *
 * Each bucket refills {@code replenishRate} tokens per second up to {@code burstCapacity};
 * a request costs {@code requestedTokens}.
 */
@ConfigurationProperties(prefix = "gateway.rate-limiter")
public class RateLimitProperties {

    private boolean enabled = true;

    /**
     * How many proxies in front of the gateway append to X-Forwarded-For. The client IP is
     * the entry that many places from the right; 0 ignores the header and uses the socket
     * peer. Do not expose the gateway directly to the internet with a value above 0.
     */
    private int trustedProxies = 1;

    private final Limit user = new Limit(10, 20, 1);
    private final Limit auth = new Limit(2, 20, 1);
    private final Limit lookup = new Limit(5, 30, 1);
    private final Limit refresh = new Limit(5, 60, 1);

    public Limit getRefresh() { return refresh; }
    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }
    public int getTrustedProxies() { return trustedProxies; }
    public void setTrustedProxies(int trustedProxies) { this.trustedProxies = trustedProxies; }
    public Limit getUser() { return user; }
    public Limit getAuth() { return auth; }
    public Limit getLookup() { return lookup; }

    public static class Limit {
        private int replenishRate;
        private int burstCapacity;
        private int requestedTokens;

        public Limit(int replenishRate, int burstCapacity, int requestedTokens) {
            this.replenishRate = replenishRate;
            this.burstCapacity = burstCapacity;
            this.requestedTokens = requestedTokens;
        }

        public int getReplenishRate() { return replenishRate; }
        public void setReplenishRate(int replenishRate) { this.replenishRate = replenishRate; }
        public int getBurstCapacity() { return burstCapacity; }
        public void setBurstCapacity(int burstCapacity) { this.burstCapacity = burstCapacity; }
        public int getRequestedTokens() { return requestedTokens; }
        public void setRequestedTokens(int requestedTokens) { this.requestedTokens = requestedTokens; }
    }
}
