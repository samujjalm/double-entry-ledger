package ledger

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import org.flywaydb.core.Flyway
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.time.Instant
import java.time.OffsetDateTime
import java.util.UUID
import javax.sql.DataSource

class Db(private val ds: DataSource) {
    fun <T> tx(isolation: Int = Connection.TRANSACTION_READ_COMMITTED, block: (Connection) -> T): T =
        ds.connection.use { c ->
            c.autoCommit = false
            c.transactionIsolation = isolation
            try {
                block(c).also { c.commit() }
            } catch (e: Throwable) {
                runCatching { c.rollback() }
                throw e
            }
        }

    companion object {
        fun connect(url: String, user: String, password: String): Db {
            val ds = HikariDataSource(HikariConfig().apply {
                jdbcUrl = url
                username = user
                this.password = password
                maximumPoolSize = 10
                connectionTimeout = 10_000
            })
            Flyway.configure().dataSource(ds).load().migrate()
            return Db(ds)
        }
    }
}

// ───────────── tiny JDBC helpers ─────────────

fun Connection.prepare(sql: String, vararg params: Any?): PreparedStatement =
    prepareStatement(sql).also { st ->
        params.forEachIndexed { i, p ->
            when (p) {
                is Instant -> st.setObject(i + 1, OffsetDateTime.ofInstant(p, java.time.ZoneOffset.UTC))
                is Enum<*> -> st.setString(i + 1, p.name)
                is List<*> -> st.setArray(i + 1, createArrayOf(if (p.firstOrNull() is UUID) "uuid" else "text", p.toTypedArray()))
                else -> st.setObject(i + 1, p)
            }
        }
    }

fun <T> Connection.query(sql: String, vararg params: Any?, map: (ResultSet) -> T): List<T> =
    prepare(sql, *params).use { st ->
        st.executeQuery().use { rs -> buildList { while (rs.next()) add(map(rs)) } }
    }

fun Connection.execute(sql: String, vararg params: Any?): Int = prepare(sql, *params).use { it.executeUpdate() }

fun ResultSet.uuid(col: String): UUID = getObject(col, UUID::class.java)
fun ResultSet.uuidOrNull(col: String): UUID? = getObject(col, UUID::class.java)
fun ResultSet.instant(col: String): Instant = getObject(col, OffsetDateTime::class.java).toInstant()
fun ResultSet.instantOrNull(col: String): Instant? = getObject(col, OffsetDateTime::class.java)?.toInstant()
fun ResultSet.uuidList(col: String): List<UUID> = (getArray(col).array as Array<*>).map { it as UUID }
fun ResultSet.stringList(col: String): List<String> = (getArray(col).array as Array<*>).map { it as String }
