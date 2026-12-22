# Simulation client

Acts as the bank's customers, partners and staff. It creates realistic traffic, checks that every
journey works on a running stack, and records and replays what happened over HTTP and Kafka.

It is separate from the offline WireMock replay in `tests/replay/`, which tests one service at a time.

| Command | What it does |
|---|---|
| `run [-for 10m]` | Continuous traffic until stopped. This is the default, and what Kubernetes runs. |
| `check [journey...]` | Runs each journey once and exits 1 if one fails. |
| `record -out FILE [-for 2m] [journey...]` | Runs the journeys, or traffic, and writes the requests, replies and Kafka records. |
| `replay http FILE` | Sends the recorded requests again as new customers and compares the replies. |
| `replay kafka FILE -brokers HOST:PORT` | Publishes the recorded Kafka records again. |
| `list` | Shows the journeys. |

`<command> -h` shows every flag.

## Quick start

With the Compose stack up:

```bash
docker compose --profile simulation up -d simulation-client          # continuous traffic
docker compose --profile simulation run --rm simulation-client check # check everything once
```

Or from a shell with Go, without Kafka, because Compose does not publish the broker:

```bash
cd simulation-client
cp .env.example .env && set -a && . ./.env && set +a
make check
```

### Staff journeys

Journeys that need bank staff (held transfers, KYC and dispute reviews, data-sharing registration,
ledger operations) are skipped until there are staff. Two are needed, because some decisions need a
second person:

```bash
cd simulation-client && make operators   # prints the two ids, 1 and 2 on a new database
cd ..
export DISPUTES_OPERATOR_IDS=1,2 KYC_OPERATOR_IDS=1,2 OPENBANKING_ADMIN_IDS=1,2
export SIM_OPERATOR_USERNAME=harper.clark.001 SIM_SECOND_OPERATOR_USERNAME=ava.thompson.002
docker compose --profile simulation up -d
```

`check` prints why each skipped journey was skipped, and `-strict` fails when a journey, or a part of one, did not run.

## Journeys

The journeys cover every operation in `contracts/` (OpenAPI, gRPC, Kafka), either by calling it or by
making the bank call it. `internal/journey/contract_test.go` fails when a contract gains something
that no journey covers.

Three journeys run only when named, because the default stack does not have what they need or because
they leave something behind:

- `outbound-payments` needs the payments overlay. For traffic, set `JOURNEY_WEIGHTS=outbound-payments=5`.
- `poison-event` publishes a record nobody can read, and checks that the notifications behind it still arrive.
- `end-of-day` closes the ledger's business day.

Some customers in continuous traffic make mistakes that the bank must refuse, such as overdrawing.
A refusal is a success for the simulator; accepting the mistake is a failure.

## Record and replay

```bash
go run ./cmd/simulation-client record -out busy.recording.jsonl -for 2m
go run ./cmd/simulation-client replay http busy.recording.jsonl -events
go run ./cmd/simulation-client replay kafka busy.recording.jsonl -brokers localhost:9092 -suffix .replay
```

A recording is JSON Lines, with one request or Kafka record on each line. Git ignores
`*.recording.jsonl`. Passwords and tokens are stored as the name of their setting, never the value.
The replies are not redacted, so treat a recording of a shared stack as customer data.

**HTTP.** A recording uses new customers only, because seeded ones carry limits and payees from
earlier runs. The replay registers its own new customers and puts each new id, token and idempotency key where the
old one was. Different customers run in parallel, and a request waits for the ones whose values it
uses. It compares each reply's status and shape with the recording, not values such as ids and
balances. `-events` also waits for the same kinds of Kafka events. `-speed 1` keeps the recorded
pace, and `-copies 10` replays as ten times the customers.

**Kafka.** The replay keeps keys, headers and order, and translates schema ids to the target's registry.

- `-brokers` is required, so a replay cannot go to a live cluster by accident. `-dry-run` shows what it would send.
- `-suffix .replay` writes to new topics beside the live ones.
- Without a suffix the bank's consumers receive the records as duplicates, which they must ignore.
  `-wait-groups notification-service` waits until they have read them.
- `record -kafka-only -for 5m` records what is on the topics without sending any requests.

## Settings

| Variable | Default | |
|---|---|---|
| `TARGET_BASE_URL` | `http://localhost:3000` | Frontend. Most journeys go through it, as a browser would. |
| `API_GATEWAY_URL`, `OPENBANKING_URL`, `AI_SERVICE_URL`, `NOTIFICATION_SERVICE_URL`, `KYC_AUDIT_URL` | none | Services with operations the frontend does not offer. Without one, its steps are skipped. |
| `MTLS_CA`, `MTLS_CERT`, `MTLS_KEY` | none | Client certificate for `KYC_AUDIT_URL`. |
| `KAFKA_BROKERS`, `SCHEMA_REGISTRY_URL` | none | Turns on event checks and Kafka recording. |
| `KAFKA_SASL_MECHANISM`, `KAFKA_SASL_USERNAME`, `KAFKA_SASL_PASSWORD` | none | For a broker that needs sign-in. |
| `SIM_USER_PASSWORD` | `SimUser123!` | Password of the seeded and the new customers. |
| `SIM_OPERATOR_USERNAME`, `SIM_OPERATOR_PASSWORD`, `SIM_SECOND_OPERATOR_USERNAME`, `SIM_SECOND_OPERATOR_PASSWORD` | none | Staff. |
| `OPS_WEBHOOK_TOKEN`, `DISPUTES_INTERNAL_TOKEN` | none | For incident alerts and dispute research. |
| `REQUEST_TIMEOUT`, `MAX_RETRIES` | `15000`, `5` | Milliseconds; retries of transient failures. |
| `JOURNEYS_DISABLED` | none | Comma-separated journeys to leave out. |
| `JOURNEY_WEIGHTS` | see `list` | Share of the traffic, such as `money=40,kyc=0`. |
| `TOTAL_USERS`, `EXISTING_USER_PERCENTAGE` | `1000`, `80` | Seeded customers, and how often one returns instead of someone new joining. |
| `MIN_ACTION_DELAY`, `MAX_ACTION_DELAY`, `SESSION_DURATION_MS`, `NEW_USER_DELAY` | `1000`, `5000`, `300000`, `2000` | Milliseconds. |
| `BURST_ENABLED` | `true` | A random walk with spikes. `false` keeps `CONCURRENT_USERS` (10) active. |
| `BURST_BASE_USERS`, `TRAFFIC_MEAN_USERS`, `BURST_PEAK_USERS` | `2`, `5`, `14` | Lowest, usual and highest number of active customers. |
| `TRAFFIC_REVERSION`, `TRAFFIC_VOLATILITY`, `TRAFFIC_UPDATE_MS`, `TRAFFIC_UPDATE_JITTER`, `TRAFFIC_SPIKE_CHANCE`, `TRAFFIC_SPIKE_MAG` | `0.25`, `2.2`, `5000`, `0.5`, `0.07`, `8` | Shape of the walk. |
| `ERROR_INJECTION_ENABLED`, `ERROR_INJECTION_PROBABILITY` | `true`, `0.05` | Customer mistakes. |
| `ERROR_SPIKE_ENABLED`, `ERROR_SPIKE_PROBABILITY`, `ERROR_SPIKE_MINUTES`, `ERROR_SPIKE_DURATION` | `true`, `0.6`, `10,40`, `2` | More mistakes at these minutes of each hour, for this many minutes. |
| `HTTP_ADDR` | `:3001` | `/healthz` and Prometheus `/metrics` while `run` is active. |
| `METRICS_INTERVAL`, `LOG_LEVEL` | `30000`, `info` | How often totals are logged, and the log level. |
| `OTEL_EXPORTER_OTLP_ENDPOINT` | none | Turns on traces over OTLP HTTP. |

## Kubernetes

`kubernetes/base` runs it as `banking-sim`. The base has no Temporal, so its ConfigMap disables the
journeys that need workers, and `overlays/full` turns them on again. Kafka checks and staff are off
there until the settings above are added.
