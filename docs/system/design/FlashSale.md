Requirement Gathering (Functional & Non-Functional)

Core user funnel (View -> Waiting Room -> Claim/Hold -> Checkout -> Payfast Webhook -> Order Confirm -> Notify), plus 10-minute unpaid hold release and explicit out-of-scope boundaries.

Scale, p99 < 200ms claim latency, zero oversell (orders <= stock), strict isolation from regular storefront traffic, bot fairness, and availability at 12:00:00.

Explicit consistency split: strong consistency on atomic stock check-and-hold vs. eventual consistency on checkout, Payfast webhooks (1–3s), order updates, and notifications.