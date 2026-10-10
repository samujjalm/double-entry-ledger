@file:UseSerializers(UuidSerializer::class, DecimalSerializer::class, InstantSerializer::class)

package ledger

import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.UseSerializers
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.jsonPrimitive
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

object UuidSerializer : KSerializer<UUID> {
    override val descriptor = PrimitiveSerialDescriptor("UUID", PrimitiveKind.STRING)
    override fun serialize(encoder: Encoder, value: UUID) = encoder.encodeString(value.toString())
    override fun deserialize(decoder: Decoder): UUID = UUID.fromString(decoder.decodeString())
}

/** Money travels as JSON strings ("100.00") so no client ever sees a float. Numbers are accepted on input. */
object DecimalSerializer : KSerializer<BigDecimal> {
    override val descriptor = PrimitiveSerialDescriptor("Decimal", PrimitiveKind.STRING)
    override fun serialize(encoder: Encoder, value: BigDecimal) {
        val trimmed = value.stripTrailingZeros()
        encoder.encodeString((if (trimmed.scale() < 2) trimmed.setScale(2) else trimmed).toPlainString())
    }

    override fun deserialize(decoder: Decoder): BigDecimal =
        BigDecimal((decoder as JsonDecoder).decodeJsonElement().jsonPrimitive.content)
}

object InstantSerializer : KSerializer<Instant> {
    override val descriptor = PrimitiveSerialDescriptor("Instant", PrimitiveKind.STRING)
    override fun serialize(encoder: Encoder, value: Instant) = encoder.encodeString(value.toString())
    override fun deserialize(decoder: Decoder): Instant = Instant.parse(decoder.decodeString())
}

// ───────────── requests ─────────────

@Serializable
data class GeneralLedgerRequest(val code: String, val name: String, val type: AccountType, val currency: String)

@Serializable
data class SubLedgerRequest(val generalLedgerId: UUID, val code: String, val name: String)

@Serializable
data class LineRequest(val subLedgerId: UUID, val side: Side, val amount: BigDecimal, val accountRef: String? = null)

@Serializable
data class PostingRequest(
    val description: String,
    val currency: String,
    val businessProcess: String? = null,
    val lines: List<LineRequest>,
)

@Serializable
data class SettlementConfigurationRequest(
    val name: String,
    val currency: String,
    val aggregationType: AggregationType = AggregationType.NETTED,
    val partnerSuspenseSubLedgerIds: List<UUID>,
    val businessProcesses: List<String> = emptyList(),
    val clientSubLedgerId: UUID,
    val transitSubLedgerId: UUID,
)

@Serializable
data class SettlementRequest(val configurationId: UUID, val from: Instant, val to: Instant)

// ───────────── responses ─────────────

@Serializable
data class GeneralLedgerView(val id: UUID, val code: String, val name: String, val type: AccountType, val currency: String, val normalBalance: Side)

@Serializable
data class SubLedgerView(val id: UUID, val generalLedgerId: UUID, val code: String, val name: String, val type: AccountType, val currency: String)

@Serializable
data class LineView(
    val id: UUID, val subLedgerId: UUID, val generalLedgerId: UUID, val side: Side, val amount: BigDecimal,
    val currency: String, val accountRef: String?, val settlementId: UUID?, val createdAt: Instant,
)

@Serializable
data class PostingView(
    val id: UUID, val description: String, val businessProcess: String?, val currency: String,
    val reversesPostingId: UUID?, val settlementId: UUID?, val createdAt: Instant,
    val totalDebit: BigDecimal, val totalCredit: BigDecimal, val lines: List<LineView>,
)

@Serializable
data class BalanceView(
    val id: UUID, val code: String, val name: String, val type: AccountType, val currency: String,
    val totalDebit: BigDecimal, val totalCredit: BigDecimal,
    /** Always non-negative unless the account is overdrawn against its normal side. */
    val balance: BigDecimal, val normalBalance: Side,
    /** The side the net balance actually sits on. */
    val balanceSide: Side,
)

@Serializable
data class TrialBalanceRow(val currency: String, val totalDebit: BigDecimal, val totalCredit: BigDecimal, val balanced: Boolean)

@Serializable
data class TrialBalanceView(val accounts: List<BalanceView>, val totals: List<TrialBalanceRow>)

@Serializable
data class SettlementConfigurationView(
    val id: UUID, val name: String, val currency: String, val aggregationType: AggregationType,
    val partnerSuspenseSubLedgerIds: List<UUID>, val businessProcesses: List<String>,
    val clientSubLedgerId: UUID, val transitSubLedgerId: UUID, val carryover: BigDecimal,
)

@Serializable
data class SettlementView(
    val id: UUID, val configurationId: UUID, val state: SettlementState, val from: Instant, val to: Instant,
    val netAmount: BigDecimal?, val carryoverIn: BigDecimal?, val settlementAmount: BigDecimal?,
    val carryoverOut: BigDecimal?, val moneyMovement: MoneyMovement?, val linesSettled: Int?,
    val postingIds: List<UUID>, val error: String?, val createdAt: Instant, val completedAt: Instant?,
)

@Serializable
data class ErrorBody(val code: String, val message: String)
