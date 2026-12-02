package sample2026.walmart.ratelimiter;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

public class SlidingWindowCounterRateLimiter {

    private static class WindowState {
        long currentWindowKey;
        int currentCount;
        long previousWindowKey;
        int previousCount;

        ReentrantLock userLock = new ReentrantLock();
    }

    private final long windowSizeInMillis;
    private final int maxRequests;

    private final ConcurrentHashMap<String, WindowState> userStateMap = new ConcurrentHashMap<>();

    public SlidingWindowCounterRateLimiter(long windowSizeInMillis, int maxRequests) {
        this.windowSizeInMillis = windowSizeInMillis;
        this.maxRequests = maxRequests;
    }

    public boolean allowRequest(String userId) {
        if (userId == null || userId.isEmpty()) {
            throw new IllegalArgumentException("Invalid UserId - null or empty not allowed");
        }

        long now = System.currentTimeMillis();
        long currentWindowKey = now / windowSizeInMillis;

        WindowState userState = userStateMap.computeIfAbsent(userId, (k) -> new WindowState());
        userState.userLock.lock();
        try {
            if (userState.currentWindowKey != currentWindowKey) {
                if (userState.currentWindowKey == currentWindowKey - 1) {
                    // immediate window
                    userState.previousWindowKey = currentWindowKey - 1;
                    userState.previousCount = userState.currentCount;
                } else {
                    userState.previousWindowKey = currentWindowKey - 1;
                    userState.previousCount = 0;
                }
                userState.currentWindowKey = currentWindowKey;
                userState.currentCount = 0;
            }

            long timeInCurrentWindow = now % windowSizeInMillis;
            double weight = (double) (windowSizeInMillis - timeInCurrentWindow) / windowSizeInMillis;

            double estimateRequests = (userState.previousCount * weight) + userState.currentCount;
            if (estimateRequests+1 <= maxRequests) {
                userState.currentCount++;
                return true;
            }
            return false;
        } finally {
            userState.userLock.unlock();
        }
    }

    public static void main(String[] args) {
        SlidingWindowCounterRateLimiter rateLimiter = new SlidingWindowCounterRateLimiter(2000, 3);
        System.out.println("--- Testing Bob ---");
        System.out.println("Request 1 Allowed : " + rateLimiter.allowRequest("Bob"));
        System.out.println("Request 2 Allowed : " + rateLimiter.allowRequest("Bob"));
        System.out.println("Request 3 Allowed : " + rateLimiter.allowRequest("Bob"));
        System.out.println("Request 4 Allowed : " + rateLimiter.allowRequest("Bob"));

        System.out.println("--- Testing Alice ---");
        System.out.println("Request 1 Allowed : " + rateLimiter.allowRequest("Alice"));
        System.out.println("Request 2 Allowed : " + rateLimiter.allowRequest("Alice"));
    }
}