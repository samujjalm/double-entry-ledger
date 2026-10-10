package ledger

import java.math.BigDecimal
import java.sql.Connection
import java.sql.ResultSet
import java.sql.SQLException
import java.time.Instant
import java.util.UUID

class SettlementResult(val settlement: SettlementView, val created: Boolean)

/**
 * Nets many already-balanced posting lines on a partner suspense sub-ledger into one payout figure and
 * writes balanced postings recording the settlement. Lines are stamped with the settlement id so they
 * can never be picked up again.
 */
class SettlementService(private val db: Db, private val ledger: LedgerService) {

    // ───────────── configurations ─────────────

    fun createConfiguration(r: SettlementConfigurationRequest): SettlementConfigurationView = db.tx { c ->
        LedgerService.requireCurrency(r.currency)
        val ids = (r.partnerSuspenseSubLedgerIds + r.clientSubLedgerId + r.transitSubLedgerId).toSet()
        val subLedgers = ledger.loadSubLedgers(c, ids)
        ids.firstOrNull { it !in subLedgers }?.let { throw DomainException("UNKNOWN_ACCOUNT", "sub-ledger $it not found") }
        domainRequire(r.partnerSuspenseSubLedgerIds.isNotEmpty(), "INVALID_CONFIGURATION") { "at least one partner suspense sub-ledger is required" }
        // The netting sign convention (debit +, credit -) is only right for liabilities, so enforce it.
        r.partnerSuspenseSubLedgerIds.forEach {
            domainRequire(subLedgers.getValue(it).type == AccountType.LIABILITY, "INVALID_CONFIGURATION") {
                "partner suspense sub-ledger ${subLedgers.getValue(it).code} must belong to a LIABILITY general ledger"
            }
        }
        ids.forEach {
            domainRequire(subLedgers.getValue(it).currency == r.currency, "CURRENCY_MISMATCH") {
                "sub-ledger ${subLedgers.getValue(it).code} is ${subLedgers.getValue(it).currency}, configuration is ${r.currency}"
            }
        }
        domainRequire(r.clientSubLedgerId != r.transitSubLedgerId, "INVALID_CONFIGURATION") { "client and transit sub-ledgers must differ" }

        val id = UUID.randomUUID()
        c.execute(
            """insert into settlement_configuration(id, name, currency, aggregation_type, partner_suspense_sub_ledger_ids,
                                                     business_processes, client_sub_ledger_id, transit_sub_ledger_id)
               values (?,?,?,?,?,?,?,?)""",
            id, r.name, r.currency, r.aggregationType, r.partnerSuspenseSubLedgerIds, r.businessProcesses, r.clientSubLedgerId, r.transitSubLedgerId,
        )
        c.execute("insert into carryover(configuration_id, amount) values (?, 0)", id)
        getConfiguration(c, id).view()
    }

    fun listConfigurations(): List<SettlementConfigurationView> = db.tx { c ->
        c.query(CONFIG_SQL + " order by name") { it.toConfig().view() }
    }

    private class Config(
        val id: UUID, val name: String, val currency: String, val aggregationType: AggregationType,
        val partnerIds: List<UUID>, val businessProcesses: List<String>, val clientId: UUID, val transitId: UUID, val carryover: BigDecimal,
    ) {
        fun view() = SettlementConfigurationView(id, name, currency, aggregationType, partnerIds, businessProcesses, clientId, transitId, carryover)
    }

    private fun ResultSet.toConfig() = Config(
        uuid("id"), getString("name"), getString("currency"), AggregationType.valueOf(getString("aggregation_type")),
        uuidList("partner_suspense_sub_ledger_ids"), stringList("business_processes"),
        uuid("client_sub_ledger_id"), uuid("transit_sub_ledger_id"), getBigDecimal("carryover"),
    )

    private fun getConfiguration(c: Connection, id: UUID, lock: Boolean = false): Config =
        c.query("$CONFIG_SQL where cfg.id = ?${if (lock) " for update of co" else ""}", id) { it.toConfig() }.firstOrNull()
            ?: throw NotFoundException("settlement configuration $id not found")

    // ───────────── runs ─────────────

    /** Opens the settlement (EXECUTING), then runs it. A repeated key returns the existing settlement. */
    fun run(idempotencyKey: String, req: SettlementRequest): SettlementResult {
        domainRequire(req.from < req.to, "INVALID_WINDOW") { "'from' must be before 'to': a bounded window is required" }

        val (id, created) = db.tx { c ->
            getConfiguration(c, req.configurationId)
            val id = UUID.randomUUID()
            val n = c.execute(
                """insert into ledger_settlement(id, idempotency_key, configuration_id, state, window_from, window_to)
                   values (?,?,?,'EXECUTING',?,?) on conflict (idempotency_key) do nothing""",
                id, idempotencyKey, req.configurationId, req.from, req.to,
            )
            if (n == 1) id to true
            else c.query("select id from ledger_settlement where idempotency_key = ?", idempotencyKey) { it.uuid("id") }.single() to false
        }
        if (!created) return SettlementResult(get(id), created = false)

        // Selection, netting, postings, stamping and completion all happen in one REPEATABLE_READ transaction:
        // the ledger never sees a settlement that moved money without stamping its lines, or vice versa.
        try {
            db.tx(Connection.TRANSACTION_REPEATABLE_READ) { c -> execute(c, id, req) }
        } catch (e: Exception) {
            // forward-only: EXECUTING -> ERROR. Nothing was half-applied; triage, then initialise a new settlement.
            val reason = when (e) {
                is DomainException -> "${e.code}: ${e.message}"
                is SQLException -> if (e.sqlState == "40001") "CONCURRENT_UPDATE: lines were changed by another transaction" else "DB_ERROR: ${e.message}"
                else -> "${e::class.simpleName}: ${e.message}"
            }
            db.tx { c ->
                c.execute("update ledger_settlement set state = 'ERROR', error = ?, completed_at = clock_timestamp() where id = ?", reason, id)
            }
        }
        return SettlementResult(get(id), created = true)
    }

    private fun execute(c: Connection, id: UUID, req: SettlementRequest) {
        val cfg = getConfiguration(c, req.configurationId, lock = true)

        val lines = c.query(
            """select pl.* from posting_line pl join posting p on p.id = pl.posting_id
               where pl.sub_ledger_id = any(?) and pl.ledger_settlement_id is null and pl.currency = ?
                 and pl.created_at >= ? and pl.created_at < ?
                 and (cardinality(?) = 0 or p.business_process = any(?))
               order by pl.created_at, pl.id
               for update of pl""",
            cfg.partnerIds, cfg.currency, req.from, req.to, cfg.businessProcesses, cfg.businessProcesses,
        ) { it.toLine() }

        val calc = SettlementCalculator(cfg.aggregationType, cfg.partnerIds.toSet(), cfg.currency).calculate(lines)
        domainRequire(calc.admitted.isNotEmpty(), "NOTHING_TO_SETTLE") { "no unsettled posting lines matched the configuration and window" }

        val carryIn = if (cfg.aggregationType == AggregationType.NETTED) cfg.carryover else BigDecimal.ZERO
        val result = Carryover.apply(calc.net, carryIn, cfg.aggregationType)

        // one balanced two-line posting per customer account: client against transit, equal and opposite
        for ((ref, net) in calc.perAccount) {
            if (net.signum() == 0) continue
            val clientSide = if (net.signum() < 0) Side.CREDIT else Side.DEBIT
            val amount = net.abs()
            ledger.post(
                c, "settlement:$id:$ref",
                PostingRequest(
                    description = "Settlement ${req.configurationId} account ${ref.ifEmpty { "-" }}",
                    currency = cfg.currency,
                    businessProcess = "LEDGER_SETTLEMENT",
                    lines = listOf(
                        LineRequest(cfg.clientId, clientSide, amount, ref.ifEmpty { null }),
                        LineRequest(cfg.transitId, clientSide.opposite(), amount, ref.ifEmpty { null }),
                    ),
                ),
                settlementId = id,
            )
        }

        c.execute("update posting_line set ledger_settlement_id = ? where id = any(?)", id, calc.admitted.map { it.id })
        if (cfg.aggregationType == AggregationType.NETTED) {
            c.execute("update carryover set amount = ? where configuration_id = ?", result.carryoverOut, cfg.id)
        }
        c.execute(
            """update ledger_settlement set state = 'COMPLETED', net_amount = ?, carryover_in = ?, settlement_amount = ?,
                      carryover_out = ?, money_movement = ?, lines_settled = ?, completed_at = clock_timestamp() where id = ?""",
            calc.net, carryIn, result.settlementAmount, result.carryoverOut,
            Carryover.moneyMovement(result.settlementAmount, cfg.aggregationType), calc.admitted.size, id,
        )
    }

    // ───────────── reads ─────────────

    fun get(id: UUID): SettlementView = db.tx { c ->
        c.query("select * from ledger_settlement where id = ?", id) { it.toView(c) }.firstOrNull()
            ?: throw NotFoundException("settlement $id not found")
    }

    fun list(): List<SettlementView> = db.tx { c ->
        c.query("select * from ledger_settlement order by created_at desc limit 200") { it.toView(c) }
    }

    private fun ResultSet.toView(c: Connection): SettlementView {
        val id = uuid("id")
        fun dec(col: String): BigDecimal? = getBigDecimal(col)
        val movement = getString("money_movement")?.let(MoneyMovement::valueOf)
        val lines = getObject("lines_settled") as Int?
        val postingIds = c.query("select id from posting where produced_by_settlement_id = ? order by created_at, id", id) { it.uuid("id") }
        return SettlementView(
            id, uuid("configuration_id"), SettlementState.valueOf(getString("state")), instant("window_from"), instant("window_to"),
            dec("net_amount"), dec("carryover_in"), dec("settlement_amount"), dec("carryover_out"), movement, lines,
            postingIds, getString("error"), instant("created_at"), instantOrNull("completed_at"),
        )
    }

    companion object {
        private const val CONFIG_SQL =
            """select cfg.*, co.amount as carryover from settlement_configuration cfg
               join carryover co on co.configuration_id = cfg.id"""
    }
}
