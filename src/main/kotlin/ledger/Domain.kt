package ledger

import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Instant
import java.util.UUID

enum class Side {
    DEBIT, CREDIT;

    fun opposite() = if (this == DEBIT) CREDIT else DEBIT
}

enum class AccountType(val normalBalance: Side) {
    ASSET(Side.DEBIT),
    LIABILITY(Side.CREDIT),
    EQUITY(Side.CREDIT),
    REVENUE(Side.CREDIT),
    EXPENSE(Side.DEBIT),
}

enum class AggregationType { NETTED, GROSS_BUY, GROSS_SELL }

enum class SettlementState { EXECUTING, COMPLETED, ERROR }

enum class MoneyMovement { ESCROW_TO_PARTNER, PARTNER_TO_ESCROW, NONE }

class DomainException(val code: String, message: String) : RuntimeException(message)

fun domainRequire(condition: Boolean, code: String, message: () -> String) {
    if (!condition) throw DomainException(code, message())
}

object Money {
    const val SCALE = 6
    private const val MAX_INTEGER_DIGITS = 14

    /** Amounts are strictly positive, at most six decimals, and fit numeric(20,6). Returns the scale-6 value. */
    fun parse(amount: BigDecimal, what: String = "amount"): BigDecimal {
        domainRequire(amount.signum() > 0, "INVALID_AMOUNT") { "$what must be strictly positive (direction lives in the side), got $amount" }
        val scaled = try {
            amount.setScale(SCALE, RoundingMode.UNNECESSARY)
        } catch (_: ArithmeticException) {
            throw DomainException("INVALID_AMOUNT", "$what $amount has more than $SCALE decimal places")
        }
        domainRequire(scaled.precision() - scaled.scale() <= MAX_INTEGER_DIGITS, "INVALID_AMOUNT") { "$what $amount is too large" }
        return scaled
    }
}

data class PostingLine(
    val id: UUID,
    val postingId: UUID,
    val subLedgerId: UUID,
    val generalLedgerId: UUID,
    val side: Side,
    val amount: BigDecimal,
    val currency: String,
    val accountRef: String?,
    val ledgerSettlementId: UUID?,
    val createdAt: Instant,
)

data class Posting(
    val id: UUID,
    val idempotencyKey: String,
    val description: String,
    val businessProcess: String?,
    val currency: String,
    val reversesPostingId: UUID?,
    val producedBySettlementId: UUID?,
    val createdAt: Instant,
    val lines: List<PostingLine>,
)

/** A line as requested, before it has an identity. */
data class NewLine(val subLedgerId: UUID, val side: Side, val amount: BigDecimal, val accountRef: String? = null)

object PostingRules {
    /** Σ debit = Σ credit, on at least two lines. `compareTo`, not `equals`: 100.0 and 100.00 must match. */
    fun validateBalanced(lines: List<NewLine>) {
        domainRequire(lines.size >= 2, "INVALID_POSTING") { "A posting needs at least two lines" }
        var debit = BigDecimal.ZERO
        var credit = BigDecimal.ZERO
        for (line in lines) {
            Money.parse(line.amount)
            when (line.side) {
                Side.DEBIT -> debit += line.amount
                Side.CREDIT -> credit += line.amount
            }
        }
        domainRequire(debit.compareTo(credit) == 0, "UNBALANCED_POSTING") {
            "All posting lines must have equal CREDIT { $credit } and DEBIT { $debit } sides"
        }
    }
}

/** Debit adds, credit subtracts — correct because partner suspense sub-ledgers are validated to be liabilities. */
fun PostingLine.signedAmount(): BigDecimal = if (side == Side.DEBIT) amount else amount.negate()

class Calculation(
    val admitted: List<PostingLine>,
    val net: BigDecimal,
    /** net per customer account reference (null reference grouped under ""). */
    val perAccount: Map<String, BigDecimal>,
)

class SettlementCalculator(
    private val aggregationType: AggregationType,
    private val partnerSubLedgerIds: Set<UUID>,
    private val currency: String,
) {
    fun calculate(lines: List<PostingLine>): Calculation {
        val admitted = lines.filter { admits(it.side) }
        admitted.forEach(::recheck)
        val perAccount = linkedMapOf<String, BigDecimal>()
        for (line in admitted) {
            perAccount.merge(line.accountRef ?: "", line.signedAmount(), BigDecimal::add)
        }
        return Calculation(admitted, admitted.fold(BigDecimal.ZERO) { acc, l -> acc + l.signedAmount() }, perAccount)
    }

    private fun admits(side: Side) = when (aggregationType) {
        AggregationType.NETTED -> true
        AggregationType.GROSS_BUY -> side == Side.CREDIT
        AggregationType.GROSS_SELL -> side == Side.DEBIT
    }

    /** The query already filtered these; the domain re-asserts, because silently swallowing a mis-selected line is worse. */
    private fun recheck(line: PostingLine) {
        domainRequire(line.subLedgerId in partnerSubLedgerIds, "MIS_SELECTED_LINE") { "Line ${line.id} is not on a configured partner sub-ledger" }
        domainRequire(line.currency == currency, "MIS_SELECTED_LINE") { "Line ${line.id} has currency ${line.currency}, expected $currency" }
        domainRequire(line.ledgerSettlementId == null, "MIS_SELECTED_LINE") { "Line ${line.id} is already settled" }
    }
}

class CarryoverResult(val settlementAmount: BigDecimal, val carryoverOut: BigDecimal)

object Carryover {
    private val LIMIT = BigDecimal("0.01")

    /**
     * Payments carry two decimals, the ledger six. The remainder is never discarded: it is kept per
     * configuration and added to the next run. Truncation is toward zero — never round up money.
     * GROSS_* runs skip carryover and truncate directly.
     */
    fun apply(net: BigDecimal, carryoverIn: BigDecimal, type: AggregationType): CarryoverResult {
        if (type != AggregationType.NETTED) {
            return CarryoverResult(net.setScale(2, RoundingMode.DOWN).setScale(Money.SCALE), BigDecimal.ZERO.setScale(Money.SCALE))
        }
        val potential = net + carryoverIn
        val settle = potential.setScale(2, RoundingMode.DOWN).setScale(Money.SCALE, RoundingMode.UNNECESSARY)
        val out = (potential - settle).setScale(Money.SCALE)
        check(out.abs() < LIMIT) { "carryover $out must be strictly between -0.01 and 0.01" }
        return CarryoverResult(settle, out)
    }

    /** A gross-sell run moves no money: its entries are made here, the cash leg is executed by the counterparty. */
    fun moneyMovement(settlementAmount: BigDecimal, type: AggregationType): MoneyMovement = when {
        settlementAmount.signum() == 0 -> MoneyMovement.NONE
        settlementAmount.signum() < 0 -> MoneyMovement.ESCROW_TO_PARTNER
        type == AggregationType.GROSS_SELL -> MoneyMovement.NONE
        else -> MoneyMovement.PARTNER_TO_ESCROW
    }
}
