package ledger

import java.math.BigDecimal
import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class DomainTest {
    private val a = UUID.randomUUID()
    private val b = UUID.randomUUID()
    private fun d(s: String) = BigDecimal(s)

    @Test
    fun `balanced posting is accepted even when scales differ`() {
        PostingRules.validateBalanced(listOf(NewLine(a, Side.DEBIT, d("100.0")), NewLine(b, Side.CREDIT, d("100.00"))))
    }

    @Test
    fun `unbalanced posting is rejected`() {
        val e = assertFailsWith<DomainException> {
            PostingRules.validateBalanced(listOf(NewLine(a, Side.DEBIT, d("100")), NewLine(b, Side.CREDIT, d("99.99"))))
        }
        assertEquals("UNBALANCED_POSTING", e.code)
    }

    @Test
    fun `single line, negative and sub-micro amounts are rejected`() {
        assertFailsWith<DomainException> { PostingRules.validateBalanced(listOf(NewLine(a, Side.DEBIT, d("1")))) }
        assertFailsWith<DomainException> { Money.parse(d("-1")) }
        assertFailsWith<DomainException> { Money.parse(d("0")) }
        assertFailsWith<DomainException> { Money.parse(d("0.0000001")) }
    }

    private fun line(side: Side, amount: String, ref: String, sub: UUID = a) =
        PostingLine(UUID.randomUUID(), UUID.randomUUID(), sub, UUID.randomUUID(), side, d(amount), "EUR", ref, null, Instant.now())

    @Test
    fun `netting signs by side and groups by account`() {
        val calc = SettlementCalculator(AggregationType.NETTED, setOf(a), "EUR").calculate(
            listOf(line(Side.CREDIT, "100.00", "A"), line(Side.DEBIT, "40.00", "B"), line(Side.CREDIT, "23.456", "C")),
        )
        assertEquals(0, d("-83.456").compareTo(calc.net))
        assertEquals(0, d("-100").compareTo(calc.perAccount.getValue("A")))
        assertEquals(0, d("40").compareTo(calc.perAccount.getValue("B")))
    }

    @Test
    fun `gross modes admit only one side`() {
        val lines = listOf(line(Side.CREDIT, "10", "A"), line(Side.DEBIT, "4", "B"))
        assertEquals(1, SettlementCalculator(AggregationType.GROSS_BUY, setOf(a), "EUR").calculate(lines).admitted.size)
        assertEquals(0, d("4").compareTo(SettlementCalculator(AggregationType.GROSS_SELL, setOf(a), "EUR").calculate(lines).net))
    }

    @Test
    fun `mis-selected lines are refused`() {
        val calc = SettlementCalculator(AggregationType.NETTED, setOf(b), "EUR")
        assertEquals("MIS_SELECTED_LINE", assertFailsWith<DomainException> { calc.calculate(listOf(line(Side.CREDIT, "1", "A"))) }.code)
    }

    @Test
    fun `carryover keeps the sub-cent remainder - worked example`() {
        val first = Carryover.apply(d("123.456"), BigDecimal.ZERO, AggregationType.NETTED)
        assertEquals(0, d("123.45").compareTo(first.settlementAmount))
        assertEquals(0, d("0.006").compareTo(first.carryoverOut))
        val second = Carryover.apply(d("10.005"), first.carryoverOut, AggregationType.NETTED)
        assertEquals(0, d("10.01").compareTo(second.settlementAmount))
        assertEquals(0, d("0.001").compareTo(second.carryoverOut))
    }

    @Test
    fun `carryover truncates toward zero for negative nets`() {
        val r = Carryover.apply(d("-123.456"), BigDecimal.ZERO, AggregationType.NETTED)
        assertEquals(0, d("-123.45").compareTo(r.settlementAmount))
        assertEquals(0, d("-0.006").compareTo(r.carryoverOut))
    }

    @Test
    fun `money movement follows the sign, gross sell moves no cash`() {
        assertEquals(MoneyMovement.ESCROW_TO_PARTNER, Carryover.moneyMovement(d("-1"), AggregationType.NETTED))
        assertEquals(MoneyMovement.PARTNER_TO_ESCROW, Carryover.moneyMovement(d("1"), AggregationType.NETTED))
        assertEquals(MoneyMovement.NONE, Carryover.moneyMovement(d("1"), AggregationType.GROSS_SELL))
        assertEquals(MoneyMovement.NONE, Carryover.moneyMovement(d("0"), AggregationType.NETTED))
    }
}
