# CoreBank Lite

[![CI](https://github.com/Lucifer0798/corebank/actions/workflows/ci.yml/badge.svg)](https://github.com/Lucifer0798/corebank/actions/workflows/ci.yml)
[![CodeQL](https://github.com/Lucifer0798/corebank/actions/workflows/codeql.yml/badge.svg)](https://github.com/Lucifer0798/corebank/actions/workflows/codeql.yml)

A retail banking account and transaction platform, built the way a core banking backend
actually works: every rupee that moves is recorded as a balanced double-entry posting, money
movement is safe to retry, and nothing is ever edited after it has been booked.

Phase 1 shipped the backend. Phase 2 added Keycloak as the identity provider, Redis as a caching
layer, Kafka as an event feed of every posting, and a React frontend that drives the whole
system through a browser instead of curl. Phase 3 adds metrics and distributed tracing
(OpenTelemetry, Prometheus, Grafana), a CI pipeline (GitHub Actions, CodeQL), and static/image
security scanning (SonarQube, Trivy). Phase 4 adds a real-infrastructure test suite
(Testcontainers, REST Assured), a k6 load test for money movement, and a Kubernetes deployment
verified against a local `kind` cluster. Phase 5 adds bank-wide search: OpenSearch, fed by the
same Kafka events Phase 2 already publishes, behind two new endpoints under `/api/v1/search`.
Phase 6 adds a gRPC read surface over the same service layer, and moves the local Kubernetes
deployment from a shell script to Terraform. Phase 7 adds a Python/FastAPI spending-insights
tier that categorises transactions off the same Kafka feed, with the model tracked in MLflow.

---

## What it does

| Capability | Detail |
| --- | --- |
| Customer onboarding | Create customers, run a KYC decision. An unverified customer cannot open an account, and money cannot leave the accounts of one whose KYC lapses later; payments in still arrive. Suspend or close a customer, with who and why kept. |
| Accounts | Savings and current accounts, opened at a zero balance. Current accounts may carry an overdraft. |
| Money movement | Deposits, withdrawals and internal transfers, each posted as two balanced ledger legs. |
| FX | Cross-currency transfers, posted as four legs through per-currency position accounts, with the book valued and marked to market. |
| Interest | Savings balances accrue daily at full scale and capitalise monthly as a real posting, from the 1st until paid. |
| Ledger check | A nightly and on-demand report that every running total still matches the ledger it summarises. |
| Velocity limits | A per-account daily debit ceiling and a per-posting ceiling, counted from the ledger. |
| Holds | Authorisation holds reserve money without posting it. Captured, released, or expired by a sweep. |
| Scheduled transfers | Standing instructions -- once, daily, weekly or monthly -- posted by a background runner, set up and cancelled from the account page. |
| Reversals | An admin can undo a posting. The correction is its own transaction with mirrored legs -- nothing is edited or erased. |
| Idempotency | Every money-moving `POST` requires an `Idempotency-Key`. Retries never post twice. |
| Statements | Paginated account history, newest first, signed from that account's point of view. |
| Security | Keycloak-issued JWTs, three realm roles. Customers can read only their own accounts. |
| Caching | Account detail reads go through Redis with a short TTL; a Redis outage just means no caching. |
| Events | Every posted transaction is published to Kafka once its database transaction commits. |
| Notifications | Each customer is told when money moves on their account -- once per posting, even when Kafka delivers the message twice. |
| Search | Bank-wide, cross-account transaction and customer search (OpenSearch), fed by the same Kafka events -- not the per-account statement or unfiltered customer list, both Postgres-backed. |
| gRPC | A read-only service-to-service surface (accounts, transactions, streamed statements) over the same service layer and the same Keycloak tokens as REST. |
| Spending insights | A separate Python service categorises each posting off the Kafka feed and serves per-customer spending summaries. Read-only: it never writes to the ledger. |
| Errors | RFC 7807 problem documents with a stable machine-readable `code` on every failure. |
| Frontend | A React SPA: customer onboarding and KYC, account opening, deposits/withdrawals/transfers, statements, holds, standing instructions, notifications, and admin-only reversals. |
| Observability | Every request traced end to end (OpenTelemetry/Tempo); business and platform metrics in Grafana. |
| CI | Every push builds and tests the backend and frontend, scans the Docker image with Trivy, and runs CodeQL. |
| Docs | Swagger UI at `/swagger-ui.html`, OpenAPI JSON at `/v3/api-docs`. |

---

## Running it

### The full stack, via Docker

```bash
docker compose up --build
```

Brings up PostgreSQL, Keycloak, Redis, Kafka, Kafka UI, a Kafka lag exporter, OpenSearch, Prometheus, Alertmanager,
Mailpit, Tempo, Grafana,
the spending-insights service and the application together. First build takes a few minutes.
Once it's up:

| | |
| --- | --- |
| API | <http://localhost:8080>, Swagger UI at `/swagger-ui.html` |
| gRPC | `localhost:9091`, plaintext with reflection on — `grpcurl -plaintext localhost:9091 list` |
| Spending insights | <http://localhost:8000>, OpenAPI docs at `/docs` |
| Keycloak admin console | <http://localhost:8081> (`admin` / `admin`) |
| Kafka UI | <http://localhost:8082> — watch `corebank.transactions.posted` fill up as you post transactions |
| OpenSearch | <http://localhost:9200> — `curl localhost:9200/corebank-transactions/_search` to see the raw documents |
| Grafana | <http://localhost:3000> (no login needed) — the **CoreBank Overview** dashboard, and every request's trace under Explore → Tempo |
| Prometheus | <http://localhost:9090> |
| Alertmanager | <http://localhost:9093> — what is firing, and silences |
| Mailpit | <http://localhost:8025> — the inbox every [alert email](#alerts) lands in locally |
| PostgreSQL | `localhost:5433` (not 5432 — see below) |
| Redis | `localhost:6379` |

The database is published on **5433**, not 5432, so the stack does not collide with a
PostgreSQL already installed on the host. Override it with `POSTGRES_HOST_PORT` if you prefer
another port; the application container reaches the database at `postgres:5432` over the
compose network either way.

### The frontend

```bash
cd frontend
npm install
npm run dev
```

Opens on <http://localhost:5173>. It talks to Keycloak directly for login (never through the
backend), to the Java API at `localhost:8080`, and to the insights service at `localhost:8000`
for the spending-insights widget and the categoriser tool; all three need to already be running.
See [frontend/.env.example](frontend/.env.example) if any of them is running somewhere else.

Staff (TELLER/ADMIN) get a **Search** page — bank-wide transaction and customer search, a
categoriser playground, and a click-through to a transaction's ledger legs. That transaction view
is also where an **ADMIN** can reverse a posting: the card states what a reversal does before
asking for the mandatory reason, and when a posting cannot be reversed it says which of the two
rules applies rather than hiding the control. A TELLER never sees it at all — the backend refuses
them regardless, so offering a disabled button would only imply the split is negotiable.

An account page also lists the **standing instructions** touching that account, in both
directions and signed from that account's side, since the same mandate is money leaving one
account and arriving in another. A customer sees their own; only staff can set one up or
cancel it. The list leads with what the API exposed but nothing previously showed: a mandate
that has started failing, with the backend's own reason attached, and one that has been
suspended after too many failures -- which is terminal, so the card says to set up a
replacement rather than leaving someone hunting for a resume button. Every customer view
(staff viewing one customer, or a CUSTOMER role viewing their own accounts) gets a **Spending
insights** section: category breakdown and recent categorised entries, pulled live from the
insights service.

### The backend alone, against a host PostgreSQL

```bash
./mvnw spring-boot:run
```

Authenticated endpoints still need Keycloak, Redis and Kafka reachable — start just those three
from Compose (`docker compose up -d keycloak redis kafka`) alongside a host PostgreSQL. See
[docs/LOCAL_SETUP.md](docs/LOCAL_SETUP.md) for installing PostgreSQL without administrator
rights, the full port layout, and troubleshooting.

### Running the tests

```bash
./mvnw test
```

55 tests: unit tests for the balance and double-entry rules, unit tests for the Keycloak role
mapping, unit tests for a defensive validation in the sequence-number generator, and a full
end-to-end journey through the real HTTP stack against a real database. No live Keycloak, Redis
or Kafka is required — each request injects a fake authenticated principal directly (see
`CoreBankApiIntegrationTest`), and Redis/Kafka being unreachable degrades to "no caching" and
"events not published" rather than failing anything.

### Against real infrastructure

```bash
./mvnw test -Dtest=CoreBankTestcontainersIT
```

`CoreBankTestcontainersIT` is `CoreBankApiIntegrationTest`'s counterpart: real PostgreSQL,
Keycloak, Redis and Kafka via Testcontainers, driven with REST Assured, instead of a fake JWT
and no broker. It's slow (containers dominate the runtime — budget ~90 seconds with warm
images) and excluded from the default `mvn test`/`mvn verify` run by Surefire's `*Test`-only
naming convention, so it stays out of the everyday loop; CI runs it explicitly as its own step
on every push instead. It exists because four real bugs during Phase 2–4 — a Keycloak access
token missing `sub`, Redis's serializer throwing on a cross-caller cache read, Kafka's producer
blocking a request thread for 60s, and (during this suite's own development) the producer and
consumer silently reverting to `StringSerializer` under test — were only ever visible against
the genuinely running stack.

### Load testing money movement

```bash
docker compose up -d
MSYS_NO_PATHCONV=1 docker run --rm -i --network corebank_default -v "${PWD}/k6:/scripts" \
  -e BASE_URL=http://app:8080 -e KEYCLOAK_URL=http://keycloak:8080 \
  grafana/k6 run /scripts/money-movement.js
```

Ramps up to 20 virtual users driving deposits, withdrawals and transfers against a pool of
pre-funded accounts, authenticating against the real Keycloak realm exactly like the frontend
does. See [k6/money-movement.js](k6/money-movement.js) for the full set of `-e` overrides
(`VUS`, `DURATION`, `ACCOUNT_POOL_SIZE`, ...). Drop `MSYS_NO_PATHCONV=1` outside Git Bash.

The gRPC read path has its own script. Note the mount is the **repo root**, not `k6/`, because
the client loads `corebank.proto` from `src/main/proto`:

```bash
MSYS_NO_PATHCONV=1 docker run --rm -i --network corebank_default -v "${PWD}:/repo" \
  -e BASE_URL=http://app:8080 -e KEYCLOAK_URL=http://keycloak:8080 -e GRPC_ADDR=app:9091 \
  grafana/k6 run /repo/k6/grpc-reads.js
```

Fixtures are seeded over REST so only the read path is measured. Observed p95 is around 15ms
against ~800ms for REST writes, which is the gap the binary surface exists for. See
[k6/grpc-reads.js](k6/grpc-reads.js) for why the server-streaming RPC is covered by
`CoreBankTestcontainersIT` rather than here.

### Static analysis, locally

```bash
docker compose -f compose.yaml -f compose.sonar.yml up -d sonarqube
./mvnw verify sonar:sonar -Dsonar.host.url=http://localhost:9000 -Dsonar.token=<token from the SonarQube UI>
```

Self-hosted SonarQube Community Edition, entirely local — no account needed. It's a separate,
optional overlay rather than part of the default stack: heavy (a bundled Elasticsearch, a
couple of GB, a slow first start) and most projects would use SonarCloud in CI instead, which
this repo's CI workflow supports too if you add a `SONAR_TOKEN` secret pointing at your own
SonarCloud account. See [docs/LOCAL_SETUP.md](docs/LOCAL_SETUP.md) for first-login details.

### Kubernetes, locally — via Terraform

```bash
docker compose build app
cd terraform && terraform init && terraform apply
```

Creates the `kind` cluster, loads the locally built image into it, applies the manifests and
waits for the rollout — everything [k8s/deploy.sh](k8s/deploy.sh) did, but with the cluster
itself (node image, topology, Kubernetes version) as a checked-in description `terraform plan`
can diff against reality rather than as flags someone has to remember. `terraform destroy` tears
the whole cluster down.

The manifests stay a kustomization applied by `kubectl apply -k`, deliberately, rather than being
re-expressed as typed Terraform resources: that would create a second copy of every Deployment
and Service, free to drift from the ones `k8s/` still holds. The trade-off is explicit —
Terraform tracks *that* the manifests are applied, not the state of each object inside them;
`kubectl diff -k k8s/` remains the tool for that. See [terraform/main.tf](terraform/main.tf),
where each of these choices is argued at the resource it affects.

`bash k8s/deploy.sh` still works and is the shorter path if the cluster already exists.

Either way the deployed stack is the same: Postgres, Redis, Kafka, Keycloak and OpenSearch each
as a Deployment + Service, the app wired to them the way `compose.yaml` wires it, with init
containers gating the app's startup on its dependencies (plain Kubernetes has no equivalent of
`depends_on: condition: service_healthy`, so without them the app crash-loops until a dependency
happens to be ready in time). See [k8s/kafka.yaml](k8s/kafka.yaml) for the two non-obvious fixes
a real cluster forced: a single-node Kafka broker registering its own controller through the
`kafka` Service deadlocks (a Service only routes to pods that already pass readiness, and this
pod can't become ready until it registers), and the readiness probe's Kubernetes-default
1-second timeout is too short for a script that boots a fresh JVM per check.

```bash
kubectl port-forward svc/app -n corebank 8080:8080
kubectl port-forward svc/app -n corebank 9091:9091
kubectl port-forward svc/keycloak -n corebank 8081:8080
kubectl port-forward svc/prometheus -n corebank 9090:9090
kubectl port-forward svc/mailpit -n corebank 8025:8025
```

Reach it exactly like the Docker Compose stack — same ports, same demo logins — once these are
running.

**The cluster has Prometheus, with the same alerts.** It used to have none: everything the app and
insights export went unread here, and none of the [alerts](#alerts) existed outside compose.
[k8s/prometheus.yaml](k8s/prometheus.yaml) runs the compose stack's own config, not a copy:
`deploy.sh` and Terraform load `observability/prometheus.yml` and `observability/alerts.yml` into
the `prometheus-config` ConfigMap, the way the Keycloak realm is loaded, because kustomize refuses
files outside `k8s/`. The scrape targets work unchanged, since the Services are named `app` and
`insights` here too. A config change restarts Prometheus, which reads it only at start.
`KubernetesPrometheusTest` checks every scrape target is a Service on that port, the image matches
compose, and both deploy paths load the real files.

**Alerts are emailed here too.** [k8s/alertmanager.yaml](k8s/alertmanager.yaml) runs the same
Alertmanager and Mailpit as compose, from the same files, loaded into the `alertmanager-config`
ConfigMap the same way. Mail goes to Mailpit unless an `alertmanager-email` Secret names a real
server, with the [`ALERT_*` keys](#where-the-email-goes); the manifest's header shows the command.
`AlertmanagerWiringTest` keeps the images, the start script, the variables and both deploy paths
in step with compose.

Two limits: its data is an `emptyDir`, so history goes with the pod (fine for kind; a real cluster
wants a volume), and there is no Grafana or Tempo here, so traces exported by the app still go
nowhere in the cluster.

---

## Trying it from the command line

Since Keycloak owns login, a token comes directly from its token endpoint rather than from the
API. The `corebank-web` client has direct-access-grants enabled for exactly this kind of
scripting (the frontend itself uses Authorization Code + PKCE instead):

```bash
TOKEN=$(curl -s -X POST http://localhost:8081/realms/corebank/protocol/openid-connect/token \
  -d grant_type=password -d client_id=corebank-web \
  -d username=teller1 -d password='Teller#2025' | jq -r .access_token)
```

```bash
curl -s -X POST http://localhost:8080/api/v1/accounts/$ACCOUNT_ID/deposits \
  -H "Authorization: Bearer $TOKEN" \
  -H 'Idempotency-Key: deposit-0001' \
  -H 'Content-Type: application/json' \
  -d '{"amount":2500.00,"currency":"INR","description":"Branch counter deposit"}'
```

Send that second request again with the same key and the same body: you get the original
transaction back and the header `Idempotency-Replayed: true`. The balance does not move.
Send it with the same key but a different body and you get `409 IDEMPOTENCY_KEY_REUSED`.

Demo logins (see [keycloak/corebank-realm.json](keycloak/corebank-realm.json)):

| Username | Password | Role |
| --- | --- | --- |
| `admin` | `ChangeMe#2025!` | ADMIN |
| `teller1` | `Teller#2025` | TELLER |
| `asha` | `Customer#2025` | CUSTOMER |

---

## How it is built

### Double-entry, not a balance column

A balance is not a number the API edits. It is the consequence of a posting.

Every transaction writes at least two `ledger_entry` rows whose debits and credits sum to
zero, and the posting is rejected before it reaches the database if they do not. Accounts
carry a `normal_balance`, which is what makes one direction mean "more" on one account and
"less" on another:

- A **customer account** is a liability — the bank owes the customer — so its normal balance
  is `CREDIT`. Money in credits it.
- The **cash general ledger account** (`GL0000000001`) is an asset, so its normal balance is
  `DEBIT`. Money in debits it.

So a deposit debits cash and credits the customer. A withdrawal does the reverse. A transfer
between two customer accounts never touches cash at all. That single rule is why the arithmetic
stays right without special cases per operation: `Account.applyEntry` applies it to a customer's
running balance, and the ledger sum applies it to the bank's own accounts.

**The bank's own accounts keep no running balance; their ledger is their balance.** Every deposit
and withdrawal posts a leg against the one cash account in its currency, and used to lock that row
and add to it, holding the lock until commit. So every cash posting in a currency, for every
customer, queued on one row. FX transfers did the same to the position accounts, and interest to
the expense account.

Measured with `k6/money-movement.js` at 60 users, both builds back to back on the same machine and
database, with Postgres's waiting sessions sampled twice a second:

| 60 users | Before: p95 / p99 | After: p95 / p99 |
|---|---|---|
| Deposit | 39.4 / 117.8 ms | 18.7 / 30.1 ms |
| Withdrawal | 42.2 / 106.7 ms | 20.7 / 34.7 ms |
| Transfer, which never touched the cash row | 26.5 / 61.0 ms | 21.8 / 33.1 ms |
| Sessions seen waiting on a row lock | 71, 87% of them on the cash row, up to 13 at once | 0 |

Deposits and withdrawals were half again slower than transfers at p95 and twice at p99; now they
match them. The rest of the before-lock-waits were two users picking the same test account.
Now a posting writes nothing to an internal account's row and takes no lock on it; its legs record
no balance after them (`balance_after` is null, and the UI shows a dash). Its balance is the sum of
its entries, read by `AccountService.balanceOf` wherever one is shown: a general-ledger account
read through the API, the FX position report and its close. That sum reads every entry the account
has, so it is for those occasional reads, never on a posting's path. Customer accounts are
unchanged: a running balance, locked and checked on every posting.

Ledger entries are append-only, and reversal is what that buys. Undoing a posting does not
edit it and does not delete it: `POST /api/v1/transactions/{reference}/reversal` writes a new
transaction whose legs mirror the original's -- same accounts, same amounts, opposite
directions -- and marks the original `REVERSED`. Both stay on the statement, so the record
shows the money moving and then moving back, which is what an auditor needs to see.

It also means nothing downstream has to know reversal exists. Search, the spending insights
service, anything summing signed amounts: they all net out correctly, because the correcting
legs are ordinary legs.

Two rules are worth stating outright. A reversal **may** push an account past its overdraft
limit -- that limit exists to stop the bank lending money it never agreed to lend, and a
correction is not new lending; refusing one because the customer has since spent the money
would leave the ledger permanently wrong about a movement that should never have happened.
A reversal is **not** itself reversible: correcting a mistaken reversal means posting the
original movement again, not stacking a second correction on the first.

### Cross-currency transfers

`Money.BASE_CURRENCY` has said since Phase 1 that "multi-currency ledgers arrive with FX in a later
phase". Until now `Account.assertCurrency` refused any posting whose currency did not match the
account, which kept the ledger honest by keeping it monolingual.

**An FX transfer is four legs, not two**, and that is the whole shape of the change. The customer
pays in one currency and is paid in another, so no pair of entries balances: a two-leg posting would
have to claim those amounts are equal, which is a ledger recording that ₹10,000 *is* $119.40 rather
than that it was *exchanged for* it. Instead each currency balances against its own **FX position
account** — the source debited and the INR position credited, the USD position debited and the
destination credited. What the bank actually did, bought one currency and sold another, is then
visible in those two accounts.

**`assertBalanced` now balances per currency**, and it had to. Summed in total, those four legs
balance by pure coincidence — each amount appears once on each side, so *any* two numbers pass. The
old check would have accepted ₹1,000 becoming $1,000,000. Grouping by currency first is the only
sense in which a multi-currency posting can be said to balance; adding rupees to dollars is not
arithmetic.

**The spread stays with the position accounts.** The bank credits itself everything received and
debits itself slightly less than the mid-rate equivalent paid out, so the positions net to the
margin at market — nothing separate books the profit. The mid rate and the spread are stored apart,
because a rate already net of spread cannot be audited against any published source afterwards, and
`GET /api/v1/fx/quote` returns both.

#### Valuing the book

V10 built the position accounts and nothing read them — a bank holding offsetting amounts in four
currencies and never valuing them does not know its own exposure. `GET /api/v1/fx/position` answers
that: each position in its own currency, valued into the reporting currency, plus what the
revaluation account currently carries the book at. The gap between the two is what a close would
recognise.

Positions are valued at the **directly quoted** rate into the reporting currency (`USD/INR`), never
at the inverse of the opposite quote (`1 / INR/USD`). Those disagree in this book by 0.10% to 0.64%,
and the directly quoted one is the rate the bank could actually transact at. They are valued at
**mid**, not at the bank's own spread — marking a book at the price you would charge to close it
reports a profit you have not made.

A close posts the **delta, not the mark**. The revaluation account carries the mark as its balance,
so a run only moves it to where the market now says it should be: running twice in a row is
harmless, and a missed close is caught up by the next one rather than lost. Posting the mark itself
would double the book on every run.

Both legs of a revaluation are in the reporting currency, and that is forced rather than chosen —
the per-currency balance rule means a posting mixing INR with USD cannot balance at all. So the
foreign positions are never touched by a close, which is precisely what makes the gain
**unrealised**: nothing has happened to the dollars, the bank has only restated what holding them
is worth.

Revaluation is an explicit admin action rather than a scheduled job. A close is an operational
decision about a point in time, not something that should happen on a timer.

The Admin page shows the book: each currency's position, marking a short one, its mid rate and its
value in the reporting currency, then the current mark, what the book is carried at, and the gain or
loss a close would recognise. Its **Revalue** button runs the close and links the posting it made,
or says there was nothing to do: a second close in a row posts nothing, which is a normal result,
not an error.

The seeded cross-rates are not mutually consistent, which is tolerable only while the spread covers
it — otherwise a customer could mint money cycling between their own accounts. A test asserts that
every round trip *and* every triangle loses money, so an edited rate that broke that would fail the
build rather than reach production.

Rates are seeded indicative values; a real deployment replaces them from a feed. Quoting does not
reserve — a transfer is converted at whatever is quoted when it is submitted, and records that rate
on the posting at eight decimal places, because a rate is not money and rounding it to the money
scale would make a large conversion irreproducible from its own audit trail.

**Each leg says which currency it is in.** A cross-currency posting has four legs in two
currencies, but neither the REST `Leg` nor the gRPC `TransactionLeg` used to say which. A client
had only the transaction's currency, which is the sender's. The transaction page duly formatted the
dollar account's 119.40 USD credit, and its balance afterwards, as rupees. Both now carry
`currency`; it is additive, and is field 6 in the proto. The page shows each leg in its own
currency, and the conversion as "10,000.00 INR → 119.40 USD at 0.01194".

**The teller sees the quote before sending.** Once the transfer form has a complete destination
account id in another currency, and an amount, it shows what the recipient would receive. That
comes from `GET /fx/quote`, which nothing had ever called. It is an estimate: the rate is fixed when
the transfer posts.

**The money-movement form now sends the account's own currency.** It used to send none, and the
backend defaulted a missing currency to rupees, so every deposit, withdrawal and transfer on a
dollar or euro account was refused with "held in USD, not INR". A probe confirmed it before the
fix.

**An omitted currency now means the account's own.** Fixing the form left the trap in the API for
every other client: scripts, the load test, integrations. Deposits, withdrawals, transfers, holds and
standing orders now read a missing `currency` as the account's currency, and for a transfer or a
standing order that is the paying account's. A currency that is *named* and wrong is still refused
with `CURRENCY_MISMATCH`, because naming rupees for a dollar account is a mistake worth reporting,
not one to quietly correct. Opening an account still defaults to rupees; there is no account yet to
take a currency from.

The currency is looked up as a bare column, never by loading the account. The first version loaded
it, and the concurrency test caught what that does: the row lock taken next hands back the copy
already loaded, so of fifteen simultaneous deposits some failed the version check with a 409 instead
of waiting their turn. No money was lost, since the version column refused the stale write, but the
deposits were turned away.

### Internal accounts exist per currency

Every posting that touches an internal account looks it up by **type and currency** —
`AccountService.internalAccount(type, currency)` — rather than by account number. Cash, interest
expense and the FX positions each exist once per currency the bank deals in.

That rule came from a bug. When the ledger started balancing per currency (FX, V10), cash and
interest expense had only ever existed in rupees, and were reached by number. From then on any
posting pairing a dollar, euro or sterling account with either could not balance: such an account
could take no cash deposit and no withdrawal, and interest on one accrued every day and was never
paid. The per-currency rule refused those postings loudly, which is what it is for — before it, a
dollar deposit would have balanced against rupee cash in silence. V12 adds the missing accounts.

Opening an account in a currency the bank holds no cash account in is refused with
`CURRENCY_NOT_SUPPORTED`. It used to check only the ISO shape, so a JPY account would open and then
be dead for good: nothing could be deposited into it and nothing converted into it.

### What a reversal tells everything else

A reversal has always posted correctly; the balances were never wrong. What used to go stale was
every record that pointed at the reversed posting and was never told about it:

- **A hold whose capture was reversed** stayed `CAPTURED`, still naming the posting that had been
  undone — so it went on claiming the merchant had been paid. It now becomes `CAPTURE_REVERSED`,
  keeping the captured reference (the capture really happened) and adding the reversal that undid
  it. Not `RELEASED`: the customer ends up in the same place, but a release means nothing moved
  and a reversed capture means it moved and came back, and reconciling against the merchant
  depends on knowing which.
- **Search** kept showing the original as a live transaction. The original is now re-published
  carrying status `REVERSED`, under the same reference. The indexer upserts on that key, so the
  existing document is overwritten rather than joined by a second, contradictory hit, and search
  results show a status column.

Both travel from one place. `TransactionService.reverse` publishes the original again for
downstream consumers, and an in-process `TransactionReversedEvent` for records that point at it by
reference — so the transaction side never needs to know holds exist, and the next derived record
does not need an edit there to stay truthful. The hold is updated inside the reversal's own
transaction, so the two change together or not at all.

`TransactionPostedEvent` gains a `status` field — the first change to that event since it was
introduced. It is additive: the insights service reads fields by name and ignores extras, and it
upserts on `(reference, account)` with legs that have not changed, so the re-published original is
a no-op for it. A message from **before** the field existed deserializes with it null and is read
as `POSTED` — nothing sent a status until now, and every earlier message described a transaction at
the moment it was posted. Reading it any other way would let one old message fail an entire
indexing batch.

> **After deploying:** search documents written before this change carry no status, so a
> transaction reversed earlier still reads as `POSTED`. Run the existing replay once —
> `POST /api/v1/admin/outbox/replay/transactions` over the period in question — and each
> transaction is re-published as it now stands.

### What can be reversed

Reversal is for undoing what a customer or teller did — deposits, withdrawals and transfers — and
that is an **allow-list** in `BankTransaction`. It used to be a single block on reversing a
reversal, which left interest and FX revaluation reversible by default simply because nobody had
forbidden them. Both were wrong to reverse: reversing interest destroyed it outright (capitalising
moves it out of `accrued_interest` and into the balance; the reversal took it back out of the
balance and restored nothing), and reversing a revaluation broke the invariant that the
revaluation account's balance is the mark. System postings are corrected by the process that
produced them. As an allow-list, the next posting type anyone adds is non-reversible until somebody
decides otherwise, rather than reversible until somebody notices.

### Interest

Savings balances earn interest, accrued daily and capitalised monthly. It is the feature this
schema's `NUMERIC(19,4)` storage scale was chosen for, and `account.accrued_interest` is the column
that needs it.

**Accrual is not a posting.** Nothing has moved — the bank owes slightly more than yesterday, but no
money has changed hands — so writing a ledger entry every night would put 365 lines a year on a
statement for something the customer cannot yet spend. The amount accumulates on the account and
becomes a single posting when capitalised.

**The two halves round differently, and that is the whole correctness argument.** Accrual keeps four
decimal places: a day's interest on ₹10,000 at 3.5% is ₹0.9589, and on ₹100 it is under a paisa. At
two decimal places the first over-pays by 4% every day and the second rounds to zero forever — a
small balance would earn nothing at all. Capitalisation rounds **down** to two places and carries
the remainder, because paying a rounded-up fraction is the bank inventing money and zeroing the
field is the bank keeping the customer's.

Capitalising is an ordinary balanced posting: the customer is credited and `GL0000000003`, the
interest-expense account, is debited — an expense with a `DEBIT` normal balance, exactly as cash is.
The money comes from somewhere, which is what makes it a posting rather than an invention.

Accrual is idempotent per day. `interest_accrued_through` means a crashed run, a restart, or a
second replica cannot pay the same day twice, which is also why the runner can tick hourly: the
extra ticks pick up accounts opened since the last one, and a once-a-day schedule would let a
badly timed restart cost a day.

**Each tick reaches every account, however many there are.** A tick used to fetch one batch of
200, work through it and stop, leaving the rest to later ticks. That capped accrual at 4,800
accounts a day, and each day began again from the lowest id. Past that, the same accounts were
missed every day and never earned at all. The day's catch-up didn't help, since it only runs on
an account the run reaches. Capitalisation had the same ceiling on the 1st, and worse: an
account whose capitalisation fails keeps its interest, so it stayed in the first batch and took
a place in it on every tick. 200 such accounts would have stopped everyone else being paid.

Now a tick fetches batch after batch until none is left. Each batch starts after the last id of
the one before (keyset paging from an all-zero UUID), so a failing account is passed over
rather than fetched again. Each account is still accrued or paid in its own transaction, so
one failure cannot roll back the others.

**A day with no tick at all is caught up, not lost.** Hourly ticks cover a restart, not a whole
UTC day without one: a deploy left down overnight, a crash loop, a database outage. The run only
asks for today, and an account refuses any day before the last one it was accrued for. So each of
those days used to be interest the customer never got, and the accrued-through date looked up to
date afterwards. A probe accrued the 1st and then the 5th of January and ended with two days'
interest, not five.

Now the first accrual after a gap also accrues every missed day:

- **On the balance that day opened with.** The ledger gives it back: the current balance less
  everything posted since. The API may have stayed up while only the run failed, so today's
  balance is not the right one.
- **Only if the account was active when that day opened.** The status history gives this. It is
  the same rule as a day the run does reach, which accrues at the first tick on what it finds.
  A frozen account is never picked up by the run, so the days it spends frozen are missed days
  too, and this is what keeps them unpaid once it is unfrozen.

A brand-new account is not backdated; it earns from the first day it is accrued for. Status
history only exists since V18. A missed day earlier than an account's first recorded change is
taken to have had the status the account has now. So an account frozen and unfrozen before V18,
whose accrued-through date stopped at the freeze, would be paid for its frozen days on the first
run. Before deploying, `select account_number, interest_accrued_through from account where
account_type = 'SAVINGS' and status = 'ACTIVE' and interest_accrued_through < current_date - 1`
lists every account the first run will catch up.

**A 1st with no tick is paid the next day, not next month.** Capitalisation used to run on the
1st and only on the 1st, so a 1st without a single tick meant every account missed that month's
payment. Nothing was lost: the interest stayed accrued. But nothing was paid until the next 1st,
which then paid both months together, and the late month compounded a month late. Now every
tick runs the payout, and `account.interest_capitalised_on` (V22) records the day each account
was last paid. An account is due when it has a whole paisa to pay, has not been paid since this
month's 1st, and has been open since before the 1st, so an account opened mid-month still waits
for the next 1st. A staff pay-out records the day as well, so it counts as that month's payment.

The payout pays whatever is accrued when it runs. A catch-up on the 3rd therefore also pays the
1st to the 3rd. An on-time payout already includes the 1st, so this only pays a missed month's
first few days early. Splitting accrued interest by month would take much more machinery than
those few days are worth. One more edge: an account with less than a paisa accrued on the 1st is
paid on the day it reaches one, rather than waiting for the next 1st.

V22 back-fills the new column from each account's latest interest posting, as a UTC date.
Without that, every account would read as never paid, and all of them would be paid again,
early, on deploy day.

Because capitalised interest joins the balance, the product **compounds** — a year of daily accrual
on ₹10,000 pays about ₹355.67 rather than the ₹350.00 of simple interest. The test bounds it from
both sides using arithmetic rather than the implementation: strictly more than simple interest, and
strictly less than continuous compounding at the same nominal rate (₹356.20), which no compounding
frequency can exceed.

### Velocity limits

Two ceilings, per account: one on a single posting, one on a UTC calendar day's total debits.
Both are configured in rupees, and a debit on an account in another currency is converted at the
mid rate before it is compared — a dollar account used to get roughly 83 times a rupee account's
allowance, because the limits were written as bare numbers when every account was in rupees. They
apply to withdrawals and outgoing transfers — not to deposits or incoming transfers, since money
arriving is not what a velocity control is about, and applying it there would refuse a customer
their own salary.

`TRANSACTION_LIMIT_EXCEEDED` and `DAILY_LIMIT_EXCEEDED` are separate codes, and separate from
`INSUFFICIENT_FUNDS`. "You do not have the money" and "you have the money but not today" are
opposite problems, and a customer told the first when the second is true goes and checks a balance
that was never wrong. The daily refusal states the remaining allowance, because that is the only
number in it the caller can act on.

**The day's total is summed from the ledger, not kept in a counter** — the opposite choice from
`account.held_amount`, and for a specific reason. A counter would need decrementing whenever a
withdrawal was reversed, and a bug there costs a customer allowance for a posting the bank itself
undid. Two predicates in one query handle it instead: `status = POSTED` drops a withdrawal that was
later reversed, and `type <> REVERSAL` drops the correcting legs, so that reversing a mistaken
*deposit* — which debits the customer — is not counted as the customer spending. The existing
`idx_entry_account_posted` index serves the read, inside a transaction that already holds the
account's row lock.

**That lock is what makes the ceiling hold under concurrency.** For a long time it was true only of
holds: withdrawals and transfers summed the day's debits *before* taking the lock, so requests that
arrived together all counted the same total, all passed, and then queued on the lock and all posted.
Three simultaneous withdrawals of 90,000 against a daily 200,000 all went through, which
`CoreBankTestcontainersIT.simultaneousDebitsDoNotOutrunTheDailyLimit` showed before the fix. Now
every debit checks the limit while holding the account's lock, so each one waits for the one before
it to commit and counts it. A request over the limit now waits its turn for the lock before it is
refused. It is refused either way, and that is the order holds always used.

**Holds are checked at authorisation, not at capture.** Capturing a hold is exempt: the whole value
of a hold is that the reserved money cannot be taken away in between, and a guarantee a later limit
can revoke is not a guarantee. That exemption would be a way round the ceiling if placing a hold
went unchecked, so the check moves there, counting today's outstanding holds alongside today's
settled debits. One case is left open deliberately — a hold placed on one day and captured on the
next consumes the capture day's allowance without having been checked against it. The alternatives
are refusing captures or reserving allowance across days, and both are worse.

### Authorisation holds

`availableBalance` used to be `balance + overdraft`, which a bank can only quote honestly if
nothing is ever pending. A card authorised at hotel check-in reserved nothing, so the same money
could be spent again before the hotel captured it — and the posting finally refused would be the
one the bank had already guaranteed.

A hold is **not a ledger entry**. Nothing has happened to the bank's position — the customer still
owns the money and the bank still owes it — so posting one would record a movement that never
occurred. It reserves the amount against `availableBalance` instead, and only a capture becomes a
transaction. Holds compound, so a second authorisation sees the first one's money as already gone.

The reserved total is denormalised onto `account.held_amount` rather than summed from the hold
table on every read. Every path that moves money already row-locks the account, so keeping the
running total there is atomic for free; summing instead would put a second query in the hot
posting path. `AccountHoldRepository.sumOutstandingFor` exists purely so a test can prove the
denormalised figure never drifted from the holds behind it.

**Capture frees the reservation before it posts**, and the order is the point. A capture for the
held amount or less is then guaranteed to succeed, because the money it needs is exactly the money
reserved for it — nothing that happened in between can make it fail. A capture for *more* (a tip
added after the pre-authorisation) finds only the excess competing with the ordinary available
balance, and since the whole thing is one transaction, a refusal rolls the release back and leaves
the hold intact.

Expiry is checked against the clock, not against a status column. The sweep that marks holds
`EXPIRED` runs on an interval, so there is always a window where a hold is over but still `ACTIVE`
in the database; a capture arriving then is refused on the clock rather than honoured because a
background job happened not to have run. The sweep only gives the customer their available balance
back, which is why it can afford to be slow.

**Each sweep reaches every expired hold.** It used to take the first 50 and stop, which capped
expiry at 50 holds every five minutes, about 14,400 a day. Past that, expired holds piled up and
kept customers' money reserved, and 50 holds that failed every time would have stopped the sweep
for good, since the first page never changed. Now a sweep fetches batch after batch, each starting
after the last id of the one before, the same way the interest run does.

**The account page lists the holds behind its "On hold" figure.** For a long time it showed only the
total: a customer could see that 4,600 was reserved, but not that it was a 4,500 hotel
authorisation expiring on Friday. Anyone who can see the account sees each hold's description,
amount, expiry and status. Staff also see who placed and settled it, and can capture an
outstanding hold (in full, or for a typed partial amount; the backend's rules apply either way) or
release it. Holds are not placed from the screen, since they normally come from a card network or
merchant.

### KYC after opening

KYC used to be checked once, when an account was opened, and never again. An admin could reject a
customer after a failed re-check or a sanctions hit, and every account they already held kept
working: withdrawals, transfers, holds and standing orders alike. A throwaway test confirmed it
before anything changed.

Now **money cannot leave** the accounts of a customer who is not `VERIFIED`, whether they were
rejected or sent back to `PENDING` for a re-review. Every path money leaves by is covered:
withdrawals (which includes capturing a hold), the paying side of a transfer (which includes a
standing order's occurrences), placing a hold, and setting up or resuming a standing order. All
of them refuse with `CUSTOMER_NOT_VERIFIED`. The rule lives in one place, `Account.assertCanSendMoney`.

- **Payments in still arrive:** deposits, incoming transfers, interest. This is a policy choice.
  The customer is restricted rather than cut off, and nobody paying them has a payment bounce for
  a reason that is none of their business.
- **Reversals are exempt**, as they are from velocity limits. A correction the bank owes must never
  be refused, even when it takes money back out.
- **It is read live**, not recorded on each account, so verifying the customer again lifts it at
  once. There is no list of accounts to unfreeze, and no state that can drift from the customer's.
- **A hold placed before the restriction cannot be captured during it.** A capture is a
  withdrawal. This is the same policy a freeze has, and both are pinned in tests so that changing
  either is a deliberate act.
- **An existing standing order fails** like any other refused debit, and the payer is notified. The
  reason shown is the generic "could not be processed", because the instruction is visible to the
  payee as well and the payer's KYC status is not theirs to learn.

**Every KYC decision is kept** in `kyc_decision`, with the status it moved from and to, who made
it and why. Before this, a decision overwrote the customer's status and left no other trace. A
customer asking why their money was blocked, or an auditor asking who rejected them, got no
answer.

- **Who decided comes from the caller's token**: its `sub` claim and username. The request body
  has no field for it, so there is nothing to claim to be someone else. A non-human decider, such
  as the dev-data seeder, is named `system:<process>`.
- **A reason is required for anything but VERIFIED**, because that is the decision that stops
  money leaving the customer's accounts. Whitespace doesn't count. `ck_kyc_decision_reason` backs
  the rule up in the schema.
- **It is append-only.** The history row is written in the same transaction as the status change.
  The entity is immutable, and the repository extends Spring Data's bare `Repository`, so no delete
  or update method exists. A test fails if one is ever declared, or if the repository moves to
  `CrudRepository`.
- **History starts when this table does.** Earlier decisions were never recorded and cannot be
  reconstructed, and the customer page says so where the history would be.

The customer page's KYC control used to appear only while a customer was PENDING, so a verified
customer could never be sent back for review or rejected from the UI. It is now a decision form
available to admins in every state, with the history underneath it for all staff.

### Linking a sign-in identity

Linking a Keycloak identity to a customer decides which login can read their accounts. A link
could be **silently replaced**: a second link overwrote the first, so the customer's record
pointed at a different login, which could then read their balances, statements and
notifications. Meanwhile the customer's own login stopped resolving (`/me` said "not set up
yet"), and nothing recorded who had done it. A throwaway probe confirmed this before anything
changed. The frontend only offered linking to an unlinked customer, but the API never enforced
that.

- **Linking is now once only** (`CUSTOMER_ALREADY_LINKED`, 409). Any member of staff can make
  the first link.
- **Replacing a link is a separate, admin-only `PUT` with a required reason**, for a genuine case
  such as a customer whose Keycloak account had to be recreated. A relink still cannot take a login
  that belongs to another customer, and one to the identity already linked is refused.
- **Every link and relink is kept** in `identity_link` (V19): the login linked, the one it
  replaced, who did it (from `Actors`), the reason and the time. It is append-only like the other
  histories, and `ck_identity_link_reason` backs up the reason rule. Staff can read it on the
  customer page, where an admin also gets the relink form.

### Freezing and closing: who and why

Every freeze, unfreeze and closure is kept in `account_status_change` (V18), with the status
before and after, who made the change, the reason and the time. None of it used to be recorded.
The account row was overwritten in place: a closure kept `closed_at`, and a freeze kept nothing,
not even when it happened. A freeze stops all money movement, in as well as out, and usually
follows a fraud report or a legal order, so "who froze this, and on what grounds" needs an answer.

- **Who made the change comes from `Actors.current()`**, the same mechanism that attributes
  postings, so a freeze is attributed exactly as a deposit is.
- **Freezing and closing need a reason** (`STATUS_REASON_REQUIRED`); unfreezing doesn't.
  `ck_status_change_reason` backs this up in the schema. The three endpoints take an optional
  `{"reason": …}` body. This is a breaking change for any client that froze or closed without one.
- **A change to the status the account already has is refused** (`STATUS_UNCHANGED`) rather than
  recorded. A history full of non-events hides the changes that mattered.
- **A refused change records nothing.** The history row is written in the same transaction as the
  change, so a refusal (a closure turned away for its balance, say) rolls the row back with
  everything else. It is that atomicity, not the order of the code, that guarantees it: a
  deliberate break that wrote the row *before* the checks left the test green, because the
  rollback removed it anyway.
- **Append-only by construction, as the KYC history is**, and **staff only**: the reason for a
  freeze is not the account holder's to read. History starts here.

The account page's freeze and close buttons became an `AccountStatusCard`: a reason field,
required for freeze and close, with the history underneath. Close is now offered only to admins.
Before, tellers saw the button too, though the endpoint is admin-only and refused them with a 403.

### Closing an account

Closing used to check only for a zero balance, which is not enough. Two things could still be
attached to an account at zero, and closing under either broke a promise someone else relied on:

- **An active hold.** A current account can sit at zero inside its overdraft while carrying an
  authorisation. It closed anyway, and the merchant's capture was then refused because the
  account was closed. That is exactly what the hold existed to prevent.
- **A standing instruction, on either side.** The runner keeps firing at an account whatever its
  status, so every occurrence was refused and, since notifications, announced to the payer as a
  failure until the instruction suspended. When the closed account is the payee, that payer is
  another customer.

Closure now refuses with `CLOSURE_BLOCKED` and lists everything outstanding at once ("still has 1
outstanding hold and 2 standing instructions"). Staff then clear it all in one pass, rather than
finding each item through a separate refusal. It **refuses rather than cancelling**: quietly
stopping another customer's instruction is worse than asking staff to deal with it on purpose.

Each feature that owns such an obligation reports it through an `AccountClosureCheck`, so the
account package does not depend on every package that depends on it. The checks run with the
account's row locked. Placing a hold already takes that lock, and creating or resuming a standing
instruction now does too, locking both accounts in the order transfers use. Without that,
setting up an instruction could see the account still open, slip in after closure's check, and
leave a live instruction on a closed account. A test holds the lock to prove that creation waits
and is then refused.

**Interest not yet paid out is the third.** A savings account emptied to zero still carried what it
had accrued since the first of the month, and closed with it. The next monthly run then credited
that interest into the closed account. The ledger applies a credit to any account, and nothing
can withdraw from a closed one, so the customer's last interest was stranded there and the closed
account was left with a balance. Now:

- Closure is refused while at least a paisa is payable ("still has 19.17 INR of interest not yet
  paid out"). A fraction of a paisa cannot be paid in real money, so it does not block.
- `POST /accounts/{id}/interest/pay-out` pays it now rather than on the first. It needs no
  idempotency key: what it pays comes off the accrued figure in the same transaction, so a retry
  finds nothing left and gets `NO_INTEREST_PAYABLE`. On the account page, the status card offers
  it to tellers and admins as "Pay out ₹19.17" whenever at least a paisa is payable and the
  account is not closed. Without that, an admin closing a savings account from the browser met a
  refusal they had no way to act on.
- What is attached is reported before what is in the account. Paying interest out adds to the
  balance, so the order that works is: pay out, empty, close. Reporting the balance first sent
  staff round twice.
- The monthly run skips closed accounts, and paying into one is refused with `ACCOUNT_CLOSED`.
  Frozen accounts are still paid, because money in still lands on a frozen account.

This does not repair accounts it already happened to. Before deploying, find them with
`select account_number, balance from account where status = 'CLOSED' and balance <> 0`. Accounts
closed with interest still accrued and not yet paid can be found with `... and accrued_interest >=
0.01`. Each needs a decision about how to pay the customer.

### Suspending and closing a customer

`customer.status` has allowed `SUSPENDED` and `CLOSED` since the first migration, and the
application acted on them: no new accounts, no money leaving, no KYC decision on a closed customer.
But the only code that ever wrote the column set it to `ACTIVE`, at creation, so none of those guards
had fired on a real customer. A customer who left stayed active for good, with nothing to stop staff
opening them a new account. The only way to stop one was to freeze each account in turn, which a new
account escaped, or to record a KYC rejection nobody had made.

**Suspending** (admin, with a reason) puts those guards to work. It follows the rule a lapsed KYC
already has, and is read live from the customer, so reinstating lifts it at once with nothing on each
account to undo:

- Money cannot leave: withdrawals, the paying side of a transfer, placing a hold, setting up or
  resuming a standing order. All refuse with `CUSTOMER_NOT_ACTIVE`, a separate code from
  `CUSTOMER_NOT_VERIFIED`, because telling staff a suspended customer "is not KYC-verified" would
  send them to the wrong card to lift it. No new accounts either.
- **Payments in still arrive**: deposits, incoming transfers, interest.
- **Reversals are exempt.** A correction the bank owes must never be refused.
- **A hold placed earlier cannot be captured during a suspension.** A capture is a withdrawal, and
  this is the policy a freeze and a lapsed KYC already have. The hold stays outstanding, to capture
  after reinstatement or to release.
- **An existing standing order fails** like any other refused debit. The reason it records is the
  generic one, since the payee can see the instruction and a suspension is not theirs to learn of.

**Closing** (admin, with a reason) is final, and can be done from active or suspended. It is refused
with `CLOSURE_BLOCKED` while any account is open, naming every one, frozen accounts included, so
staff clear them in one pass. The record stays, since the ledger and these histories point at it.
After closing, status changes and KYC decisions are refused with `CUSTOMER_CLOSED`, and the customer
page stops offering them.

The check and the account's creation cannot race: closing a customer and opening an account both
take the customer's row lock. Without that, opening could read the customer as still active, slip in
after closure's check, and leave a closed customer holding an open account. It also closes the same
race on the per-customer account limit. The account package reports what stands in the way through
`CustomerClosureCheck`, since it depends on the customer package and not the other way round.

**Every change is kept** in `customer_status_change`: from and to, who, why and when. It is
append-only in the way the other histories are, and any staff member can read it, but not the customer:
the reason can be a fraud report or a legal order. A change to the status the customer already has
is refused with `STATUS_UNCHANGED` rather than recorded.

### Scheduled transfers

A standing instruction is the only thing here that moves money with no request behind it, and
almost every design decision follows from that.

`ScheduledTransferRunner` polls for mandates that have come due and advances **one occurrence per
mandate per tick**. After an outage a daily instruction is several occurrences behind; it catches
up over successive ticks rather than posting the backlog in one burst, so each payment stays a
separate, individually idempotent unit.

Every due date is measured from the mandate's start date rather than from the previous one. Adding
a month to the last run would let an instruction drift: starting 31 January it would clamp to 28
February, then take 28 March as the next base, and quietly move a customer's rent three days
earlier for good. Anchored to the start it clamps only in the short months and returns to the 31st
in the long ones.

**The idempotency key is derived, not random** — `sched:<mandate id>:<due date>` — and that single
fact is what makes the runner safe. Posting the money and recording on the mandate that it was
posted are two separate transactions. Crash in between and the occurrence is simply due again next
tick: the transfer replays from the stored response instead of paying twice, and the bookkeeping
completes. The `SKIP LOCKED` row claim stops two replicas doing redundant work; it is not what stops
a double payment.

**A crash in the middle of the transfer itself is not a missed payment.** That replay used to hold
only for a crash *after* the transfer's idempotency key was completed. A crash during the transfer
left the key's claim stuck `IN_PROGRESS`, the next tick was answered `409 REQUEST_IN_PROGRESS`, and
the runner took that for a refused payment: it skipped the occurrence, counted it towards
suspension, and told the payer it had not gone out. Now a key that is still in progress, or a claim
this tick lost to a retry, leaves the occurrence due for the next tick with nothing recorded, and a
claim abandoned for a minute is taken over (see [Idempotency](#idempotency)).

A refused occurrence — nearly always insufficient funds — is **skipped rather than retried in
place**, because the poll interval would otherwise hammer a short account all day. Three
consecutive refusals suspend the mandate: enough to survive an ordinary run of bad luck, few
enough that an instruction nobody can honour ends up in front of a human instead of retrying
forever. A mandate that runs out of occurrences after a failure is `SUSPENDED`, not `COMPLETED` —
`COMPLETED` means the money moved.

**The payer is told about every refusal** — see Notifications. Only the payer: why a payment did
not arrive is the payer's business, not the payee's.

**Staff can resume a suspended mandate** (`POST /scheduled-transfers/{id}/resume`) once the cause
is fixed. It picks up from its next occurrence on the original timetable. Recreating it instead
would restart the timetable from whatever day that happened to be, so rent anchored to the 31st
would move to the 5th. Three rules, each with a test that fails without it:

- Occurrences missed while it was stopped are **not paid retroactively**. The customer was told
  about each one at the time, and taking several payments the moment they top up the account
  would take money they meant for one. This is the same reason a mandate cannot start in the past.
- The occurrence that failed is **never retried**, even when the mandate is resumed on the same
  day. The final failure does not advance the timetable, so without this rule the first date on or
  after today could be the one just refused.
- Both accounts are **re-checked** as for a new mandate. Whatever stopped it may have been an
  account being frozen or closed.

A one-off, or a mandate past its end date, has nothing left to run, so resuming it is refused.
A suspended mandate can also be **cancelled**. Because it could be resumed, cancelling is how it is
retired for good, and an account it names cannot close until that happens.

**One broken mandate cannot stall the rest.** Anything that threw out of the loop for one mandate
(claiming its row, or recording the outcome) used to abort the whole tick, and the mandate stayed
due. So it sat at the front of every later batch, and no standing order behind it ever ran. Each
mandate is now isolated: such a failure is logged and counted
(`corebank.scheduled.transfers{outcome="error"}`), and the batch carries on.

**Each tick reaches every due mandate, however many there are.** A tick used to fetch the first
50 and stop, which capped standing orders at 50 a minute, about 72,000 a day: on a busy 1st,
anything past that paid a day or more late. And because the first page was always the same, 50
mandates that failed every time would have stopped the runner for good. Now a tick fetches batch
after batch until none is left, each starting after the last id of the one before. Paging is by
id, not due date, because a mandate several occurrences behind is still due after it posts:
paging by date would meet it again further on and post its next occurrence in the same tick. By
id, each mandate is met once a tick, and one occurrence per mandate per tick still holds.

**Why a payment failed is shown in words safe for either side.** The refusal's own message is
written for debugging. Insufficient funds reads "Account 100100000001 has 212.40 available but
750.00 was requested". The mandate is listed on the payee's account too, and `lastError` used to
carry that message verbatim, so a payee could read the payer's full account number and available
balance. The stable error code is now stored beside the message (V15), and every response shows a
reason derived from it: "There was not enough money in the account (750.00 INR was due)." The
original message stays in the database and the log, where it belongs.

### Who made a posting

Every posting records who made it, in `initiated_by_subject` and `initiated_by_name` (V17). Nothing
used to. Which teller took a cash deposit or paid out a withdrawal is what a till is reconciled
against, and the first question when cash is disputed. A reversal kept its reason but not the
admin who unwound the money.

- **Set in one place**, the single posting path every deposit, withdrawal, transfer, reversal,
  capture and system posting takes. No path can post without saying who.
- **A person is identified by their token:** its `sub` claim and username. The actor is read from
  the request's security context, not passed down through every posting method. Threading an
  actor parameter through would touch every caller and could be filled in wrongly just as easily.
- **Jobs name themselves** with `Actors.runAs`: the standing-order runner, the interest runner and
  the dev seeder are recorded as `system:<job>`. A job's identity takes precedence over any token
  on the thread, because nobody signed in made a standing order's payment.
- **A posting with nobody behind it is refused**, not recorded as unknown. In production every
  posting comes from an authenticated request or a declared job, so anything else is a bug, and
  an attribution that can quietly say "unknown" is not one anybody can rely on.
- **Tests attribute to a named test actor** through a fallback that only tests set, via a
  `TestExecutionListener`. A default token in the security context was tried first, but it leaked
  into MockMvc and made requests sent without a token authenticated; a test of anonymous access
  caught it. A test fails if production code ever sets the fallback.
- **Postings from before V17 show as not recorded.** They cannot be attributed after the fact.

The transaction page shows it as "Posted by", and a job reads as one ("System:
interest-runner"). Customers never see it: the transaction endpoint is staff-only, and the
statement lines a customer reads do not carry it.

### Who placed a hold, and who set up a standing order

A hold reserves a customer's money and a standing order moves it every month, but neither recorded
who did it (V20 adds both). A capture's posting has said who since V17; placing the hold,
releasing it, or its lapsing, did not. A standing order's payments are attributed to the runner,
which is true and says nothing about who authorised them, and cancelling or resuming one left no
trace.

- **Holds** record `placedBy` and `settledBy`, both from `Actors`. A hold is placed once and
  settled once, so two columns on its row cover its whole life. A hold nobody captured or released
  in time is `system:hold-expiry`, because the sweep now names itself. Both are on every hold in the
  API. The frontend does not list holds, so for now this is API-only.
- **Standing orders** record `createdBy` on the row, since every listing shows it. What happens
  afterwards goes in an append-only `scheduled_transfer_event` history. Cancellations and
  resumptions record whoever did them, with an optional reason: these are usually routine, on the
  customer's own request, so the reason is not compulsory as it is for a freeze. A suspension is
  attributed to `system:scheduled-transfer-runner`, with the customer-safe failure reason. The
  account page shows "Set up by" on each instruction, and staff can open its history.

That covers every staff action and every job that changes money or access: postings, KYC
decisions, freezes and closures, identity links, holds and standing orders.

### Idempotency

`Idempotency-Key` is required on deposits, withdrawals and transfers.

The first request inserts a claim row in its **own committed transaction**. A unique
constraint on `(scope, key)` is what actually serialises concurrent duplicates — the second
insert loses and reads the winner's outcome rather than posting again. On success the
response is stored and replayed verbatim; on failure the claim is released, so a genuine
retry after an insufficient-funds error still works.

Reusing a key with a different body returns `409` rather than quietly doing something the
caller did not ask for.

**A key is honoured for 10 days.** A retry with a key whose request completed more than 10 days
ago is treated as a new request and posts again (`COREBANK_RETENTION_IDEMPOTENCY_AFTER`; see
[Retention](#retention)). Clients should not reuse keys, and should not retry a request older than
that expecting a replay.

**A request that never finishes does not lock its key for good.** The operation and the claim's
completion used to be separate transactions: the posting committed, then a second transaction
marked the claim done. A crash or a database blip between them, or before the claim could be
released after a failure, left it `IN_PROGRESS` with nothing to expire it, and every retry with
that key answered `409 REQUEST_IN_PROGRESS` for good, even when the money had moved. Now:

- **The operation and its completion commit together.** The posting, its outbox event and the
  completed claim are one transaction, so a claim still `IN_PROGRESS` has changed nothing.
- **An abandoned claim is taken over.** One still `IN_PROGRESS` a minute after it was made, far
  longer than any request, is handed to the next identical request, which then does the work.
- **Only one of them can ever commit.** Each claim carries a token, and completion succeeds only
  while the token is the caller's. If the original request was only slow, its completion finds the
  token gone and its whole operation rolls back with `409 IDEMPOTENCY_CLAIM_LOST`; retrying with
  the same key returns the outcome. Two retries racing to take over one claim cannot both win.
- **Claims from before this have no token and are never taken over.** They were made when
  completion was separate, so an `IN_PROGRESS` one may have posted. Any still stuck can be found,
  with whether a posting carries the same key, by:

  ```sql
  SELECT r.scope, r.idempotency_key, r.created_at, t.reference
    FROM idempotency_record r
    LEFT JOIN bank_transaction t ON t.idempotency_key = r.idempotency_key
   WHERE r.status = 'IN_PROGRESS' AND r.claim_token IS NULL;
  ```

  A row with a reference posted; one without did not, and deleting it frees the key. Holds keep
  no key on a posting, so a `hold:` or `hold-capture:` row needs checking against the account's
  holds instead.

`corebank.idempotency.claims.taken.over` counts takeovers. Any at all mean requests are dying
mid-flight, which is worth finding out why.

### The ledger check

`account.balance` and `account.held_amount` are running totals, kept up to date beside the ledger
entries and holds they summarise. The only automatic check used to be `assertBalanced`, on one
transaction as it posts. Nothing ever compared the totals with what they summarise, so a bug, a
hand-written `UPDATE` or a bad migration would have shown the wrong number on every screen with
no error anywhere. Closed accounts holding stranded interest went unreported for exactly this reason.

`LedgerCheckService` holds the books to five rules:

| Check | Rule |
| --- | --- |
| `LEDGER_BALANCED` | Debits equal credits across the whole ledger, in each currency |
| `BALANCE_MATCHES_LEDGER` | Every customer account's balance equals the sum of its ledger entries. Internal accounts keep no running total to check: their balance *is* the sum |
| `HELD_MATCHES_HOLDS` | Every account's held amount equals its active holds |
| `CLOSED_ACCOUNTS_EMPTY` | A closed account holds no money, no holds and no payable interest |
| `CLOSED_CUSTOMERS_HAVE_NO_OPEN_ACCOUNTS` | A closed customer holds no open account |

It **reports and repairs nothing**: deciding which of two disagreeing figures is the true one is a
person's job. Each check lists up to 50 problems with the figures that disagree, and says if there
are more.

It runs every night (`COREBANK_LEDGER_CHECK_CRON`, 02:30 UTC by default), logging each problem at
`ERROR` and publishing `corebank_ledger_discrepancies` by check, which sits at zero from startup so
an alert can see the first problem. The **CoreBank Overview** dashboard has a panel for it. An
admin can run the same check at any moment from the Admin page, or with
`GET /api/v1/admin/ledger-check`. It only runs when asked, since these are totals over whole tables.

**Each check is one SQL statement, and that is what stops it crying wolf under load.** A posting
updates the balance and writes its entries in one transaction, and a single statement reads one
snapshot, so it sees both or neither. No locks are taken and none are needed. It is plain SQL rather
than the entities on purpose, so that it reads what is really in the tables.

The first run on an existing database may find something, such as accounts closed before closure
checked for unpaid interest. That is the check working, and it replaces the hand-run queries in
[Closing an account](#closing-an-account).

### Retention

Two tables grew by a row per request and never shrank. A nightly job (03:15 UTC,
`COREBANK_RETENTION_CRON`) now deletes what nothing will read again, in batches of 1,000 so the
first run against years of rows never holds a long lock:

| Table | Deleted | Never deleted |
|---|---|---|
| `outbox_event` | Published more than 7 days ago. Nothing reads a published row: the relay and the backlog monitor look only at unpublished ones, and the admin replay rebuilds events from the ledger | An unpublished event, however old: it has not reached Kafka yet |
| `idempotency_record` | A request completed more than 10 days ago, which is the window a key is honoured for. An abandoned claim with a token, which by the rule claims complete by changed nothing | A stuck claim from before claim tokens: it may have posted, so it is a person's to check (see [Idempotency](#idempotency)) |

`corebank.retention.deleted`, by `table`, counts what goes. A night it cannot run is counted under
`corebank.background.failures{task="retention"}`, which fires the background-task alert; the
next night deletes everything it would have.

**One edge to know.** A standing order recovers from a crash between posting and recording the
payment by replaying its stored key on the next tick, which is minutes later. If the application
were down for more than 10 days at exactly that moment, the key would be gone and that occurrence
would post again. Raising the window removes the edge at the cost of a larger table.

### Concurrency

Money movement loads its accounts with `SELECT … FOR UPDATE`, so two postings against the
same account serialise at the database rather than racing on a stale in-memory balance.
Transfers take both row locks in a fixed order, so a simultaneous transfer in the opposite
direction waits instead of deadlocking. Every mutable entity also carries a `@Version`
column, so a concurrent overwrite fails loudly as `409 CONCURRENT_MODIFICATION`.

### Money

`BigDecimal` throughout, stored as `NUMERIC(19,4)` and presented at a scale of 2. The extra
storage scale is headroom for interest and fee calculations in a later phase. Binary floating
point never touches an amount.

### Errors

Every failure — validation, business rule, authorisation, or unexpected — comes back as an
RFC 7807 problem document with the same shape and a stable `code`:

```json
{
  "type": "https://corebank.example/problems/insufficient-funds",
  "title": "Unprocessable Entity",
  "status": 422,
  "detail": "Account 100100000003 has 3800.00 available but 99999.00 was requested",
  "code": "INSUFFICIENT_FUNDS",
  "timestamp": "2025-04-17T10:15:30Z"
}
```

Rejections from the security filter chain never reach a controller, so they are formatted the
same way by a dedicated handler rather than falling back to a differently shaped body.

### Security

Keycloak is the identity provider. It issues the tokens; the application only validates them
and maps `realm_access.roles` onto Spring Security's `ROLE_` authorities (Keycloak nests realm
roles under that claim, so the framework's built-in flat-claim converter doesn't understand it
— see `SecurityConfig.RealmRoleConverter`). There is no local login endpoint: a client obtains a
token directly from Keycloak and presents it as a bearer token.

| Role | May |
| --- | --- |
| `CUSTOMER` | Read their own accounts and statements |
| `TELLER` | Onboard customers, open accounts, move money, link a customer's sign-in identity (once) |
| `ADMIN` | Everything, plus KYC decisions, closing accounts and replacing a linked identity |

A CUSTOMER token's ownership is resolved by looking up `customer.keycloak_subject` against the
token's `sub` claim — the one claim Keycloak always issues and never lets drift out of sync with
an application-managed attribute — rather than by trusting a customer id embedded in the token
itself. Staff link a Keycloak identity to a customer via `PATCH /customers/{id}/identity`, once;
replacing it is an admin `PUT` with a reason (see Linking a sign-in identity). A customer resolves
their own record via `GET /customers/me`.

The `issuer-uri` and `jwk-set-uri` resource-server properties are both set deliberately: with
only `issuer-uri`, Spring performs an eager discovery-document fetch at application startup,
which would fail if Keycloak isn't up yet. With both set, Spring validates the `iss` claim as a
plain string comparison and fetches signing keys lazily — so the application starts fine even
before Keycloak does.

### Caching

Redis sits in front of `GET /accounts/{id}` with a 30-second TTL. Every posting, hold and status
change that touches an account evicts its cache entry when its transaction commits, so the TTL is
a safety net for a missed eviction, not the primary freshness mechanism — an eviction bug would
show up as staleness for at most 30 seconds, not indefinitely.

**When it commits, not before.** This said "after commit" for a long time while the eviction in
fact ran inside the transaction, before the commit. A read in that gap (a second tab, a gRPC
poller) missed the cache, read the old, still-committed balance or status, and cached it, and
nothing evicted it again once the change committed: the old balance showed for up to 30 seconds
after a deposit. `AccountService.evictCache` now registers the eviction to run when the
transaction commits, and every posting, hold and status change goes through it. Two details
matter, and each was found by a test:

- **`evictIfPresent`, not `evict`.** Spring Data Redis 4 sends a plain `evict` on an asynchronous
  writer and returns at once, so an eviction made at commit could still be on its way while the
  next read found the old entry: the race test failed 2 runs in 5. `evictIfPresent` deletes
  before it returns.
- **Not the cache manager's `transactionAware()`.** It defers evictions the same way, but runs
  them outside `CacheConfig`'s error handler, so with Redis down every posting committed its money
  and then threw to the caller: 188 tests in the Redis-less suite failed exactly that way. A
  failed eviction is logged and nothing more, like every other cache failure here.

`CoreBankTestcontainersIT` reproduces the race on real Redis, for a deposit and for a freeze. One
case no cache-aside scheme closes: a read that fetched the old row just before the commit and only
writes it to the cache after the commit's eviction. The 30-second TTL is what bounds that one.

Redis is a read-through accelerator, never a source of truth: every cached value also lives in
PostgreSQL. `CacheConfig` implements `CachingConfigurer` and installs an error handler that logs
and swallows cache failures instead of the framework's default of rethrowing them — a Redis
outage degrades to "no caching," never to a 500.

### Events

Every posted transaction ends up on the `corebank.transactions.posted` Kafka topic; a customer
create or KYC/identity change ends up on `corebank.customers.changed`. The consumers are customer
notifications, the OpenSearch indexers and the Python insights service — see Notifications, Search
and Spending insights below.

Getting an event onto Kafka is a two-step, transactional-outbox handoff, not a direct send.
`TransactionEventPublisher`/`CustomerEventPublisher` listen for the domain event with a plain
`@EventListener` — not `@TransactionalEventListener(AFTER_COMMIT)` — so `OutboxEventWriter` writes
an `outbox_event` row in the **same** database transaction as the ledger or customer change it
describes: both commit together, or an exception rolls both back together. `OutboxRelay`, a
`@Scheduled` poller (`corebank.outbox.relay-interval`, default 2s), is the only thing that ever
actually talks to Kafka: it claims a batch of unpublished rows with `SELECT ... FOR UPDATE SKIP
LOCKED`, sends each one, and leaves a failed send's row unpublished for the next tick to retry.

**A tick drains the queue, not one batch of it.** The relay used to claim one batch of 50 a tick
and then wait out the 2 seconds: a ceiling of 25 events a second, whatever was waiting. The
money-movement load test posts more than that at its default 20 users, so the outbox fell further
behind for as long as it ran, and a search rebuild of 67,487 events took 45 minutes. Now a tick
claims batch after batch while they come back full, each in its own transaction so no row is locked
longer than before, and writes each batch's results in one round trip rather than 50. It stops at a
short batch, at any failed send (in an outage the next claim would be the same rows), or after
`corebank.outbox.drain-limit` (10s). `OutboxRelayIT` measures it on real Postgres and Kafka with
5,000 waiting events: 43 a second before (one batch a tick at the test's 1s tick), 515 to 657 a
second from draining alone, and 925 to 1,241 with each batch's updates sent together, so 4 to 5
seconds for the lot.

What this replaced was fire-and-forget straight to Kafka from an `AFTER_COMMIT` listener:
correct as far as never publishing a rolled-back posting, but if the broker happened to be
unreachable at the exact moment of that single send attempt, the event was gone permanently —
silently leaving a hole in the OpenSearch index and the spending-insights projection with no way
to detect or repair it. The outbox row is a durable, retriable record of "this still needs
sending," so a broker outage now delays delivery instead of losing the event: nothing is
acknowledged to Kafka before it is safely on disk in the same transaction as the change itself.

The frontend's **Admin** page (admins only, `/admin`) runs both replays without a hand-built API
call. Pick a window in local time, or a preset (last 24 hours, last 30 days, everything), and it
reports how many events were re-sent. "Everything" runs from the epoch to a minute past now,
since the window's end is exclusive; that is the replay #39 and #51 call for.

Two ADMIN-only endpoints repair a gap after the fact — a window predating the outbox, or one this
application's own monitoring missed for some other reason — by re-deriving the event from the
ledger/customer tables and writing it through the exact same outbox path a live request uses:
`POST /api/v1/admin/outbox/replay/transactions?since=&until=` and
`.../replay/customers?since=&until=` (see API below). Both are safe to run more than once over
the same window, since every downstream consumer already upserts by the event's key rather than
appending.

**A replay waits for live events.** A replay, or search rebuilding a lost index, used to join the
same queue as live postings, and the relay sends oldest first. A rebuild after OpenSearch lost its
data on 2026-12-10 re-sent 67,487 transactions, and every posting made after it began waited about
45 minutes behind them before search, insights or notifications heard of it. Replayed rows are now
marked (`outbox_event.replay`, V27) and the relay takes them only when no live event is waiting, so
a replay drains as fast as before but never in front of today's postings.

That order needs one guard. Every event carries the whole state of its key, so a replay sent after
a newer live event for the same key would put older state back: a replay of a transaction taken
before its reversal, arriving after the live `REVERSED` event. The relay therefore drops a replay
when its topic and key already have a newer live event, sent or not, and marks it done with
`last_error` saying so. This also closes a race the old order had, where a long replay committed
after a live change it had read too early.

### Notifications

A customer is told when money moves on one of their accounts: "500.00 INR credited to account
XXXX0001". `NotificationConsumer` reads `corebank.transactions.posted` and writes one row per
customer account a posting touched; the bank's own GL legs are nobody's to be told about. The
customer reads theirs at `GET /api/v1/customers/me/notifications`, and staff read any customer's —
the first thing to check when someone says they were never told about a payment. Both pages in the
frontend show the list.

**Each one is written once.** Kafka delivers at least once and the outbox relay retries a send it
is unsure of, so the same message can arrive twice. The table carries a unique key on
`(transaction reference, account, status)`, and the consumer checks it before writing, so a
redelivery is a quiet no-op. Without the check, it would be a constraint violation: the listener
fails, retries, logs an error and skips the record. That is a false alarm on every redelivery. Messages are keyed by reference, so every copy of one lands on the same
partition and is handled by the same thread, never two at once.

**A database outage delays notifications rather than losing them.** The listener used to have
Spring Kafka's default error handling: ten attempts with no pause, then skip. Any posting made
while the database was briefly unreachable, a restart or a full connection pool, was never
announced, and nothing counted it. Now a failure that is the database being unavailable (Spring's
transient and resource-failure exceptions, no connection, no transaction) is retried after a
pause of a second, doubling to a minute, for as long as it takes, and the notifications go out
when it is back. Retrying is safe for the reason above: a redelivery is recognised. Anything else,
a bug, will fail the same way every time and would hold up every notification behind it, so it
is skipped at once, logged with `Could not write the notifications for`, and counted under
`corebank.background.failures{task="notifications"}`, which fires an alert.

**A malformed message is skipped, not stuck on.** Every consumer reads through an
`ErrorHandlingDeserializer`. Before, one message that was not valid JSON for its topic stopped
every consumer of that topic for good: the Kafka client threw while polling, before any listener
or error handler saw a record, and the container polled the same offset again in a tight loop,
logging about 367,000 errors a minute per partition, with notifications and search for
everything behind it waiting. Now each consumer skips it, logs `Skipped a malformed message` or
`Skipped N malformed`, and counts it under `corebank.background.failures{task="malformed-events"}`,
once per consumer that reads the topic.

**A reversal is announced once.** Reversing a posting publishes three events: the original, the
correcting `REVERSAL` posting, and the original again carrying `REVERSED`. Announcing all three
would tell the customer "500.00 INR debited" and "your credit was reversed" about one correction.
The `REVERSAL` posting is skipped, and the re-published original becomes "A credit of 500.00 INR to
account XXXX0001 was reversed". Its status is part of the unique key, so it sits beside the original
notification rather than colliding with it.

**Each side of an FX transfer hears its own currency.** The transaction's currency is the
sender's, so a dollar account told it received rupees would be told nonsense. Each notification
takes its account's currency and its own leg's amount.

Account numbers are masked to the last four digits. The message is rendered once, when the row is
written, and stored. It is the record of what the customer was told, so it cannot later be
re-derived into something different.

The consumer took over the `corebank-app` consumer group from the demo listener it replaced, which
only logged what it read. A fresh group starts from the earliest offset (`auto-offset-reset:
earliest`), and would have replayed the topic's whole retention as a burst of alerts about old
postings. Keeping the group means it resumes where the logger stopped.

**Missed standing-order payments are notifications too.** A refused scheduled transfer posts
nothing, so a feature built only on postings never heard of it. The payer was not told their rent
had not gone out, nor that the instruction had stopped after three refusals. The schedule side now
writes the notification itself, in the same transaction that records the failure. There is no
Kafka hop: the failure is a local fact with no event to consume, and writing both together means
the notification exists exactly when the recorded failure does. It sits inside the runner's guard
that lets an occurrence be recorded only once, so a second replica or a crash re-run announces
nothing twice. `uk_notification_schedule_once` backs that up. The message gives the amount, the
masked account, the due date, the reason, and what happens next: the next date, or that it has
stopped and how to restart it.

A notification now has a `kind`. A posting's reference, status and direction are present only on
a `TRANSACTION`, and the schedule and due date only on the other two. `ck_notification_shape`
enforces that, since relaxing V14's `NOT NULL`s would otherwise have allowed a transaction
notification with no transaction.

**Interest and FX revaluation now reach Kafka.** Building this showed they never had. Both saved
their posting straight to the repository instead of through `TransactionService`, so neither
published an event. Interest never reached search, the insights service or a notification. The
cache for the interest expense account was never evicted. Neither showed in the posting metrics.
Both now go through the same path as every other posting. Earlier ones can be backfilled into
search and insights with the existing replay endpoint, and that does not notify — see below.

**A replay announces nothing.** The admin replay and search rebuilding a lost index both re-publish
history through this same topic — the rebuild from the beginning of time. Treated as live, a wiped
OpenSearch volume would alert every customer about every posting they had ever made. Replayed
events carry `replayed: true` and the consumer skips them. Like `status`, the field is additive: a
message from before it existed has no value, which reads as live, and every such message was.

### Search

`GET /api/v1/search/transactions` and `GET /api/v1/search/customers` are bank-wide and
cross-account — the gap the Postgres-backed statement endpoint (scoped to one account) and
customer list (unfiltered) deliberately don't cover. Each is a Kafka consumer indexing into
OpenSearch, not a query against the ledger: `TransactionSearchIndexer` and
`CustomerSearchIndexer` consume the same two topics Events already publishes, in their own
consumer group so they never interfere with the app's other listeners on those topics.

OpenSearch is a downstream read projection, the same status Kafka and Redis already have here —
never the source of truth for anything, and nothing else in the system depends on it being
reachable. Building the client never itself talks to OpenSearch (lazy, like `KafkaTemplate`), so
an outage at startup doesn't fail the application; and a failed search request — a transport
failure or a server-side error such as querying an index that doesn't exist yet — comes back as a
clean `503 SEARCH_UNAVAILABLE` instead of an unhandled `500`.

**Search catches up after an OpenSearch outage.** A failed index attempt used to be logged and
dropped. Every posting and customer change made while OpenSearch was down stayed missing from
search until someone ran a replay, and nothing said it was missing. Now the indexers retry what can
succeed later and drop only what never can:

- **Retried:** OpenSearch unreachable, timing out, or answering 429 or 5xx, for the whole call or
  for any one document. The listener hands the same batch back after a pause of a second,
  doubling to at most a minute, and never gives up. Spring Kafka's default would have tried ten
  times without pausing and skipped the batch, which at the 5-second socket timeout gives up on
  anything over about 50 seconds. Indexing a document twice is harmless, because each is keyed by
  transaction reference or customer id.
- **Dropped:** a document OpenSearch rejects as bad, any other 4xx. Retrying it would hold up
  everything behind it for good. It is logged, and counted under
  `corebank.background.failures{task="search-indexing"}`, which fires an alert.

While OpenSearch is down, the indexers' Kafka partitions wait at the failed batch. When it answers
again, search catches up from Kafka with nothing lost, unless the outage outlasts Kafka's
retention: then a replay from the Admin page fills the gap. `CoreBankSearchFallingBehind` fires
when indexing has kept failing for five minutes.

**Losing OpenSearch's data doesn't lose search permanently.** `SearchIndexInitializer` backfills
an index the instant it creates one, re-deriving every customer and transaction from the ledger
through the same outbox path the admin replay endpoints use (see Events above) — so "the index
did not exist yet" is treated as exactly what it is: a fresh start that needs its history rebuilt,
not a routine restart that should leave existing data alone. Without this, a wiped OpenSearch
volume, a fresh environment, or an index dropped by hand would leave search silently and
permanently empty for every record that predates the loss, since nothing else in the application
ever re-sends an event for something that already exists.

**A restart is not a loss.** OpenSearch keeps its index on the `opensearch-data` volume in compose
and on an `opensearch-data` claim in the cluster. Until there was one, every recreate or pod
restart came back empty and set off a full rebuild: on 2026-12-10, 67,487 transactions re-sent and
about 45 minutes of search missing history. In the cluster the Deployment stops the old pod before
starting the new one (`Recreate`), since OpenSearch locks its data directory, and `fsGroup: 1000`
lets the image's user write to a fresh disk. `OpenSearchStorageTest` keeps both in place. To start
search from scratch on purpose, remove that one volume (`docker compose rm -sf opensearch`, then
`docker volume rm corebank_opensearch-data`), or delete the claim, and the rebuild above takes it
from there. Not `docker compose down -v`: that removes `postgres-data`, the ledger itself, as well.

### Spending insights

A separate Python service ([insights/](insights/)) — the only part of the system not written in
Java. It consumes the same `corebank.transactions.posted` topic in its own consumer group,
categorises each posting's description with a scikit-learn model, and stores one row per ledger
leg in its own database. `GET /api/v1/insights/customers/{id}/summary` then aggregates that into
spending by category.

**It never writes to CoreBank.** The single call in that direction resolves which account numbers
a customer holds, and it forwards the caller's own bearer token, so CoreBank applies exactly the
authorization it always would — a CUSTOMER token that does not own the customer gets CoreBank's
own 403 and never reaches the aggregate. That lookup exists because the published event carries
`accountNumber` but no customer id; widening CoreBank's event to suit a downstream consumer would
have inverted the dependency this phase is built to respect.

Only outgoing legs count as spending, and general-ledger legs are dropped — every deposit has a
`GL…` contra leg, and counting it would both double-count the transaction and attribute the
bank's own cash movements to a customer.

Its dependencies are **pinned in a lock file**, which is the one place this service differs in
kind from the rest of the repo. The Java side gets reproducible builds from the Spring Boot BOM
and the frontend from `package-lock.json`; `insights/` had neither, just floors like
`mlflow>=2.20`, so every image build resolved afresh against whatever PyPI was serving. It had
already drifted a full major version (mlflow 3.x against pins written for 2.x) with no change to
any file in the repo. Now `requirements.txt` declares bounded ranges and
`requirements.lock` pins all 100 packages, transitive ones included; the Dockerfile and CI both
install from the lock. Regenerate it with the command in that file's header — inside
`python:3.13-slim`, so the pins match the platform the service actually runs on. CI re-resolves
the declared ranges with the lock as a constraint set, so a lock that drifts outside its own
declared bounds fails the build instead of going unnoticed.

The categoriser is trained on a **synthetic, hand-written seed set**
([insights/app/model.py](insights/app/model.py)), because CoreBank has no real merchant feed. It
is a genuine TF-IDF + logistic-regression pipeline tracked in MLflow, not a lookup table, but its
confidence scores are low in absolute terms — with nine classes and a seed set this small, treat
them as a ranking signal rather than a calibrated probability. Training happens on first start if
no model exists, so a fresh `docker compose up` needs no separate step.

**Spending is totalled per currency, never across currencies.** A customer can hold accounts in
several currencies, and the summary used to sum every account's spending by category and label
the result INR. So 5,000 rupees and 100 dollars came out as "5,100.00 INR". It now groups by
category *and* currency and returns one total per currency (`totals`) in place of the old
`currency` and `total_spent`. The frontend card shows a total for each currency, and a breakdown
whose bars are shares of that currency's own total.

**Each leg is stored in its own currency.** The consumer used to stamp every leg with the
transaction's currency, which is the sender's, so an INR→USD transfer stored the dollar account's
credit as rupees. `TransactionPostedEvent.Leg` now carries `currency` (additive, like `status`).
The consumer uses it, falling back to the transaction's currency for older messages, all of which
were single-currency. To correct rows written before this, replay the affected period
(`POST /api/v1/admin/outbox/replay/transactions`): the store upserts on (reference, account), so
each row's currency is rewritten in place.

**One malformed message no longer stops it for good.** The consumer used to parse JSON in
aiokafka's `value_deserializer`, which raised out of the client's own iterator, outside any
`try`. The consuming task ended quietly, and since its offset never moved past the bad message,
every restart ended the same way: insights stopped storing anything while `/health` said UP. Now
the bytes are parsed where a failure can be caught, and a malformed message is logged
(`Skipped a malformed message`) and skipped.

**A database outage is waited out, not lost.** Every failure to store an event used to be logged
and skipped, and with auto-commit on, that row was gone, so summaries quietly under-counted. Now
the database being unavailable (a lost or refused connection, a server shutting down or starting
up, too many connections, a socket error or timeout) is retried after a pause of a second,
doubling to a minute, for as long as it takes. Anything else, such as an event missing a field,
fails the same way every time and is logged and skipped. Offsets are committed by hand after
each message is dealt with, so a crash while waiting hands the message to the next start
instead of losing it. Storing twice is harmless: the store upserts on (reference, account).

**It reads what CoreBank publishes.** CoreBank's producer compresses with zstd, and insights'
Kafka client could not decompress it without an optional library, so every real event stopped the
consumer. `aiokafka[zstd]` installs it, and `test_consumer_kafka.py` publishes with whatever codec
`KafkaProducerConfig` names.

**Kafka evicting it is no longer the end of it.** A broker that stalls for longer than the
consumer's 10-second session (an overloaded machine is enough) evicts it once it wakes, and the
commit after the event in hand is refused with `CommitFailedError`. That ended the consumer, as it
did on a starved Docker VM on 2026-12-10. Now it is logged (`Kafka refused the commit`) and the
consumer carries on: it rejoins, and the uncommitted event is handed over again and upserted again.
`test_consumer_kafka.py` reproduces it by pausing the broker mid-event.

**`/health` says whether it is consuming.** It reports `consumer_running`, and answers 503 with
status DOWN once the consumer has stopped for any reason, so the Kubernetes liveness probe, which
reads it, restarts the pod.

**Prometheus watches it too.** Insights serves `/metrics`, unauthenticated like CoreBank's
`/actuator/prometheus`, and Prometheus scrapes it as job `insights`. Before, nothing here was
scraped, so a stopped consumer, an unreachable database or skipped events showed only in the log.
Three alerts, in [Alerts](#alerts), watch:

- `insights_events_total`, by `outcome`: `stored`, or skipped as `malformed` or as unusable
  (`skipped`).
- `insights_store_retries_total`: attempts to store an event that failed because the database was
  unavailable, and will be retried.
- `insights_consumer_running`: 1 while the Kafka consumer is consuming, 0 once it has stopped.

All exist from start-up at zero, for the same reason as CoreBank's own. `test_alert_rules.py`
checks every `insights_*` metric a rule names is one this service exports, and that Prometheus is
configured to scrape it.

### gRPC

A second, **read-only** surface on port `9091`, defined by
[src/main/proto/corebank.proto](src/main/proto/corebank.proto): fetch an account, list a
customer's accounts, fetch a transaction, and stream a statement. Money movement stays on REST
on purpose — it needs the `Idempotency-Key` contract and the RFC 7807 error bodies the HTTP API
already defines, and a second implementation of the one thing in this system that must never
post twice would be a liability, not a feature.

Both surfaces are views of one service layer. The gRPC services call the same `AccountService`
and `TransactionService` beans the controllers do, so caching, ledger rules and ownership checks
live in one place; `GrpcSecurityConfig` authenticates with Spring's own gRPC JWT support, handed
the very `JwtAuthenticationConverter` bean `SecurityConfig` builds for the HTTP filter chain, so
a token cannot grant different authorities depending on which port it arrives on. That sharing
is load-bearing rather than tidy: the framework's default converter ignores Keycloak's nested
`realm_access.roles`, so a staff token would authenticate and then arrive with no roles at all.

`StreamStatement` is server-streaming rather than paged — a statement is unbounded in principle,
and a caller can start work on the first lines before the last are read. Amounts cross the wire
as strings, never doubles: proto3 has no decimal type, and a double would reintroduce exactly the
binary floating-point error the ledger is built to avoid. `GrpcExceptionInterceptor` maps the
application's own `ApiException` hierarchy onto gRPC statuses and puts the same stable `code` the
JSON API returns into `corebank-code` trailing metadata, so a gRPC client branches on the same
tokens an HTTP client does.

Phase 3's observability covers this surface too, without extra wiring: `/actuator/prometheus`
carries `grpc_server_*` timers and counters labelled by `rpc_service`, `rpc_method` and
`grpc_status_code`, and each call produces its own Tempo trace named for the RPC (for example
`corebank.v1.AccountQueryService/GetAccount`) — both confirmed against the running stack rather
than assumed from the starter's documentation.

### Observability

Every request is traced end to end with OpenTelemetry (via Micrometer Tracing's OTel bridge,
Spring Boot's native integration rather than a javaagent) and exported over OTLP to Tempo, which
Grafana queries directly — open a trace from Grafana's Explore view and it shows the full path
through Spring MVC, the ledger write, and the Kafka publish, one span per hop.

Metrics are pulled, not pushed: Prometheus scrapes `/actuator/prometheus` every 5 seconds. Two
custom counters sit alongside the usual JVM/HTTP/HikariCP metrics —
`corebank.transactions.posted` (by type and currency) and `corebank.idempotency.replayed` (by
scope) — because "how many deposits happened" and "how often are clients retrying" are the two
numbers a banking platform's own dashboard should answer first, not just infrastructure health.
The **CoreBank Overview** Grafana dashboard is provisioned automatically; no manual setup. Its p95
latency panel reads the request timer's buckets, 5 ms to 30 s, set in `application.yml`; it can only
answer to the nearest bucket. `DashboardMetricsTest` scrapes the running application and fails if
any panel asks for a metric or label it does not export.

`/actuator/prometheus` is deliberately public (no bearer token) alongside `/actuator/health`
and `/actuator/info` — Prometheus has no Keycloak token to present, and none of the three expose
customer or account data.

#### Alerts

Prometheus evaluates eight rules from [`observability/alerts.yml`](observability/alerts.yml),
shows them on its Alerts page, <http://localhost:9090/alerts>, and sends what fires to
Alertmanager, which **emails it** ([`observability/alertmanager.yml`](observability/alertmanager.yml)).
Locally the mail lands in Mailpit, <http://localhost:8025>, and goes no further.

- One email per alert, with every label that is firing in it: a night of failing tasks is one mail
  naming the tasks.
- The subject says `[CoreBank critical]` or `[CoreBank warning]`, by the rule's severity.
- A second email says when it has cleared.
- While it lasts, a critical alert is mailed again every hour, a warning every four hours.

**Consumer lag is measured from the broker.** Since the outbox drains in seconds, a burst or a rebuild
waits in Kafka for its consumers rather than in the outbox, where `CoreBankOutboxStuck` sees it.
`kafka-exporter` (compose and the cluster) reports each consumer group's committed offset and how
far behind the end of the topic it is, and Prometheus scrapes it as job `kafka`. A consumer that is
down or wedged reports nothing about itself, but the broker still has its last offset, so the
backlog shows either way. The rules watch the application's groups only (`corebank-*`), since an
ad-hoc `kafka-console-consumer` leaves offsets behind too. `ConsumerLagIT` runs the exporter against
the project's Kafka and checks it publishes what the rules read; `ConsumerLagWiringTest` checks the
rules cover every group the code and insights use.

| Alert | Severity | Fires when | What to do |
|---|---|---|---|
| `CoreBankDown` | critical | Prometheus has not reached the app for a minute | Check the app is running and reachable |
| `CoreBankLedgerDoesNotAddUp` | critical | The last [ledger check](#the-ledger-check) found anything | Admin → Ledger check lists the accounts. Decide which figure is right; the check repairs nothing |
| `CoreBankOutboxStuck` | warning | The oldest live event not yet sent to Kafka has waited over five minutes. A replay draining does not count | Check Kafka. The log says why with `Could not relay outbox event`. Nothing is lost; events go once Kafka is back |
| `CoreBankSearchFallingBehind` | warning | Indexing into OpenSearch has kept failing for five minutes | Check OpenSearch. The log says why with `Could not index`. Nothing is lost; [search catches up](#search) once OpenSearch answers |
| `CoreBankBackgroundTaskFailing` | warning | A background task failed in the last two hours, labelled by `task` | Find the task's line in the log, below |
| `CoreBankInsightsNotConsuming` | warning | [Spending insights](#spending-insights) has been unreachable, or its consumer stopped, for two minutes | Kubernetes restarts it on its own, since `/health` answers 503. The log says why with `The insights consumer has stopped` |
| `CoreBankInsightsStoreFailing` | warning | Insights has kept failing to reach its database for five minutes | Check its Postgres. Nothing is lost; it catches up once the database answers |
| `CoreBankInsightsSkippingEvents` | warning | Insights skipped a `malformed` or `skipped` event in the last two hours, labelled by `outcome` | The log names it. Fix the cause, then replay the period from the Admin page |
| `CoreBankConsumerStuck` | warning | One of the application's consumer groups has events waiting and has committed no offset for five minutes, labelled by `consumergroup` and `topic` | `corebank-app` is notifications, `corebank-search-indexer` is search, `corebank-insights` is spending insights. Check that consumer's log and whether it is running. Nothing is lost; it carries on from its last offset |
| `CoreBankConsumerFallingBehind` | warning | A group's backlog is over 1,000, bigger than fifteen minutes before, and has been for twenty minutes: reading, but slower than events arrive. A replay or rebuild draining never fires it | Check the consumer's log, CPU and database connections |
| `CoreBankConsumerLagUnwatched` | warning | Prometheus has not reached `kafka-exporter` for five minutes, so the two above cannot fire | Check the `kafka-exporter` container |

| `task` | Log line to look for |
|---|---|
| `interest-accrual` | `Could not accrue interest on account` |
| `interest-capitalisation` | `Could not capitalise interest on account` |
| `hold-expiry` | `Could not expire hold` |
| `standing-orders` | `Scheduled transfer ... could not be processed`. A standing order refused for want of funds is not a failure here: the customer is told, and it shows as `corebank.scheduled.transfers{outcome="failed"}` |
| `ledger-check` | `Ledger check could not run`. Until it runs again, the ledger alert shows the last check's verdict |
| `retention` | `Retention could not run`. Nothing is lost; the next night deletes what this one would have |
| `search-indexing` | `Could not index ... and will not retry it`: a document OpenSearch rejected as bad, which is missing from search. Fix the cause, then replay from the Admin page |
| `notifications` | `Could not write the notifications for`: a posting nobody was told about. A database outage is retried, not counted; this is anything else |
| `malformed-events` | `Skipped a malformed message` or `Skipped N malformed`: a message on a topic that could not be read, skipped by each consumer of that topic. Find what wrote it |

The metrics behind them:

- `corebank.background.failures`, by `task`. Each runner already caught a failure so one bad row
  could not stop its batch, but that left the failure as a log line and nothing else.
- `corebank.outbox.oldest.waiting.age` (seconds) and `corebank.outbox.waiting` (events), by `kind`
  (`live` or `replay`), measured every 30 seconds (`corebank.outbox.backlog-check-interval`) rather
  than on every scrape. The live age is what the alert watches: a busy outbox holds many events,
  but a healthy one never holds an old one. A replay's rows describe the past and are old from the
  moment they are written, so counted together, the alert fired for every rebuild of search; the
  `replay` series shows a rebuild's progress instead.
- `corebank.ledger.discrepancies`, by `check`, from [the ledger check](#the-ledger-check).
- `corebank.search.index.retries`, by `kind` (`transaction` or `customer`): index attempts that
  failed and will be tried again.
- Insights' own three, from its `/metrics`: see [Spending insights](#spending-insights).

Every one of these is registered at zero when the application starts. A counter created on its
first increment is born at 1, and `increase()` needs a sample from before the change, so the
first failure would never fire the alert.

Two limits to know:

- **A restart clears the ledger alert** until the next check, because the gauge starts at zero.
  The nightly run puts it back, or run the check from the Admin page after a restart.
- **The background alert clears two hours after the last failure**, whether or not anyone
  looked. Two hours rather than one so that interest, which runs about hourly, keeps it firing
  for as long as it keeps failing.

The rules are tested. [`observability/alerts.test.yml`](observability/alerts.test.yml) proves
each one fires when it should and stays quiet when it should not, using `promtool` from the same
Prometheus image compose runs:

```bash
docker run --rm -v "$PWD/observability:/etc/prometheus:ro" -w /etc/prometheus --entrypoint promtool prom/prometheus:v3.14.0 test rules alerts.test.yml
```

`promtool` takes a metric's name on trust, and Micrometer adds units and suffixes on the way out,
so `AlertRulesTest` checks every metric a rule names is one the application really exports.

#### Where the email goes

Alertmanager reads no environment variables itself, so
[`alertmanager-start.sh`](observability/alertmanager-start.sh) fills them into the config as it
starts. Put them in `.env`, which Git ignores, and `docker compose up -d alertmanager`:

| Variable | Default | |
|---|---|---|
| `ALERT_EMAIL_TO` | `oncall@corebank.local` | Who gets it. Commas for several |
| `ALERT_EMAIL_FROM` | `corebank-alerts@corebank.local` | |
| `ALERT_SMTP_HOST` | `mailpit:1025` | The mail server, as `host:port` |
| `ALERT_SMTP_USERNAME` | none | Leave unset if the server needs no login |
| `ALERT_SMTP_PASSWORD` | none | Written to a file of its own, never into the config |
| `ALERT_SMTP_REQUIRE_TLS` | `true`, or `false` for Mailpit | Alertmanager only uses TLS when told it must, so a real server without this would get the password in the clear |

The script refuses to start on a value that would break the config, such as a quote in an address
or a host without a port, rather than start without mail. Addresses are plain `name@domain`; the
`Name <address>` form is not accepted.

The config is tested too. [`test-alertmanager.sh`](observability/test-alertmanager.sh) runs in the
Alertmanager image, in CI's Alert rules job: the config loads for Mailpit and for a real server, the
script refuses bad values, and every rule reaches the receiver its severity names, so a new rule
with a severity no route knows fails the build instead of landing with the warnings.

```bash
docker run --rm -v "$PWD/observability:/etc/alertmanager:ro" --entrypoint sh prom/alertmanager:v0.35.1 /etc/alertmanager/test-alertmanager.sh
```

`AlertDeliveryIT` sends alerts through the real config and start script to a Mailpit that asks for
a login, and reads what arrives: the recipients, the subject, the resolved mail.

Three limits:

- **A resolved email while `CoreBankDown` fires means the evidence went away, not the problem.**
  With the app down there is nothing to scrape, so its other alerts clear, the ledger alert
  included. Check again once the app is back.
- **Nothing mails you if Prometheus or Alertmanager stops.** No rule can report its own evaluator
  being down. Alertmanager's page and Prometheus's Alerts page are where to look.
- **Alertmanager forgets on restart** what it has sent and any silences, kept in a container
  directory, so an alert still firing may be mailed again.

### CI and security scanning

Every push and pull request against `main` runs three GitHub Actions workflows: backend build
and test (with JaCoCo coverage), frontend build and typecheck, and a Docker image build scanned
with Trivy. An **Alert rules** job loads Prometheus's config and runs the
[alert rule tests](#alerts) with `promtool`. A separate CodeQL workflow analyses both the Java backend and the TypeScript
frontend, plus a weekly scheduled run so newly published advisories get caught against code that
hasn't changed. Trivy reports every CRITICAL/HIGH finding, and fails the build on a critical one
that has a fix. The rest are only reported: much of what it finds is in base-image OS packages
with no fix released, and a gate on those would block merges over CVEs nobody here can fix.

The images do not contain the frontend's packages, so the frontend job runs `npm audit`, which lists
every known vulnerability in them and fails on a critical one.

Dependabot (`.github/dependabot.yml`) opens a grouped pull request a week each for Maven, npm and
GitHub Actions updates. It does not cover the Python service, whose versions are in a generated
`requirements.lock`, nor compose's images, which the k8s manifests have to match; update those by
hand.

SonarQube analysis (bugs, code smells, coverage, security hotspots) runs locally against a
self-hosted instance — see [Running it](#static-analysis-locally) above — and optionally in CI
against SonarCloud if a `SONAR_TOKEN` secret is configured; the CI step is skipped, not failed,
when that secret is absent, so this workflow stays green on a fork with no SonarCloud account.

---

## API

| Method | Path | Role | Purpose |
| --- | --- | --- | --- |
| `POST` | `/api/v1/customers` | TELLER, ADMIN | Onboard a customer |
| `GET` | `/api/v1/customers` | TELLER, ADMIN | List customers |
| `GET` | `/api/v1/customers/{id}` | TELLER, ADMIN | Fetch one customer |
| `GET` | `/api/v1/customers/me` | CUSTOMER | Resolve the caller's own customer record |
| `PATCH` | `/api/v1/customers/{id}/kyc` | ADMIN | Record a KYC decision: `kycStatus`, and a `reason` for anything but VERIFIED |
| `GET` | `/api/v1/customers/{id}/kyc-decisions` | TELLER, ADMIN | Every KYC decision, who made it and why, newest first |
| `POST` | `/api/v1/customers/{id}/suspend` | ADMIN | Stop money leaving and new accounts; payments in still arrive. Needs a `reason` |
| `POST` | `/api/v1/customers/{id}/reinstate` | ADMIN | Lift a suspension; `reason` optional |
| `POST` | `/api/v1/customers/{id}/close` | ADMIN | Close a customer: no open accounts, and a `reason`. Final |
| `GET` | `/api/v1/customers/{id}/status-changes` | TELLER, ADMIN | Every suspension, reinstatement and closure, who made it and why, newest first |
| `GET` | `/api/v1/customers/me/notifications` | CUSTOMER | What the caller has been told, newest first |
| `GET` | `/api/v1/customers/{id}/notifications` | TELLER, ADMIN | What a customer has been told, newest first |
| `PATCH` | `/api/v1/customers/{id}/identity` | TELLER, ADMIN | Link a Keycloak identity to this customer; once only |
| `PUT` | `/api/v1/customers/{id}/identity` | ADMIN | Replace the linked identity: `keycloakSubject` and a `reason` |
| `GET` | `/api/v1/customers/{id}/identity-links` | TELLER, ADMIN | Every identity linked, what it replaced, who and why |
| `POST` | `/api/v1/accounts` | TELLER, ADMIN | Open an account |
| `GET` | `/api/v1/accounts/{id}` | owner, staff | Fetch one account (cached) |
| `GET` | `/api/v1/accounts/{id}/balance` | owner, staff | Current and available balance |
| `GET` | `/api/v1/customers/{id}/accounts` | owner, staff | Accounts a customer holds |
| `POST` | `/api/v1/accounts/{id}/freeze` | TELLER, ADMIN | Freeze an account; needs a `reason` |
| `POST` | `/api/v1/accounts/{id}/unfreeze` | TELLER, ADMIN | Return it to service; `reason` optional |
| `POST` | `/api/v1/accounts/{id}/interest/pay-out` | TELLER, ADMIN | Pay accrued interest out now rather than on the first of the month; whole paise only |
| `POST` | `/api/v1/accounts/{id}/close` | ADMIN | Close an account: zero balance, no active holds, no live or suspended standing instructions, no interest left to pay out, and a `reason` |
| `GET` | `/api/v1/accounts/{id}/status-changes` | TELLER, ADMIN | Every freeze, unfreeze and closure, who made it and why, newest first |
| `POST` | `/api/v1/accounts/{id}/deposits` | TELLER, ADMIN | Deposit — needs `Idempotency-Key` |
| `POST` | `/api/v1/accounts/{id}/withdrawals` | TELLER, ADMIN | Withdraw — needs `Idempotency-Key` |
| `POST` | `/api/v1/transfers` | TELLER, ADMIN | Transfer — needs `Idempotency-Key` |
| `POST` | `/api/v1/accounts/{id}/holds` | TELLER, ADMIN | Place an authorisation hold — needs `Idempotency-Key` |
| `POST` | `/api/v1/holds/{reference}/capture` | TELLER, ADMIN | Turn it into a posting — needs `Idempotency-Key` |
| `POST` | `/api/v1/holds/{reference}/release` | TELLER, ADMIN | Give up the reservation |
| `GET` | `/api/v1/holds/{reference}` | TELLER, ADMIN | One hold and what became of it |
| `GET` | `/api/v1/accounts/{id}/holds` | owner, staff | Holds against one account, newest first |
| `POST` | `/api/v1/scheduled-transfers` | TELLER, ADMIN | Set up a standing instruction |
| `GET` | `/api/v1/scheduled-transfers/{id}` | TELLER, ADMIN | One instruction, and how it has fared |
| `GET` | `/api/v1/accounts/{id}/scheduled-transfers` | owner, staff | Instructions against one account, both directions |
| `POST` | `/api/v1/scheduled-transfers/{id}/cancel` | TELLER, ADMIN | Stop one; `reason` optional |
| `GET` | `/api/v1/scheduled-transfers/{id}/events` | TELLER, ADMIN | What happened to it since it was set up: cancelled, resumed, suspended, by whom |
| `POST` | `/api/v1/scheduled-transfers/{id}/resume` | TELLER, ADMIN | Restart a suspended one from its next occurrence; `reason` optional |
| `POST` | `/api/v1/transactions/{reference}/reversal` | ADMIN | Reverse a posting — needs `Idempotency-Key` and a `reason` |
| `GET` | `/api/v1/accounts/{id}/transactions` | owner, staff | Statement, newest first |
| `GET` | `/api/v1/transactions/{reference}` | TELLER, ADMIN | One transaction, its legs, and who made it (`initiatedBy`) |
| `GET` | `/api/v1/fx/quote` | any | What an amount converts to: `from`, `to`, `amount` |
| `GET` | `/api/v1/fx/position` | ADMIN | The bank's own currency exposure, valued into the reporting currency |
| `POST` | `/api/v1/fx/revalue` | ADMIN | Mark the book to market, posting the change since the last close |
| `GET` | `/api/v1/search/transactions` | TELLER, ADMIN | Bank-wide search: `q`, `type`, `minAmount`/`maxAmount`, `from`/`to`; each hit carries its `status` |
| `GET` | `/api/v1/search/customers` | TELLER, ADMIN | Search by name, email or customer number: `q` |
| `GET` | `/api/v1/admin/ledger-check` | ADMIN | Check that the books add up, now: what disagrees, and where. Read-only |
| `POST` | `/api/v1/admin/outbox/replay/transactions` | ADMIN | Re-enqueue transaction-posted events for `since`/`until` |
| `POST` | `/api/v1/admin/outbox/replay/customers` | ADMIN | Re-enqueue customer-changed events for `since`/`until` |

Served by the separate insights service on port `8000`, not by the Java API:

| Method | Path | Role | Purpose |
| --- | --- | --- | --- |
| `GET` | `/api/v1/insights/customers/{id}/summary` | owner, staff | Spending by category; optional `since`/`until` |
| `GET` | `/api/v1/insights/customers/{id}/entries` | owner, staff | The categorised entries behind the summary |
| `GET` | `/api/v1/insights/categorise` | TELLER, ADMIN | Run the categoriser over an arbitrary `description` |

### gRPC (port 9091)

Read-only; see [src/main/proto/corebank.proto](src/main/proto/corebank.proto). Same bearer token
as REST, passed as `authorization` metadata.

| Service | RPC | Role |
| --- | --- | --- |
| `AccountQueryService` | `GetAccount` | owner, staff |
| `AccountQueryService` | `ListCustomerAccounts` | owner, staff |
| `TransactionQueryService` | `GetTransaction` | TELLER, ADMIN |
| `TransactionQueryService` | `StreamStatement` (server-streaming) | owner, staff |

### Error codes

| Code | Status | Meaning |
| --- | --- | --- |
| `VALIDATION_FAILED` | 400 | Request body failed validation; see `errors` |
| `MISSING_HEADER` | 400 | A required header, usually `Idempotency-Key`, was absent |
| `MISSING_PARAMETER` | 400 | A required query parameter was absent; the detail names it |
| `INVALID_PARAMETER` | 400 | A path variable or query parameter would not convert, such as an id that is not a UUID |
| `MALFORMED_REQUEST_BODY` | 400 | The body is missing, is not valid JSON, or has a field of the wrong type |
| `METHOD_NOT_ALLOWED` | 405 | The path exists but not for that HTTP method; the `Allow` header lists the ones it takes |
| `NOT_ACCEPTABLE` | 406 | The `Accept` header asks for nothing the API produces (it produces JSON) |
| `UNSUPPORTED_MEDIA_TYPE` | 415 | The body's `Content-Type` is not one the endpoint reads; the `Accept` header lists those it does |
| `UNAUTHENTICATED` | 401 | No valid bearer token |
| `ACCESS_DENIED` | 403 | Authenticated, but not allowed |
| `RESOURCE_NOT_FOUND` | 404 | No such customer, account or transaction |
| `IDEMPOTENCY_KEY_REUSED` | 409 | Same key, different body |
| `REQUEST_IN_PROGRESS` | 409 | An identical request is still being processed |
| `IDEMPOTENCY_CLAIM_LOST` | 409 | The request took over a minute and a retry with the same key took it over; nothing was done. Retry with the same key for the outcome |
| `CONCURRENT_MODIFICATION` | 409 | Optimistic lock lost; retry |
| `EMAIL_TAKEN` | 409 | A customer with that email already exists |
| `IDENTITY_ALREADY_LINKED` | 409 | That Keycloak identity is linked to a different customer |
| `CUSTOMER_ALREADY_LINKED` | 409 | This customer already has a linked identity; replacing it is an admin relink |
| `CUSTOMER_NOT_LINKED` | 422 | A relink was asked for a customer with nothing linked |
| `IDENTITY_UNCHANGED` | 422 | A relink to the identity already linked |
| `RELINK_REASON_REQUIRED` | 422 | A relink was asked without saying why |
| `ALREADY_REVERSED` | 409 | That transaction has already been reversed |
| `HOLD_NOT_ACTIVE` | 409 | That hold was already captured, released or expired |
| `INSUFFICIENT_FUNDS` | 422 | Available balance, including overdraft, is too low |
| `TRANSACTION_LIMIT_EXCEEDED` | 422 | One posting exceeded the per-transaction ceiling |
| `DAILY_LIMIT_EXCEEDED` | 422 | The account's daily debit allowance is spent; the message says how much remains |
| `ACCOUNT_FROZEN` / `ACCOUNT_CLOSED` | 422 | The account cannot take postings |
| `CUSTOMER_NOT_ELIGIBLE` | 422 | Not active, or KYC not verified |
| `STATUS_REASON_REQUIRED` | 422 | A freeze, suspension or closure was requested without saying why |
| `STATUS_UNCHANGED` | 422 | The account or customer already has the status requested |
| `CUSTOMER_NOT_ACTIVE` | 422 | Money cannot leave this account: its owner is suspended. Payments in still arrive |
| `CUSTOMER_CLOSED` | 422 | A closed customer cannot be changed or re-reviewed |
| `KYC_REASON_REQUIRED` | 422 | A KYC decision other than VERIFIED was made without saying why |
| `CUSTOMER_NOT_VERIFIED` | 422 | Money cannot leave this account: its owner's KYC is no longer verified. Payments in still arrive |
| `CURRENCY_MISMATCH` | 422 | The account is held in another currency |
| `SAME_ACCOUNT_TRANSFER` | 422 | Source and destination are the same account |
| `FX_RATE_UNAVAILABLE` | 422 | The bank does not quote that currency pair |
| `CURRENCY_NOT_SUPPORTED` | 422 | The bank holds no accounts in that currency |
| `NOT_REVERSIBLE` | 422 | A system posting (interest, FX revaluation) is corrected by the process that produced it, not by reversal |
| `FX_AMOUNT_TOO_SMALL` | 422 | The amount converts to less than the smallest unit of the target currency |
| `SCHEDULE_STARTS_IN_PAST` | 422 | A standing instruction cannot be backdated |
| `SCHEDULE_NEVER_RUNS` | 422 | The window contains no occurrence |
| `SCHEDULE_NOT_ACTIVE` | 422 | That instruction has already stopped |
| `OVERDRAFT_NOT_ALLOWED` | 422 | Savings accounts cannot carry an overdraft |
| `BALANCE_NOT_ZERO` | 422 | An account must be emptied before it is closed |
| `CLOSURE_BLOCKED` | 422 | Something is still attached to the account (a hold, a standing instruction, interest not yet paid out) or the customer (an open account); the message lists all of it |
| `NO_INTEREST_PAYABLE` | 422 | A pay-out was asked for, but less than a paisa of interest is accrued |
| `INTERNAL_ACCOUNT` | 422 | General-ledger accounts are not addressable here |
| `REVERSAL_NOT_REVERSIBLE` | 422 | A reversal cannot itself be reversed |
| `HOLD_EXPIRED` | 422 | The hold is past its expiry and can no longer be captured |
| `INVALID_REPLAY_WINDOW` | 422 | An outbox replay's `until` is not after its `since` |

Any other client error Spring MVC raises itself answers with its own status and the status's name
as the code (for example `PAYLOAD_TOO_LARGE` for a 413), rather than falling through to a 500.

---

## Layout

```
corebank/
├── src/main/java/com/corebank/
│   ├── account/       Accounts, balances, ownership checks
│   ├── customer/      Onboarding, KYC, Keycloak identity linking
│   ├── transaction/   Postings, the ledger, statements, Kafka publishing
│   ├── idempotency/   Replay protection for money movement
│   ├── notification/  Customer notifications, written once per posting off Kafka
│   ├── search/        OpenSearch indexers (Kafka-fed) and the /search API
│   ├── grpc/          gRPC services, auth and error interceptors, proto mapping
│   ├── common/        Money, audit columns, errors, sequences
│   └── config/        Security, caching, Kafka, OpenSearch, OpenAPI, properties
├── src/main/proto/corebank.proto      The gRPC contract
├── src/main/resources/db/migration/   Flyway migrations
├── keycloak/corebank-realm.json       Realm, roles, clients and demo users
├── observability/                     Prometheus scrape config, Tempo config, Grafana provisioning
├── src/test/java/.../testcontainers/  CoreBankTestcontainersIT: real infra, not mocks
├── insights/                          Python/FastAPI spending-insights service (Kafka + MLflow)
├── k6/                                Load test for deposit/withdraw/transfer
├── k8s/                               Kubernetes manifests + deploy.sh for a local kind cluster
├── terraform/                         Provisions that kind cluster and applies k8s/ to it
├── .github/workflows/                 CI (build/test/scan) and CodeQL
├── frontend/                          React + TypeScript SPA
└── docs/LOCAL_SETUP.md                Standing up the environment on Windows
```

Each backend slice keeps its own `domain`, `repository`, `service`, `web` and `dto` packages, so
a feature is one directory rather than a trail through five technical layers.

The schema lives in `src/main/resources/db/migration` as Flyway migrations, written in
portable SQL so the same files run on PostgreSQL and on H2 for tests. Hibernate is set to
`validate`, so a mapping that drifts from the schema fails at startup rather than at runtime.

---

## Configuration

| Variable | Default | Notes |
| --- | --- | --- |
| `COREBANK_DB_URL` | `jdbc:postgresql://localhost:5432/corebank` | |
| `COREBANK_DB_USER` | `corebank` | |
| `COREBANK_DB_PASSWORD` | `corebank` | |
| `COREBANK_DB_POOL_SIZE` | `20` | HikariCP `maximum-pool-size`; size to the deployment's own concurrency and Postgres's `max_connections`, not a value to guess once |
| `COREBANK_OIDC_ISSUER_URI` | `http://localhost:8081/realms/corebank` | Compared against every token's `iss` claim |
| `COREBANK_OIDC_JWK_SET_URI` | `http://localhost:8081/realms/.../certs` | Where signing keys are actually fetched from |
| `COREBANK_REDIS_HOST` / `_PORT` | `localhost` / `6379` | |
| `COREBANK_KAFKA_BOOTSTRAP_SERVERS` | `localhost:9092` | |
| `COREBANK_ALLOWED_ORIGINS` | `http://localhost:5173` | CORS; comma-separated for more than one |
| `COREBANK_OTLP_TRACING_ENDPOINT` | `http://localhost:4318/v1/traces` | Where spans are exported to (Tempo, or any OTLP/HTTP collector) |
| `COREBANK_OPENSEARCH_URI` | `http://localhost:9200` | Search index; an outage degrades `/api/v1/search/**` to `503`, nothing else |
| `COREBANK_GRPC_PORT` | `9091` | gRPC listener; 9091 rather than 9090, which Prometheus owns |
| `COREBANK_SAVINGS_ANNUAL_RATE` | `0.0350` | Annual rate on savings balances, as a fraction |
| `COREBANK_DAY_COUNT_BASIS` | `365` | Denominator the daily rate is derived from; a policy choice, not a fact |
| `COREBANK_INTEREST_ENABLED` | `true` | Set `false` to keep the accrual runner out of a replica |
| `COREBANK_LEDGER_CHECK_CRON` | `0 30 2 * * *` | When the nightly ledger check runs, in UTC |
| `COREBANK_LEDGER_CHECK_ENABLED` | `true` | Set `false` to keep the nightly ledger check out of a replica |
| `COREBANK_RETENTION_CRON` | `0 15 3 * * *` | When the nightly retention job runs, in UTC |
| `COREBANK_RETENTION_ENABLED` | `true` | Set `false` to keep the retention job out of a replica |
| `COREBANK_RETENTION_OUTBOX_AFTER` | `7d` | How long a published outbox event is kept |
| `COREBANK_RETENTION_IDEMPOTENCY_AFTER` | `10d` | How long an `Idempotency-Key` is honoured: a retry with a key completed longer ago posts again |
| `COREBANK_DAILY_DEBIT_LIMIT` | `200000.00` | Per account, per UTC calendar day, across withdrawals and outgoing transfers |
| `COREBANK_SINGLE_TRANSACTION_LIMIT` | `100000.00` | One posting's ceiling |
| `COREBANK_HOLD_SWEEP_ENABLED` | `true` | Set `false` to keep the hold-expiry sweep out of a replica. Housekeeping only — a capture past the expiry instant is refused whether or not the sweep has run |
| `COREBANK_SCHEDULED_TRANSFERS_ENABLED` | `true` | Set `false` to keep the standing-instruction runner out of a replica entirely. Safe on any number of replicas when left on -- the claim is `SKIP LOCKED` and each occurrence carries a derived idempotency key |
| `SERVER_PORT` | `8080` | |

The insights service is configured separately, with an `INSIGHTS_` prefix:

| Variable | Default | Notes |
| --- | --- | --- |
| `INSIGHTS_DATABASE_URL` | `postgresql://corebank:corebank@localhost:5432/insights` | Its own database; created on first start if absent |
| `INSIGHTS_KAFKA_BOOTSTRAP_SERVERS` | `localhost:9092` | |
| `INSIGHTS_COREBANK_API_URL` | `http://localhost:8080` | Only used to resolve a customer's account numbers |
| `INSIGHTS_ALLOWED_ORIGINS` | `http://localhost:5173` | CORS; the frontend calls this service directly from the browser, so it needs its own grant separate from `COREBANK_ALLOWED_ORIGINS` |
| `INSIGHTS_OIDC_ISSUER` / `_JWKS_URL` | Keycloak realm | Same split as the backend's issuer/JWK-set pair |
| `INSIGHTS_MLFLOW_TRACKING_URI` | `sqlite:////var/lib/insights/mlflow.db` | SQLite, not `file:` — see LOCAL_SETUP |

The defaults exist so the project starts on a laptop with no setup. None of them are
appropriate anywhere else — in particular, `COREBANK_OIDC_ISSUER_URI` and `_JWK_SET_URI` need
real values pointing at wherever Keycloak actually runs in any environment beyond a laptop.

---

## Working on it

`main` is protected: no direct pushes — including from repo admins — and the required CI checks
(`Backend build and test`, `Frontend build and typecheck`,
`Spending insights (Python) build and test`, `Docker image build and scan`) must pass on a branch
that's up to date with `main` before it can merge. CodeQL runs on every change too but is
deliberately not required — its findings belong in the Security tab, not blocking a merge on a
scanner's opinion.

```bash
git checkout -b feat/my-change
# ... make changes, then:
git push -u origin feat/my-change
gh pr create --base main
```

If you ever genuinely need to bypass this, turn protection off in **Settings → Branches**, do
what you need, and turn it back on.

---

## Scope, and what is deliberately not here

Built across Phase 1–7: Java 21 · Spring Boot · Spring Security · Hibernate · PostgreSQL · REST ·
OpenAPI/Swagger · Docker · JUnit · Git · Keycloak/OIDC · Redis · Kafka · React + TypeScript ·
OpenTelemetry · Prometheus · Grafana · GitHub Actions · CodeQL · Trivy · SonarQube ·
Testcontainers · REST Assured · k6 · Kubernetes (`kind`, locally) · OpenSearch · gRPC/protobuf ·
Terraform (local `kind` only) · Python · FastAPI · scikit-learn · MLflow.

Deliberately not here: AWS, and the cloud half of Terraform — this project stops at a local `kind`
cluster by design, not as a placeholder for a phase still to come. The seam for a cloud provider
is already there if it's ever needed — a stateless application proven under Kubernetes and already
provisioned by Terraform, so a cloud cluster would be a provider change rather than a rewrite —
but it isn't on this project's roadmap.
