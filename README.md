# Multi-Tenant Rate Limiter Service

My submission for **Alternative 1: Multi-Tenant Rate Limiter Service**. It is a standalone
Spring Boot service that enforces per-tenant request quotas. Each tenant uses either a fixed-window
or a token-bucket algorithm. Tiers are loaded from a YAML/JSON file that is hot-reloaded. All state
lives in memory and is lock-free.

---

## 1. How to run

Requirements: **Java 17+** and **Maven 3.9+**. No other infrastructure is needed.

```bash
mvn spring-boot:run          # starts on http://localhost:8080
mvn test                     # 46 tests, about 10s
```

Try it:

```bash
# 11 calls against the FREE tenant (10 req/min). The 11th is REJECTED.
for i in $(seq 11); do
  curl -s -X POST localhost:8080/check -H 'Content-Type: application/json' \
       -d '{"tenantId":"acme","apiKey":"acme-key-1"}'; echo
done

curl -s localhost:8080/metrics
```

Tenants and tiers live in [`config/rate-limits.yaml`](config/rate-limits.yaml). Edit the file while
the service runs, and the change applies within 5 seconds. To point at another file, run
`mvn spring-boot:run -Dspring-boot.run.arguments=--ratelimiter.config-location=file:/path/limits.json`.

---

## 2. API

### `POST /check`

```json
{ "tenantId": "acme", "apiKey": "acme-key-1" }
```

| Outcome | Status | Body |
|---|---|---|
| Allowed | `200` | `{"decision":"ALLOWED","tenantId":"acme","limit":10,"remaining":7,"resetAt":"2026-12-17T06:42:00Z"}` |
| Over quota | `200` | `{"decision":"REJECTED", ..., "remaining":0, "resetAt":"...", "retryAfterMs":26781}` |
| Unknown tenant, or key not owned by that tenant | `401` | RFC 9457 `application/problem+json` |
| Missing or blank fields, malformed JSON | `400` | problem+json with an `errors` map of field to message |

The response also sets `X-RateLimit-Limit`, `X-RateLimit-Remaining`, `X-RateLimit-Reset` (epoch
seconds) and, when rejected, `Retry-After` (seconds). A gateway can copy these to its client as they are.

* **`remaining`**: how many more requests would be admitted right now.
* **`resetAt`**: when the quota is *fully* restored. For a fixed window that is the end of the
  window. For a token bucket it is when the bucket is full again.
* **`retryAfterMs`** (REJECTED only): the earliest time a retry can succeed. For a token bucket
  this is far sooner than `resetAt`, because only one token is needed.

**Why REJECTED returns `200` and not `429`.** This is a *decision* service. The call succeeded,
and the decision is the answer. Returning 429 would mix up "your check worked, and the answer is no"
with "the limiter itself is throttling you". It would also make clients branch on status codes for
a normal result. The caller, usually an API gateway, turns `REJECTED` into a 429 for the end user.
Envoy's and Kong's external rate-limit services follow the same model.

### `GET /metrics`

```json
{
  "unauthorizedRequests": 1,
  "tenants": {
    "acme": { "tier": "FREE", "algorithm": "FIXED_WINDOW", "limit": 10, "windowSeconds": 60,
              "allowed": 10, "rejected": 1, "currentUsage": 10, "remaining": 0,
              "resetAt": "2026-12-17T06:42:00Z" }
  }
}
```

`allowed` and `rejected` are counts since startup and survive config reloads. `currentUsage` and
`remaining` are the live state of the current window or bucket. Reading metrics never consumes quota.

### HTTP service or Java library?

I chose an **HTTP service**, but the algorithms in `core/` have **no Spring dependency**. They are
plain classes that take `nowMillis` as an argument. The problem statement asks for a standalone
service shared by many APIs, and a network boundary lets any language or gateway call it. The
service can be deployed, scaled and reconfigured on its own, and it is one place to look for
quota state. The cost is a network hop on every request, which is the main argument for a library.
Keeping `core` framework-free leaves that option open: a latency-critical caller could embed it
for local limiting (see section 6).

---

## 3. Design

```
web/        RateLimitController, DTOs, ApiExceptionHandler (problem+json)
service/    RateLimiterService: authenticate, find the tenant's limiter, record metrics
config/     ConfigParser (parse + validate), ConfigStore (atomic snapshot + hot reload)
core/       RateLimiter, FixedWindowRateLimiter, TokenBucketRateLimiter (no Spring, no clock)
```

### Algorithms

**Fixed window.** A counter per epoch-aligned window (`[k·W, (k+1)·W)`). It is the simplest
algorithm and the easiest to explain to a customer ("100 per calendar minute"). Its known weakness
is that a client can send `limit` requests at 12:00:59.9 and another `limit` at 12:01:00.0. That
is 2× the limit in about 100 ms.

**Second algorithm: token bucket** (I chose it over a sliding window). It holds `limit` tokens and
refills continuously at `limit / window`.

* **It fixes the boundary-burst problem**, which is the reason to offer a second algorithm. Over
  any interval of length `t`, it admits at most `limit + rate·t`. There is no 2× spike at a boundary.
* **It needs O(1) state per tenant**: two `long`s. A sliding-window *log* needs O(limit)
  timestamps per tenant. For an ENTERPRISE tenant at 50k/min that is 50k entries, plus GC churn.
  A sliding-window *counter* is O(1) but only approximate: it assumes traffic in the previous
  window was evenly spread.
* **Bursts are a deliberate feature.** Real clients are bursty (page loads, batch jobs). A
  token bucket allows a burst up to capacity, then smooths to the average rate. That matches how
  we would explain a quota to a tenant.
* **Its state is one small immutable value**, so it fits the same lock-free CAS design as the
  fixed window. A sliding log does not.

**Exact arithmetic.** The bucket does not store a fractional `double` of tokens, because floating
point drift can turn 1.0 into 0.9999999 and cause a wrong rejection. Instead, it counts in
*units* where 1 token = `windowMillis` units. Each elapsed millisecond adds exactly `limit` units,
so everything is an exact `long`. `LimitPolicy` caps `limit ≤ 1e9` and `window ≤ 1 day`, which
keeps `limit × windowMillis` from overflowing. A test checks the odd rate "7 per 3 s" tick by tick.

### Concurrency approach

The goal from the brief: low p99, no locks held across I/O, and no global synchronization.

| Step on the `/check` path | Mechanism | Contention |
|---|---|---|
| Read config | one volatile read of an immutable `RateLimitConfig` snapshot | none |
| Authenticate | `Map.get` on the immutable snapshot | none |
| Find limiter | `ConcurrentHashMap.get` (never locks). `computeIfAbsent` runs once per tenant | none after first call |
| Admit or reject | **CAS loop** on the tenant's own `AtomicReference<State>` | only between threads of the *same* tenant |
| Count | `LongAdder` (striped counter) | effectively none |

* **A single CAS over an immutable record** (`Window(start, count)` or `Bucket(units, lastRefill)`).
  The window rollover and the increment happen in *one* atomic step, so there is no
  check-then-act race. In a design with separate `AtomicLong`s, one thread can reset the window
  while another increments the old count.
* **Rejections never write.** An over-quota tenant, which is the case under attack or overload,
  only reads shared state. It causes no CAS retries and no cache-line ping-pong.
* **Why lock-free over a per-tenant `synchronized`?** The critical section is a few arithmetic
  operations, so either would be fast. CAS has no lock convoys, no parking, and no priority
  inversion when a thread is descheduled mid-section. Under heavy same-tenant contention, CAS
  retries are cheap because the loop body has no side effects.
* **No I/O on the request path.** Config is read, parsed and validated on the scheduler thread.
  Requests only see the resulting snapshot.
* **Time is passed in** (`tryAcquire(nowMillis)`), never read inside the algorithm. That makes the
  algorithms pure functions of (state, now), and the tests deterministic.
* **Clock going backwards** (NTP step): a fixed window never re-opens an older window, and a
  bucket never credits time it has already seen. Both cases have tests.

### Tenants, tiers and authentication

```yaml
tiers:
  FREE:       { algorithm: FIXED_WINDOW, limit: 10,   windowSeconds: 60 }
  PRO:        { algorithm: TOKEN_BUCKET, limit: 1000, windowSeconds: 60 }
  ENTERPRISE: { algorithm: TOKEN_BUCKET,              windowSeconds: 60 }   # no default limit
tenants:
  - { tenantId: initech,  tier: PRO, algorithm: FIXED_WINDOW, apiKeys: [initech-key-1] }
  - { tenantId: umbrella, tier: ENTERPRISE, limit: 50000,     apiKeys: [umbrella-key-1] }
```

* A tenant inherits `algorithm`, `limit` and `windowSeconds` from its tier and may override any
  of them. That covers both "ENTERPRISE = custom" and "algorithm selectable per tenant".
  ENTERPRISE has no default limit, so forgetting a tenant's contracted limit is a config error,
  not a silent fallback.
* **The quota belongs to the tenant, not the key.** All of a tenant's keys share one bucket.
* **The `apiKey` must belong to the `tenantId`.** Otherwise anyone could spend or probe another
  tenant's quota just by sending its ID. An unknown tenant and a wrong key return the *same* 401,
  so the endpoint cannot be used to discover which tenants exist.
* **Strict validation.** Unknown fields (`limt: 100`), duplicate keys, duplicate tenants, keys
  shared between tenants, unknown tiers, and missing or out-of-range limits are all rejected.
  Every problem is reported in one message, not just the first.

### Hot reload

* `ConfigStore` polls the file (default every 5 s) and compares its *content*, not its mtime.
  Polling works the same for in-place edits, atomic-rename saves, and Kubernetes ConfigMap symlink
  swaps. `WatchService` is unreliable for the last two, and on macOS it polls anyway.
* A new config is parsed and validated, then swapped in with a single atomic reference write, so
  every request sees exactly one config version.
* **An invalid edit is logged and ignored.** The last good config keeps serving. A typo in
  production must never remove every tenant's limits. At **startup**, by contrast, an invalid or
  missing file **stops the app (fail fast)**. With no known-good config, refusing to start is safer
  than starting unprotected.
* **Limiter state survives a reload unless that tenant's policy changed.** Editing one tenant
  does not give every other tenant a fresh quota. A tenant whose policy did change gets a fresh
  limiter. Removed tenants are dropped and get 401.

---

## 4. Testing strategy

The tests concentrate on what is hard to get right: concurrency, time, and config edge cases.

| Test | What it shows |
|---|---|
| `RateLimiterConcurrencyTest` | **The hammer test.** 64 threads × 2,000 calls released together from a latch. With time frozen, *exactly* `limit` are admitted for both algorithms. With time advancing across many fixed-window boundaries, no window admits more than `limit`. With refill running, the bucket never admits more than `capacity + rate·elapsed`. |
| `RateLimiterServiceTest` | The full service path under 48 threads, across 2 tenants and 3 keys: each tenant gets exactly its limit, the two keys of one tenant share one quota, and `allowed + rejected` equals the number of calls. Also: tenant isolation, auth failures consume no quota, and hot reload (policy change, unchanged tenant keeps state, removed tenant, invalid file, deleted file). |
| `FixedWindowRateLimiterTest`, `TokenBucketRateLimiterTest` | Boundaries to the millisecond, reset and retry-after values, refill rate, exact fractional refill, no overfill after long idle, clock going backwards, and the largest allowed policy without overflow. |
| `ConfigParserTest` | Tier inheritance and overrides, key ownership, every validation rule reported at once, typo and duplicate-key detection, JSON input. |
| `RateLimitApiIntegrationTest` | Through HTTP with `@SpringBootTest` and MockMvc, with an injected test clock. Checks the JSON contract, headers, `401`/`400` problem bodies, and `/metrics`. |

**Checking that the hammer test catches races.** I replaced `compareAndSet` with a plain `set` in
`FixedWindowRateLimiter` and re-ran the tests. They admitted **2,881 requests against a limit of
1,000** and failed. A concurrency test is only worth having if it fails on the bug it targets.

All time-dependent tests use an injected clock. None of them sleep, so none are timing-flaky.

---

## 5. Trade-offs I made

* **Fixed windows are aligned to the epoch, not to each tenant's first request.** This is
  simpler and predictable ("resets on the minute"), and it matches what a distributed Redis
  version would do. The downside is that every tenant resets at the same instant, which can cause
  a synchronized burst. Per-tenant jitter on the offset would fix that.
* **No standalone `burst` setting.** Bucket capacity equals `limit`. A separate `capacity` and
  `refillRate` is a small change, but it adds a config dimension to explain.
* **API keys are stored in plain text in the config file.** That is fine for this exercise. In
  production they would be hashed (SHA-256 lookup), come from a secrets store, and be compared in
  constant time.
* **`/metrics` is JSON and unauthenticated.** In production it would be a Micrometer/Prometheus
  endpoint on a separate management port, with tenant-level detail behind auth.
* **Wall clock (`Clock.millis()`) and not `System.nanoTime()`.** `resetAt` has to be a wall-clock
  instant anyway, and the clock-skew cases are handled explicitly. A monotonic source for
  elapsed time would be slightly more robust.

## 6. With more time

* A JMH benchmark and a load test (Gatling or k6) to put actual numbers on p50/p99 under
  same-tenant contention versus cross-tenant spread.
* Micrometer metrics (counters plus a `/check` latency histogram) and structured logs.
* A protected admin endpoint to force a reload or inspect and reset one tenant.
* Separate *per-key* limits under the tenant limit (nested quotas), and per-endpoint cost weights.
* Evict idle limiters. Today one small object per configured tenant is kept for the process
  lifetime, which is fine for hundreds or thousands of tenants but not for millions of keys.

## 7. Production scale: multiple instances

In-memory state means that with N instances, each enforces the full limit on its own. The
effective limit becomes up to N × `limit`. The options:

**A. Centralized store (Redis): my default choice.**
Each check runs one Lua script (`EVALSHA`) that does the same read-refill-decrement atomically on
the Redis server. For the fixed window it is `INCR` plus `PEXPIRE` on key `rl:{tenant}:{window}`.
For the bucket it is the same math as `TokenBucketRateLimiter`, on a hash of `units` and `last`,
using Redis `TIME` so that instance clocks don't matter.
*Pros:* exact global limits, and instances stay stateless and can autoscale freely.
*Cons:* adds about 0.3–1 ms per check, and Redis becomes a dependency on the hot path.
*Mitigations:* Redis Cluster, with each tenant's keys in one hash slot via `{tenantId}` hash tags.
A short timeout, plus an explicit **fail-open or fail-closed policy per tier** for when Redis is
down. I'd fail open for paying tiers and fail closed for FREE.
The code change is small: `RateLimiter` is already an interface, so a `RedisRateLimiter` is
another implementation, and the service and HTTP layers stay the same.

**B. Consistent hashing / tenant affinity.** The gateway routes each tenant to one owning
instance (consistent hashing on `tenantId`), and the in-memory design works as is.
*Pros:* no network hop for state, and the lowest latency.
*Cons:* rebalancing when instances join or leave loses or duplicates some state, and one very
hot tenant cannot be spread over more than one node. It also needs a smart router (Envoy ring-hash).
This is good for a very latency-sensitive tier.

**C. Local limiting plus periodic sync (approximate).** Each instance enforces `limit / N`, or
reserves batches of tokens from Redis (for example 50 at a time) and spends them locally.
*Pros:* almost no hot-path cost.
*Cons:* over- or under-admits by up to one batch per instance, and `N` must be known.
This is the right choice at very high request rates, where being off by a few percent is acceptable.

**Where I'd land:** A (Redis with Lua) as the default, since it is exact and simple to operate,
and C's token-batching for the few largest tenants if Redis round-trips become the bottleneck.

Other production changes: tenant config would live in **Postgres**, the source of truth that an
admin UI or billing system writes. Changes would reach instances through a change event or a
short-TTL cache instead of a file. Instances would still swap immutable snapshots exactly as
`ConfigStore` does now, so that code path stays the same.
