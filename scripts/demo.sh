#!/usr/bin/env bash
# End-to-end walkthrough against a running service. Usage: BASE=http://localhost:8090 ./scripts/demo.sh
set -euo pipefail
BASE="${BASE:-http://localhost:8090}"
RUN="$(date +%s)"   # makes codes and idempotency keys unique per run

post() { curl -sf -X POST "$BASE$1" -H 'Content-Type: application/json' ${3:+-H "Idempotency-Key: $3"} -d "$2"; }
get()  { curl -sf "$BASE$1"; }
step() { printf '\n\033[1m== %s\033[0m\n' "$*"; }

step "1. Chart of accounts: GL accounts and sub-ledgers"
CASH_GL=$(post /general-ledgers "{\"code\":\"1000-$RUN\",\"name\":\"Cash at escrow bank\",\"type\":\"ASSET\",\"currency\":\"EUR\"}" | jq -r .id)
DEP_GL=$(post /general-ledgers "{\"code\":\"2000-$RUN\",\"name\":\"Customer deposits\",\"type\":\"LIABILITY\",\"currency\":\"EUR\"}" | jq -r .id)
SUSP_GL=$(post /general-ledgers "{\"code\":\"2100-$RUN\",\"name\":\"Partner suspense\",\"type\":\"LIABILITY\",\"currency\":\"EUR\"}" | jq -r .id)
TRANSIT_GL=$(post /general-ledgers "{\"code\":\"2200-$RUN\",\"name\":\"Settlement transit\",\"type\":\"LIABILITY\",\"currency\":\"EUR\"}" | jq -r .id)
sl() { post /sub-ledgers "{\"generalLedgerId\":\"$1\",\"code\":\"$2-$RUN\",\"name\":\"$3\"}" | jq -r .id; }
CASH=$(sl "$CASH_GL" CASH "Escrow cash")
CUSTOMER=$(sl "$DEP_GL" CUST-ALICE "Alice deposits")
SUSPENSE=$(sl "$SUSP_GL" SUSP-ADYEN "Adyen suspense")
CLIENT=$(sl "$DEP_GL" CLIENT-SETTLE "Client settlement")
TRANSIT=$(sl "$TRANSIT_GL" TRANSIT "Settlement transit")

step "2. A customer deposits EUR 100 (debit cash, credit customer deposits)"
post /postings "{\"description\":\"Deposit\",\"currency\":\"EUR\",\"lines\":[
  {\"subLedgerId\":\"$CASH\",\"side\":\"DEBIT\",\"amount\":\"100.00\"},
  {\"subLedgerId\":\"$CUSTOMER\",\"side\":\"CREDIT\",\"amount\":\"100.00\"}]}" "deposit-$RUN" | jq -c '{id,totalDebit,totalCredit}'

step "3. Idempotent replay returns the same posting (200, not a second write)"
curl -s -o /dev/null -w "HTTP %{http_code}\n" -X POST "$BASE/postings" -H 'Content-Type: application/json' -H "Idempotency-Key: deposit-$RUN" \
  -d "{\"description\":\"Deposit\",\"currency\":\"EUR\",\"lines\":[{\"subLedgerId\":\"$CASH\",\"side\":\"DEBIT\",\"amount\":\"100.00\"},{\"subLedgerId\":\"$CUSTOMER\",\"side\":\"CREDIT\",\"amount\":\"100.00\"}]}"

step "4. An unbalanced posting is rejected (422)"
curl -s -X POST "$BASE/postings" -H 'Content-Type: application/json' -H "Idempotency-Key: bad-$RUN" \
  -d "{\"description\":\"Oops\",\"currency\":\"EUR\",\"lines\":[{\"subLedgerId\":\"$CASH\",\"side\":\"DEBIT\",\"amount\":\"100.00\"},{\"subLedgerId\":\"$CUSTOMER\",\"side\":\"CREDIT\",\"amount\":\"99.99\"}]}" | jq -c .

step "5. Balances (credit-normal liability shows a credit balance)"
get "/sub-ledgers/$CUSTOMER/balance" | jq -c '{code,totalDebit,totalCredit,balance,balanceSide}'
get "/sub-ledgers/$CASH/balance"     | jq -c '{code,totalDebit,totalCredit,balance,balanceSide}'

step "6. Withdrawal of EUR 40, then reverse it (append-only correction)"
W=$(post /postings "{\"description\":\"Withdrawal\",\"currency\":\"EUR\",\"lines\":[
  {\"subLedgerId\":\"$CUSTOMER\",\"side\":\"DEBIT\",\"amount\":\"40.00\"},
  {\"subLedgerId\":\"$CASH\",\"side\":\"CREDIT\",\"amount\":\"40.00\"}]}" "wd-$RUN" | jq -r .id)
post "/postings/$W/reversal" '{}' "wd-rev-$RUN" | jq -c '{id,reversesPostingId,lines:[.lines[]|{side,amount}]}'
get "/sub-ledgers/$CUSTOMER/balance" | jq -c '{balance,balanceSide}'

step "7. Partner settlement: three customer lines land on the Adyen suspense sub-ledger"
T0=$(date -u -d '-1 minute' +%Y-%m-%dT%H:%M:%SZ)
suspense_line() { # $1 side $2 amount $3 customer ref -> posting against transit
  local other=$([ "$1" = CREDIT ] && echo DEBIT || echo CREDIT)
  post /postings "{\"description\":\"Adyen $3\",\"currency\":\"EUR\",\"businessProcess\":\"CUSTOMER_INPAYMENT\",\"lines\":[
   {\"subLedgerId\":\"$SUSPENSE\",\"side\":\"$1\",\"amount\":\"$2\",\"accountRef\":\"$3\"},
   {\"subLedgerId\":\"$CASH\",\"side\":\"$other\",\"amount\":\"$2\"}]}" "susp-$3-$RUN" >/dev/null
}
suspense_line CREDIT 100.00 customer-A
suspense_line DEBIT   40.00 customer-B
suspense_line CREDIT  23.456 customer-C
CFG=$(post /settlement-configurations "{\"name\":\"adyen-inpayments-$RUN\",\"currency\":\"EUR\",\"aggregationType\":\"NETTED\",
  \"partnerSuspenseSubLedgerIds\":[\"$SUSPENSE\"],\"businessProcesses\":[\"CUSTOMER_INPAYMENT\"],
  \"clientSubLedgerId\":\"$CLIENT\",\"transitSubLedgerId\":\"$TRANSIT\"}" | jq -r .id)
T1=$(date -u -d '+1 minute' +%Y-%m-%dT%H:%M:%SZ)
S=$(post /settlements "{\"configurationId\":\"$CFG\",\"from\":\"$T0\",\"to\":\"$T1\"}" "settle-$RUN")
echo "$S" | jq -c '{state,netAmount,carryoverIn,settlementAmount,carryoverOut,moneyMovement,linesSettled,postings:(.postingIds|length)}'

step "8. Re-running the same window settles nothing new (lines are stamped)"
S2=$(post /settlements "{\"configurationId\":\"$CFG\",\"from\":\"$T0\",\"to\":\"$T1\"}" "settle2-$RUN")
echo "$S2" | jq -c '{state,error}'

step "9. Trial balance: debits equal credits"
get /trial-balance | jq -c '.totals'
