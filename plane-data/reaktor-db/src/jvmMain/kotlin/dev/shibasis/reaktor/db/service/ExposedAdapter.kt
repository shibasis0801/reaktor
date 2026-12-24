package dev.shibasis.reaktor.db.service

import dev.shibasis.reaktor.core.framework.Adapter
import dev.shibasis.reaktor.service.Environment
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.transactions.transaction

open class ExposedAdapter @JvmOverloads constructor(
    val stageDb: Database,
    val prodDb: Database,
    private val setSearchPathPerTransaction: Boolean = true,
): Adapter<Unit>(Unit) {
    /**
     * The database handle for [environment]. Any code opening its own transaction must resolve
     * through this — a bare `transaction { }` binds to Exposed's environment-blind default.
     */
    fun databaseFor(environment: Environment): Database =
        if (environment == Environment.PROD) prodDb else stageDb

    suspend fun <T> sql(
        environment: Environment,
        statement: () -> T?
    ): Result<T> = try {
        Result.success(jdbcTransaction(databaseFor(environment)) {
            if (setSearchPathPerTransaction) exec("SET search_path TO heimdall, public;")
            val data = statement() ?: throw NullPointerException("Not Found")
            if (data is Throwable) throw data
            data
        })
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Throwable) {
        Result.failure(failure)
    }
}

const val JdbcParallelism = 8

private val dbDispatcher = Dispatchers.IO.limitedParallelism(JdbcParallelism, "reaktor-jdbc")

suspend fun <T> jdbcTransaction(database: Database?, statement: JdbcTransaction.() -> T): T =
    withContext(dbDispatcher) {
        val context = coroutineContext
        transaction(database) {
            context.ensureActive()
            statement().also { context.ensureActive() }
        }
    }
