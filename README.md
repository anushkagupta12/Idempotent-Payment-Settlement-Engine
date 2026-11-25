# Distributed Idempotent Payment & Settlement Engine

Spring Boot 3.3 / Java 21 payment service. PostgreSQL (JPA + Flyway) is the system of record. Redisson provides
per-account locks, a transactional outbox is relayed to Kafka, Spring Security protects the API, and
Actuator/Micrometer exposes Prometheus metrics.

## What is guaranteed, and where it is enforced

| Guarantee | Mechanism | Verified by |
|---|---|---|
| A request executes at most once per `Idempotency-Key` | `INSERT ... ON CONFLICT DO NOTHING` claim in Postgres (`idempotency_keys`). Postgres is the only source of truth; there is no Redis idempotency cache. Keys are scoped per authenticated user. | `PaymentExactlyOnceTest` (25 concurrent, same key: exactly one executes); k6 load run (all replays returned the same transaction) |
| A retry of a finished request returns the same result | Terminal outcome is stored in the same transaction as the money movement | `replay_*`, `crashAfterCommit_*` |
| A crashed request can be retried | The claim carries a lease (`locked_until`). An expired `IN_PROGRESS` claim is taken over by a compare-and-set | `crashAfterClaim_*`; `SIGKILL` run (see below) |
| Money moves atomically | One transaction: both balances, both ledger rows, payment status, idempotency record, outbox event | `happyPath_*`, reconciliation checks after every run |
| No double posting, even if application logic is wrong | `UNIQUE (transaction_id, entry_type)`, `UNIQUE (idempotency_key)`, `CHECK (balance_cents >= 0)` | `ledgerHardBackstop_rejectsDoublePosting` |
| Concurrent balance updates are safe | Redisson lock (reduces contention) + Hibernate `@Version` + Spring Retry (the actual correctness guard) | `oppositeDirectionTransfers_noDeadlock_noDrift`; `RedissonLockingTest` (real Redisson on a real redis-server); Redis `FLUSHALL` under load |
| A Redis outage fails closed and recovers | Lock errors are wrapped as retryable, the lease is released, nothing terminal is recorded | `RedissonLockingTest.redisDown_*`; manual run against the Docker stack |
| Events are not lost if Kafka is down | Transactional outbox + relay (`FOR UPDATE SKIP LOCKED`) | `KafkaDownTest`, `OutboxRelayTest`; manual run against the Docker stack |
| Committed events reach Kafka | The relay publishes, then sets `published_at` | `KafkaOutboxTest` (embedded broker) |

### Outcome rules
- **Money moved**: `COMPLETED`, replayed on retry (HTTP 200, `"replayed": true`).
- **Certain no money moved** (gateway decline, insufficient funds): terminal `FAILED`, replayed on retry (HTTP 422).
- **Anything unknown** (lock timeout, Redis or DB outage): no terminal record. The lease is released and the client gets
  503 with `Retry-After`. Retrying with the same key is safe.

## Architecture in brief

```
POST /api/v1/payments (Basic auth, Idempotency-Key)
  PaymentService (not transactional)
    1. IdempotencyStore.begin()       claim the key in Postgres (own short transaction)
    2. create/load payment row        UNIQUE(idempotency_key) makes takeover safe
    3. gateway.authorize()            idempotent on payment id
    4. Ledger.transfer()              acquire both account locks in sorted order, then
         SettlementExecutor.settle()  ONE transaction: balances + ledger + payment
                                      + idempotency completion + outbox row
                                      (@Retryable wraps @Transactional: each retry is a fresh transaction)
    5. gateway.capture()              after commit
  OutboxRelay (scheduled)             outbox_events -> Kafka topic payment-events
```

Locks are taken in lexicographic order, so opposite-direction transfers cannot deadlock. The lock is an optimization:
correctness does not depend on it, because Redis locks are not safe across failover or long pauses.

## Run

Requires JDK 21 and Docker.

**Infrastructure in Docker, app on the host:**

```bash
docker compose up -d postgres redis kafka
mvn spring-boot:run
```

**Everything in Docker (builds the image, runs as a non-root user):**

```bash
docker compose up -d --build
```

If you applied an earlier version of the schema to the Postgres volume, Flyway will fail with a checksum mismatch.
Run `docker compose down -v` to wipe the volume (this deletes its data).

Demo users (override with `ALICE_PASSWORD`, `BOB_PASSWORD`, `ADMIN_PASSWORD`): `alice/alice-dev` owns `ACC-123`,
`bob/bob-dev` owns `ACC-456`, `admin/admin-dev` can read reconciliation and metrics.

```bash
curl -u alice:alice-dev -X POST http://localhost:8080/api/v1/payments \
  -H "Content-Type: application/json" -H "Idempotency-Key: test-key-1" \
  -d '{"sourceAccountId":"ACC-123","targetAccountId":"ACC-456","amountCents":1500}'
# Repeat the exact command: HTTP 200, "replayed":true, same transactionId.

curl -u admin:admin-dev http://localhost:8080/api/v1/admin/reconciliation   # netLedgerBalance must be 0
```

The simulated gateway declines 10% of payments by default. A decline returns HTTP 422 `GATEWAY_DECLINED` and is replayed
like any other result. Set `payment.gateway.simulated-failure-rate: 0` to disable it.

`GET /actuator/health` is public. Other actuator endpoints and `/api/v1/admin/**` require the `admin` user.

## Tests

```bash
mvn test
```

27 tests, no Docker needed. The suite starts a real PostgreSQL binary (zonky), a real `redis-server` process
(embedded-redis) and an in-JVM Kafka broker (spring-kafka-test). Most tests use the in-JVM lock provider for speed;
`RedissonLockingTest` switches to the real Redisson provider.

## Verified against the Docker stack

These were run by hand against `docker compose` (Postgres 16, Redis 7, Kafka 3.7), on one developer machine.

| Scenario | Result |
|---|---|
| Fresh start | Flyway applied V1; app healthy in about 15s inside the container |
| Payment, replay, changed payload, wrong owner, bad password | 201, then 200 replay with the same id; 422; 403; 401 |
| Redis stopped mid-request | 503 with `Retry-After`, no money moved, lease released; after restart the same-key retry completed on the same payment row |
| Kafka stopped | Payment returned 201 in about 260 ms; the outbox event stayed unpublished, then was published once within seconds of Kafka returning |
| Load (k6, 40 virtual users, 30s, both directions, unique key per request, each success replayed once) | 1,237 iterations at about 76 requests/s, p95 1.42s. All 1,093 replays returned 200 with the same transaction id. 0 unexpected 5xx. Total money unchanged, ledger balanced |
| `SIGKILL` of the app with 57 requests in flight, then restart | Total money unchanged; ledger exactly 2 rows per completed payment; 0 unbalanced transactions. 55 abandoned claims were later retried with the same key: 51 completed, 4 declined by the gateway, 0 duplicate payments |
| Redis `FLUSHALL` every 2s during load (drops all locks) | 3 locks were observed vanishing under their holders. Money unchanged, no negative balances, ledger balanced, no duplicate payments |

Reproduce the load test (the container runs on the compose network):

```bash
docker run --rm --network payment-engine-spring_default -v "$PWD/loadtest:/scripts" \
  -e VUS=40 -e DURATION=30s grafana/k6 run /scripts/load.js
```

The load test sends every payment between the same two accounts, so all requests contend for the same two locks. That is
close to the worst case; do not read the throughput figure as a capacity number.

## Known limits

- **Stuck payments after a lock timeout.** When a request returns 503 (lock wait is 2s), its payment stays `PROCESSING`
  and its key stays `IN_PROGRESS` until the client retries. No money moves, but nothing server-side cleans these up. In
  the 30s load run, 20 of 1,237 requests ended this way (the load client does not retry 503s).
- **Gateway authorization is not voided on that path.** The hold is voided only for insufficient funds. With a real
  provider, a request that is never retried would leave the hold until it expires.
- **Kafka delivery is at-least-once.** If the app dies after Kafka acknowledges but before `published_at` is set, the
  event is sent again. There are no consumers in this repo; consumers must dedupe on the payment id. This window was not
  forced in testing.
- **The gateway is simulated.** A real provider needs the payment id passed as its idempotency key. A failed capture
  after settlement is only logged (a reconciliation job is needed); the simulator never fails a capture, so that path is
  untested.
- **Redisson locks are not failover-safe**, and failover (Sentinel or Cluster) was not tested. `FLUSHALL` is only a
  stand-in. It shows the invariants hold while locks disappear, not that two threads never overlapped.
- **Lease timing.** The unit tests expire the lease directly. In the `SIGKILL` run the leases had expired naturally, but
  retries came minutes later, so the 60s boundary itself was not measured.
- **Auth is demo-grade**: HTTP Basic, in-memory users, default passwords unless overridden. Use an OAuth2 resource
  server (JWT) for anything real.
- **Single-node infrastructure.** One Postgres, one Redis, one Kafka broker, one app instance in every test.
