package ledger

import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.plugins.calllogging.CallLogging
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.request.header
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.RoutingCall
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import java.sql.Connection
import java.sql.SQLException
import java.util.UUID

fun main() {
    val db = Db.connect(
        url = System.getenv("DB_URL") ?: "jdbc:postgresql://localhost:5432/ledger",
        user = System.getenv("DB_USER") ?: "ledger",
        password = System.getenv("DB_PASSWORD") ?: "ledger",
    )
    val port = System.getenv("PORT")?.toInt() ?: 8080
    embeddedServer(Netty, port = port, host = "0.0.0.0") { ledgerModule(db) }.start(wait = true)
}

fun Application.ledgerModule(db: Db) {
    val ledger = LedgerService()
    val settlements = SettlementService(db, ledger)

    install(CallLogging)
    install(ContentNegotiation) { json(Json { prettyPrint = true; encodeDefaults = true }) }
    install(StatusPages) {
        fun err(status: HttpStatusCode, code: String, message: String?) = ErrorBody(code, message ?: code) to status

        exception<Throwable> { call, e ->
            val (body, status) = when (e) {
                is DomainException -> err(HttpStatusCode.UnprocessableEntity, e.code, e.message)
                is NotFoundException -> err(HttpStatusCode.NotFound, "NOT_FOUND", e.message)
                is BadRequestException, is SerializationException, is IllegalArgumentException ->
                    err(HttpStatusCode.BadRequest, "BAD_REQUEST", generateSequence<Throwable>(e) { it.cause }.last().message)
                is SQLException -> when (e.sqlState) {
                    "23505" -> err(HttpStatusCode.Conflict, "CONFLICT", "a conflicting record already exists (${e.message?.lineSequence()?.first()})")
                    "23514" -> err(HttpStatusCode.UnprocessableEntity, "CONSTRAINT_VIOLATION", e.message?.lineSequence()?.first())
                    "23503" -> err(HttpStatusCode.UnprocessableEntity, "UNKNOWN_REFERENCE", e.message?.lineSequence()?.first())
                    "40001" -> err(HttpStatusCode.Conflict, "CONCURRENT_UPDATE", "retry the request")
                    else -> { call.application.environment.log.error("db error", e); err(HttpStatusCode.InternalServerError, "INTERNAL", "database error") }
                }
                else -> { call.application.environment.log.error("unhandled", e); err(HttpStatusCode.InternalServerError, "INTERNAL", "internal error") }
            }
            call.respond(status, body)
        }
    }

    suspend fun <T> tx(block: (Connection) -> T): T = withContext(Dispatchers.IO) { db.tx(block = block) }
    suspend fun <T> io(block: () -> T): T = withContext(Dispatchers.IO) { block() }
    fun RoutingCall.id(name: String = "id"): UUID = UUID.fromString(parameters[name])
    fun RoutingCall.idempotencyKey(): String =
        request.header("Idempotency-Key")?.takeIf { it.isNotBlank() && it.length <= 200 }
            ?: throw DomainException("MISSING_IDEMPOTENCY_KEY", "the Idempotency-Key header (1-200 chars) is required on this request")
    fun RoutingCall.limit(): Int = (request.queryParameters["limit"]?.toInt() ?: 100).coerceIn(1, 1000)

    routing {
        get("/health") { call.respond(mapOf("status" to "UP")) }

        route("/general-ledgers") {
            post { val r = call.receive<GeneralLedgerRequest>(); call.respond(HttpStatusCode.Created, tx { ledger.createGeneralLedger(it, r) }) }
            get { call.respond(tx { ledger.listGeneralLedgers(it) }) }
            get("/{id}/balance") { val id = call.id(); call.respond(tx { ledger.generalLedgerBalance(it, id) }) }
        }

        route("/sub-ledgers") {
            post { val r = call.receive<SubLedgerRequest>(); call.respond(HttpStatusCode.Created, tx { ledger.createSubLedger(it, r) }) }
            get { call.respond(tx { ledger.listSubLedgers(it) }) }
            get("/{id}") { val id = call.id(); call.respond(tx { ledger.getSubLedger(it, id) }) }
            get("/{id}/balance") { val id = call.id(); call.respond(tx { ledger.subLedgerBalance(it, id) }) }
            get("/{id}/lines") { val id = call.id(); val n = call.limit(); call.respond(tx { ledger.statement(it, id, n) }) }
        }

        get("/trial-balance") { call.respond(tx { ledger.trialBalance(it) }) }

        route("/postings") {
            // 201 when written, 200 when the Idempotency-Key already produced this posting
            post {
                val key = call.idempotencyKey()
                val r = call.receive<PostingRequest>()
                val res = tx { ledger.post(it, key, r) }
                call.respond(if (res.created) HttpStatusCode.Created else HttpStatusCode.OK, res.posting.view())
            }
            get {
                val sl = call.request.queryParameters["subLedgerId"]?.let(UUID::fromString)
                val n = call.limit()
                call.respond(tx { c -> ledger.listPostings(c, sl, n).map { it.view() } })
            }
            get("/{id}") { val id = call.id(); call.respond(tx { ledger.getPosting(it, id).view() }) }
            post("/{id}/reversal") {
                val key = call.idempotencyKey()
                val id = call.id()
                val res = tx { ledger.reverse(it, id, key) }
                call.respond(if (res.created) HttpStatusCode.Created else HttpStatusCode.OK, res.posting.view())
            }
        }

        route("/settlement-configurations") {
            post { val r = call.receive<SettlementConfigurationRequest>(); call.respond(HttpStatusCode.Created, io { settlements.createConfiguration(r) }) }
            get { call.respond(io { settlements.listConfigurations() }) }
        }

        route("/settlements") {
            post {
                val key = call.idempotencyKey()
                val r = call.receive<SettlementRequest>()
                val res = io { settlements.run(key, r) }
                call.respond(if (res.created) HttpStatusCode.Created else HttpStatusCode.OK, res.settlement)
            }
            get { call.respond(io { settlements.list() }) }
            get("/{id}") { val id = call.id(); call.respond(io { settlements.get(id) }) }
        }
    }
}
