package sample2026.walmart1.ratelimiter;


import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

public class SlidingWindowRateLimiter {

    private static class WindowState {
        long currentWindowKey;
        int currentCount;
        long previousWindowKey;
        int previousCount;

        ReentrantLock userlock = new ReentrantLock();
    }

    private long windowSizeInMillis;
    private int maxRequests;

    private ConcurrentHashMap<String, WindowState> userStateMap = new ConcurrentHashMap<>();

    public SlidingWindowRateLimiter(long windowTimeInMillis, int maxRequests) {
        this.windowSizeInMillis = windowTimeInMillis;
        this.maxRequests = maxRequests;
    }

    public boolean allowRequest(String userId) {
        if (userId == null || userId.isEmpty())
            throw new IllegalArgumentException("UserId cannot be null or empty");

        long now = System.currentTimeMillis();
        long currentWindowKey = now/ windowSizeInMillis;

        WindowState userState = userStateMap.computeIfAbsent(userId, (k) -> new WindowState());
        userState.userlock.lock();
        try {
            if (userState.currentWindowKey != currentWindowKey) {
                if (userState.currentWindowKey == currentWindowKey - 1) {
                    userState.previousCount = userState.currentCount;
                } else {
                    userState.previousCount = 0;
                }
                userState.previousWindowKey = currentWindowKey - 1;
                userState.currentWindowKey = currentWindowKey;
                userState.currentCount = 0;
            }

            long timeInCurrentWindow = now % windowSizeInMillis;
            double weight = (double) (windowSizeInMillis - timeInCurrentWindow) / windowSizeInMillis;
            double estimatedRequest = (weight * userState.previousCount) + userState.currentCount;
            if (estimatedRequest + 1 <= maxRequests) {
                userState.currentCount++;
                return true;
            }
            return false;
        } finally {
            userState.userlock.unlock();
        }
    }

    public static void main(String[] args) {
        SlidingWindowRateLimiter rateLimiter = new SlidingWindowRateLimiter(2000, 3);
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
