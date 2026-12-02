package sample2026.walmart.ratelimiter;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

public class TokenBucketRateLimiter {
    private static class BucketState {
        double tokens;
        long lastRefillTimeMillis;

        ReentrantLock userLock = new ReentrantLock();

        BucketState(double tokens, long lastRefillTimeMillis) {
            this.tokens = tokens;
            this.lastRefillTimeMillis = lastRefillTimeMillis;
        }
    }

    private final long capacity;
    private final double refillTokensPerSecond;

    private final ConcurrentHashMap<String, BucketState> userStateMap = new ConcurrentHashMap<>();

    public TokenBucketRateLimiter(long capacity, double refillTokensPerSecond) {
        if (capacity <= 0)
            throw new IllegalArgumentException("Capacity must be positive");

        if (refillTokensPerSecond <= 0.0 || Double.isNaN(refillTokensPerSecond)
        || Double.isInfinite(refillTokensPerSecond)) {
            throw new IllegalArgumentException("Refill rate must be positive finite number");
        }

        this.capacity = capacity;
        this.refillTokensPerSecond = refillTokensPerSecond;
    }

    public boolean allowRequest(String userId) {
        if (userId == null || userId.isEmpty()) {
            throw new IllegalArgumentException("Invalid UserId  - Empty or null");

        }

        long now = System.currentTimeMillis();
        BucketState userState = userStateMap.computeIfAbsent(userId,(k) -> new BucketState(capacity, now));

        userState.userLock.lock();
        try {
            if (now > userState.lastRefillTimeMillis) {
                double elapsedSeconds = (now - userState.lastRefillTimeMillis) / 1000.0;
                userState.tokens = Math.min(capacity, userState.tokens + (elapsedSeconds * refillTokensPerSecond));
                userState.lastRefillTimeMillis = now;
            }

            if (userState.tokens >= 1.0) {
                userState.tokens = userState.tokens - 1.0;
                return true;
            }
            return false;
        } finally {
          userState.userLock.unlock();
        }
    }

    public static void main(String[] args) throws InterruptedException {
        TokenBucketRateLimiter rateLimiter = new TokenBucketRateLimiter(3, 1.0);
        System.out.println("--- Testing Bob ---");
        System.out.println("Request 1 Allowed : " + rateLimiter.allowRequest("Bob"));
        System.out.println("Request 2 Allowed : " + rateLimiter.allowRequest("Bob"));
        System.out.println("Request 3 Allowed : " + rateLimiter.allowRequest("Bob"));
        System.out.println("Request 4 Allowed : " + rateLimiter.allowRequest("Bob"));

        Thread.sleep(1100);
        System.out.println("Request 5 Allowed (after ~1.1s refill) : " + rateLimiter.allowRequest("Bob"));

        System.out.println("--- Testing Alice ---");
        System.out.println("Request 1 Allowed : " + rateLimiter.allowRequest("Alice"));
        System.out.println("Request 2 Allowed : " + rateLimiter.allowRequest("Alice"));
    }

}
