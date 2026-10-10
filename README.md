# ledger-service

A double-entry ledger with a REST API, built with **Kotlin on JRE 25**, **Ktor** and **PostgreSQL**.
Every economic event is written as balanced debits and credits (`Σ debit = Σ credit`), history is append-only, and a
settlement module nets many posting lines into one payout.

> **See how it works:** open [`docs/how-double-entry-works.html`](docs/how-double-entry-works.html) in a browser
> (self-contained, no server needed) for an interactive walk-through with a worked example.

## Quick start

Requires Docker with Compose. Nothing else (the JDK 25 build happens inside the image).

```bash
docker compose up --build
```

- API: <http://localhost:8090> (`LEDGER_PORT` to change)
- Postgres: `localhost:5433`, db/user/password `ledger` (`PG_PORT` to change)

Check it is up, then run the end-to-end walkthrough (needs `curl` and `jq`):

```bash
curl localhost:8090/health
./scripts/demo.sh          # BASE=http://localhost:8090 by default
```

Stop with `docker compose down` (add `-v` to wipe the database).

### Local development

JDK 25 required.

```bash
docker compose up -d postgres      # database only
./gradlew test                     # unit tests (domain rules)
./gradlew run                      # starts on :8080; defaults to jdbc:postgresql://localhost:5432/ledger
```

When running the app on the host against the compose database, set `DB_URL=jdbc:postgresql://localhost:5433/ledger`.

| Env var | Default | |
|---|---|---|
| `DB_URL` | `jdbc:postgresql://localhost:5432/ledger` | JDBC URL |
| `DB_USER` / `DB_PASSWORD` | `ledger` / `ledger` | |
| `PORT` | `8080` | HTTP port inside the process |

Flyway applies `src/main/resources/db/migration` on startup.

## Concepts

| Term | Meaning here |
|---|---|
| **General ledger (GL)** | An accounting-level account with a type (`ASSET`, `LIABILITY`, `EQUITY`, `REVENUE`, `EXPENSE`) and a currency. The type fixes its *normal balance* (debit for asset/expense, credit for the rest). |
| **Sub-ledger** | A finer account under one GL (e.g. one per customer). Sub-ledger balances sum to the GL balance. |
| **Posting** | The atomic, immutable journal entry: ≥ 2 lines, single currency, Σ debit = Σ credit. |
| **Posting line** | Sub-ledger + side (`DEBIT`/`CREDIT`) + a strictly positive amount. Direction lives in the side, never in a sign. |
| **Reversal** | The only way to correct a posting: a new posting with every side flipped. |
| **Settlement** | A run that nets unsettled lines on partner suspense sub-ledgers into one payout and balanced postings. |

Amounts are JSON **strings** (`"100.00"`, numbers are accepted on input), stored as `numeric(20,6)`; at most 6 decimals.

## API

All bodies are JSON. Errors look like `{"code": "...", "message": "..."}`.
Mutating postings/reversals/settlements **require an `Idempotency-Key` header**; replaying a key returns the original
resource with `200` instead of `201`.

| Method & path | Purpose |
|---|---|
| `POST /general-ledgers` | `{code, name, type, currency}` |
| `GET /general-ledgers` · `GET /general-ledgers/{id}/balance` | list · GL balance (sum of its sub-ledgers) |
| `POST /sub-ledgers` | `{generalLedgerId, code, name}` |
| `GET /sub-ledgers` · `/{id}` · `/{id}/balance` · `/{id}/lines?limit=` | list · detail · balance · statement |
| `POST /postings` | `{description, currency, businessProcess?, lines:[{subLedgerId, side, amount, accountRef?}]}` |
| `GET /postings?subLedgerId=&limit=` · `GET /postings/{id}` | query postings |
| `POST /postings/{id}/reversal` | post the mirror image (a posting can be reversed once) |
| `GET /trial-balance` | all GL balances; per-currency totals must be balanced |
| `POST /settlement-configurations` · `GET …` | define what a settlement selects |
| `POST /settlements` · `GET /settlements` · `GET /settlements/{id}` | run / inspect settlements |
| `GET /health` | liveness |

Status codes: `201` created, `200` read or idempotent replay, `400` malformed input, `404` unknown id,
`409` conflict (duplicate code, already reversed, concurrent update), `422` rule violated (e.g. `UNBALANCED_POSTING`).

### Example

```bash
B=localhost:8090; H='Content-Type: application/json'
CASH_GL=$(curl -s $B/general-ledgers -H "$H" -d '{"code":"1000","name":"Cash","type":"ASSET","currency":"EUR"}' | jq -r .id)
DEP_GL=$( curl -s $B/general-ledgers -H "$H" -d '{"code":"2000","name":"Customer deposits","type":"LIABILITY","currency":"EUR"}' | jq -r .id)
CASH=$(curl -s $B/sub-ledgers -H "$H" -d "{\"generalLedgerId\":\"$CASH_GL\",\"code\":\"CASH\",\"name\":\"Escrow cash\"}" | jq -r .id)
ALICE=$(curl -s $B/sub-ledgers -H "$H" -d "{\"generalLedgerId\":\"$DEP_GL\",\"code\":\"ALICE\",\"name\":\"Alice\"}" | jq -r .id)

# Alice deposits EUR 100: debit cash, credit what we owe her
curl -s $B/postings -H "$H" -H 'Idempotency-Key: deposit-1' -d "{
  \"description\":\"Deposit\",\"currency\":\"EUR\",
  \"lines\":[{\"subLedgerId\":\"$CASH\",\"side\":\"DEBIT\",\"amount\":\"100.00\"},
             {\"subLedgerId\":\"$ALICE\",\"side\":\"CREDIT\",\"amount\":\"100.00\"}]}"

curl -s $B/sub-ledgers/$ALICE/balance   # -> balance "100.00", balanceSide CREDIT
```

An unbalanced posting is refused:

```json
{ "code": "UNBALANCED_POSTING",
  "message": "All posting lines must have equal CREDIT { 99.990000 } and DEBIT { 100.000000 } sides" }
```

## Settlements

A **settlement configuration** declares a fixed selection: partner suspense sub-ledgers (must be `LIABILITY`), currency,
optional business processes, an aggregation type, and the client and transit sub-ledgers used for the output.
`POST /settlements {configurationId, from, to}` (bounded window, `created_at >= from and < to`) then, in one
`REPEATABLE_READ` transaction:

1. selects unsettled lines (`ledger_settlement_id IS NULL`) matching the configuration and locks them;
2. **nets** them — on a liability, debit counts `+`, credit counts `−` — also per customer `accountRef`;
3. writes one balanced two-line posting per customer (client against transit, absolute amount; a negative net credits the client sub-ledger);
4. truncates the payout toward zero to 2 decimals and **carries the sub-cent remainder** to the next run;
5. stamps the lines with the settlement id (they can never be settled twice) and completes the settlement.

| Aggregation | Admits | Carry-over | Money movement |
|---|---|---|---|
| `NETTED` | both sides | yes | negative → `ESCROW_TO_PARTNER`, positive → `PARTNER_TO_ESCROW` |
| `GROSS_BUY` | credits only | no | as above |
| `GROSS_SELL` | debits only | no | none (the cash leg happens outside the service) |

States are forward-only: `EXECUTING → COMPLETED | ERROR`. A failed run (e.g. `NOTHING_TO_SETTLE`) rolls back everything
and is recorded as `ERROR`; fix the cause and start a new settlement with a new key. The service records the payout
(`settlementAmount`, `moneyMovement`) but does not itself call a bank or publish events.

## What keeps the books honest

| Failure | Mechanism |
|---|---|
| Unbalanced entry | `PostingRules` in the domain **and** a deferred constraint trigger in Postgres checking Σ debit = Σ credit at commit |
| Editing history | Triggers reject `UPDATE`/`DELETE` on `posting` and `posting_line` (only the one-time settlement stamp is allowed) |
| Duplicate requests | `Idempotency-Key` + unique constraint; a reversal is unique per posting |
| Double settlement | "Settled" is the presence of `ledger_settlement_id`, not a status |
| Half-applied settlement | Single transaction; forward-only state machine enforced by trigger |
| Lost cents | `numeric(20,6)`, string amounts, carry-over of the sub-cent remainder |
| Wrong sign convention | Partner suspense accounts validated as liabilities at configuration time |

## Project layout

```
src/main/kotlin/ledger/
  Domain.kt            pure rules: sides, account types, balance invariant, netting, carry-over
  LedgerService.kt     accounts, postings, reversals, balances (JDBC)
  SettlementService.kt configurations and settlement runs
  Main.kt              Ktor routes, error mapping, startup
  Dtos.kt  Db.kt       request/response types, JDBC + Flyway helpers
src/main/resources/db/migration/V1__ledger.sql   schema, invariants, triggers
src/test/kotlin/ledger/DomainTest.kt
docs/how-double-entry-works.html                 visual explainer
scripts/demo.sh                                  end-to-end walkthrough
```

## Limitations

- No authentication or authorisation; run it locally or behind something that provides it.
- Idempotency keys identify a resource; the request body of a replay is not compared with the original.
- Single currency per posting; no FX. No outbox/Kafka publishing and no real payout integration.
- Concurrent settlements on the same lines fail with `CONCURRENT_UPDATE` (recorded as `ERROR`) rather than queueing.
- Tests cover the domain rules; the API is exercised end to end by `scripts/demo.sh`.
