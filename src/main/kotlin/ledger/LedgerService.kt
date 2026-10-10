package ledger

import java.math.BigDecimal
import java.sql.Connection
import java.sql.ResultSet
import java.util.UUID

class NotFoundException(message: String) : RuntimeException(message)

class SubLedgerRow(val id: UUID, val generalLedgerId: UUID, val code: String, val name: String, val type: AccountType, val currency: String)

class PostingResult(val posting: Posting, val created: Boolean)

/** Accounts, postings, balances. Every function runs inside a caller-owned transaction. */
class LedgerService {

    // ───────────── accounts ─────────────

    fun createGeneralLedger(c: Connection, r: GeneralLedgerRequest): GeneralLedgerView {
        requireCurrency(r.currency)
        val id = UUID.randomUUID()
        c.execute("insert into general_ledger(id, code, name, type, currency) values (?,?,?,?,?)", id, r.code, r.name, r.type, r.currency)
        return GeneralLedgerView(id, r.code, r.name, r.type, r.currency, r.type.normalBalance)
    }

    fun listGeneralLedgers(c: Connection): List<GeneralLedgerView> =
        c.query("select * from general_ledger order by code") { it.toGl() }

    fun createSubLedger(c: Connection, r: SubLedgerRequest): SubLedgerView {
        val gl = c.query("select * from general_ledger where id = ?", r.generalLedgerId) { it.toGl() }.firstOrNull()
            ?: throw NotFoundException("general ledger ${r.generalLedgerId} not found")
        val id = UUID.randomUUID()
        c.execute("insert into sub_ledger(id, general_ledger_id, code, name) values (?,?,?,?)", id, gl.id, r.code, r.name)
        return SubLedgerView(id, gl.id, r.code, r.name, gl.type, gl.currency)
    }

    fun listSubLedgers(c: Connection): List<SubLedgerView> =
        c.query(SUB_LEDGER_SQL + " order by sl.code") { it.toSubLedger().view() }

    fun getSubLedger(c: Connection, id: UUID): SubLedgerView =
        loadSubLedgers(c, setOf(id))[id]?.view() ?: throw NotFoundException("sub-ledger $id not found")

    fun loadSubLedgers(c: Connection, ids: Collection<UUID>): Map<UUID, SubLedgerRow> =
        c.query("$SUB_LEDGER_SQL where sl.id = any(?)", ids.toList()) { it.toSubLedger() }.associateBy { it.id }

    // ───────────── postings ─────────────

    /**
     * Writes one balanced posting. A repeated [idempotencyKey] returns the existing posting
     * (created = false) instead of writing a second one.
     */
    fun post(
        c: Connection,
        idempotencyKey: String,
        req: PostingRequest,
        reverses: UUID? = null,
        settlementId: UUID? = null,
    ): PostingResult {
        requireCurrency(req.currency)
        domainRequire(req.description.isNotBlank(), "INVALID_POSTING") { "description is required" }
        val newLines = req.lines.map { NewLine(it.subLedgerId, it.side, Money.parse(it.amount), it.accountRef) }
        PostingRules.validateBalanced(newLines)

        val subLedgers = loadSubLedgers(c, newLines.map { it.subLedgerId }.toSet())
        for (l in newLines) {
            val sl = subLedgers[l.subLedgerId] ?: throw DomainException("UNKNOWN_ACCOUNT", "sub-ledger ${l.subLedgerId} not found")
            domainRequire(sl.currency == req.currency, "CURRENCY_MISMATCH") {
                "sub-ledger ${sl.code} is ${sl.currency}, posting is ${req.currency}"
            }
        }

        val id = UUID.randomUUID()
        val inserted = c.execute(
            """insert into posting(id, idempotency_key, description, business_process, currency, reverses_posting_id, produced_by_settlement_id)
               values (?,?,?,?,?,?,?) on conflict (idempotency_key) do nothing""",
            id, idempotencyKey, req.description, req.businessProcess, req.currency, reverses, settlementId,
        )
        if (inserted == 0) {
            val existing = c.query("select id from posting where idempotency_key = ?", idempotencyKey) { it.uuid("id") }.single()
            return PostingResult(getPosting(c, existing), created = false)
        }

        c.prepareStatement(
            """insert into posting_line(id, posting_id, sub_ledger_id, general_ledger_id, side, amount, currency, account_ref)
               values (?,?,?,?,?,?,?,?)""",
        ).use { st ->
            for (l in newLines) {
                st.setObject(1, UUID.randomUUID())
                st.setObject(2, id)
                st.setObject(3, l.subLedgerId)
                st.setObject(4, subLedgers.getValue(l.subLedgerId).generalLedgerId)
                st.setString(5, l.side.name)
                st.setBigDecimal(6, l.amount)
                st.setString(7, req.currency)
                st.setString(8, l.accountRef)
                st.addBatch()
            }
            st.executeBatch()
        }
        return PostingResult(getPosting(c, id), created = true)
    }

    /** Corrects a mistake the append-only way: a new posting with every side flipped. */
    fun reverse(c: Connection, postingId: UUID, idempotencyKey: String): PostingResult {
        val original = getPosting(c, postingId)
        domainRequire(original.reversesPostingId == null, "ALREADY_A_REVERSAL") { "posting $postingId is itself a reversal" }
        val req = PostingRequest(
            description = "Reversal of ${original.id}: ${original.description}",
            currency = original.currency,
            businessProcess = original.businessProcess,
            lines = original.lines.map { LineRequest(it.subLedgerId, it.side.opposite(), it.amount, it.accountRef) },
        )
        return post(c, idempotencyKey, req, reverses = original.id)
    }

    fun getPosting(c: Connection, id: UUID): Posting =
        loadPostings(c, "where p.id = ?", id).firstOrNull() ?: throw NotFoundException("posting $id not found")

    fun listPostings(c: Connection, subLedgerId: UUID?, limit: Int): List<Posting> =
        if (subLedgerId == null) loadPostings(c, "", limit = limit)
        else loadPostings(
            c, "where p.id in (select posting_id from posting_line where sub_ledger_id = ?)", subLedgerId, limit = limit,
        )

    private fun loadPostings(c: Connection, where: String, vararg params: Any?, limit: Int = 1000): List<Posting> {
        val headers = c.query("select p.* from posting p $where order by p.created_at desc, p.id limit $limit", *params) { rs ->
            Posting(
                rs.uuid("id"), rs.getString("idempotency_key"), rs.getString("description"), rs.getString("business_process"),
                rs.getString("currency"), rs.uuidOrNull("reverses_posting_id"), rs.uuidOrNull("produced_by_settlement_id"),
                rs.instant("created_at"), emptyList(),
            )
        }
        if (headers.isEmpty()) return headers
        val lines = c.query(
            "select * from posting_line where posting_id = any(?) order by created_at, id", headers.map { it.id },
        ) { it.toLine() }.groupBy { it.postingId }
        return headers.map { it.copy(lines = lines[it.id].orEmpty()) }
    }

    fun statement(c: Connection, subLedgerId: UUID, limit: Int): List<LineView> {
        getSubLedger(c, subLedgerId)
        return c.query(
            "select * from posting_line where sub_ledger_id = ? order by created_at desc, id limit $limit", subLedgerId,
        ) { it.toLine().view() }
    }

    // ───────────── balances ─────────────

    fun subLedgerBalance(c: Connection, id: UUID): BalanceView =
        c.query(
            """select sl.id, sl.code, sl.name, gl.type, gl.currency,
                      coalesce(sum(pl.amount) filter (where pl.side = 'DEBIT'), 0)  as d,
                      coalesce(sum(pl.amount) filter (where pl.side = 'CREDIT'), 0) as c
               from sub_ledger sl join general_ledger gl on gl.id = sl.general_ledger_id
               left join posting_line pl on pl.sub_ledger_id = sl.id
               where sl.id = ? group by sl.id, gl.type, gl.currency""", id,
        ) { it.toBalance() }.firstOrNull() ?: throw NotFoundException("sub-ledger $id not found")

    /** A GL balance is the sum of its sub-ledgers — that summation is the reconciliation control. */
    fun generalLedgerBalance(c: Connection, id: UUID): BalanceView =
        glBalances(c, id).firstOrNull() ?: throw NotFoundException("general ledger $id not found")

    fun trialBalance(c: Connection): TrialBalanceView {
        val accounts = glBalances(c, null)
        val totals = accounts.groupBy { it.currency }.map { (cur, rows) ->
            val d = rows.fold(BigDecimal.ZERO) { a, r -> a + r.totalDebit }
            val cr = rows.fold(BigDecimal.ZERO) { a, r -> a + r.totalCredit }
            TrialBalanceRow(cur, d, cr, d.compareTo(cr) == 0)
        }
        return TrialBalanceView(accounts, totals)
    }

    private fun glBalances(c: Connection, id: UUID?): List<BalanceView> =
        c.query(
            """select gl.id, gl.code, gl.name, gl.type, gl.currency,
                      coalesce(sum(pl.amount) filter (where pl.side = 'DEBIT'), 0)  as d,
                      coalesce(sum(pl.amount) filter (where pl.side = 'CREDIT'), 0) as c
               from general_ledger gl left join posting_line pl on pl.general_ledger_id = gl.id
               ${if (id != null) "where gl.id = ?" else ""} group by gl.id order by gl.code""",
            *listOfNotNull(id).toTypedArray(),
        ) { it.toBalance() }

    // ───────────── mapping ─────────────

    private fun ResultSet.toGl() = GeneralLedgerView(
        uuid("id"), getString("code"), getString("name"), AccountType.valueOf(getString("type")), getString("currency"),
        AccountType.valueOf(getString("type")).normalBalance,
    )

    private fun ResultSet.toSubLedger() = SubLedgerRow(
        uuid("id"), uuid("general_ledger_id"), getString("code"), getString("name"),
        AccountType.valueOf(getString("type")), getString("currency"),
    )

    private fun SubLedgerRow.view() = SubLedgerView(id, generalLedgerId, code, name, type, currency)

    private fun ResultSet.toBalance(): BalanceView {
        val type = AccountType.valueOf(getString("type"))
        val d = getBigDecimal("d")
        val c = getBigDecimal("c")
        val net = if (type.normalBalance == Side.DEBIT) d - c else c - d
        val side = if (net.signum() >= 0) type.normalBalance else type.normalBalance.opposite()
        return BalanceView(uuid("id"), getString("code"), getString("name"), type, getString("currency"), d, c, net.abs(), type.normalBalance, side)
    }

    companion object {
        private const val SUB_LEDGER_SQL =
            """select sl.id, sl.general_ledger_id, sl.code, sl.name, gl.type, gl.currency
               from sub_ledger sl join general_ledger gl on gl.id = sl.general_ledger_id"""

        fun requireCurrency(currency: String) =
            domainRequire(currency.matches(Regex("[A-Z]{3}")), "INVALID_CURRENCY") { "currency must be a 3-letter ISO code, got '$currency'" }
    }
}

fun ResultSet.toLine() = PostingLine(
    uuid("id"), uuid("posting_id"), uuid("sub_ledger_id"), uuid("general_ledger_id"), Side.valueOf(getString("side")),
    getBigDecimal("amount"), getString("currency"), getString("account_ref"), uuidOrNull("ledger_settlement_id"), instant("created_at"),
)

fun PostingLine.view() = LineView(id, subLedgerId, generalLedgerId, side, amount, currency, accountRef, ledgerSettlementId, createdAt)

fun Posting.view(): PostingView {
    val d = lines.filter { it.side == Side.DEBIT }.fold(BigDecimal.ZERO) { a, l -> a + l.amount }
    val c = lines.filter { it.side == Side.CREDIT }.fold(BigDecimal.ZERO) { a, l -> a + l.amount }
    return PostingView(id, description, businessProcess, currency, reversesPostingId, producedBySettlementId, createdAt, d, c, lines.map { it.view() })
}
