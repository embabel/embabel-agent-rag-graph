/*
 * Copyright 2024-2026 Embabel Pty Ltd.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.embabel.agent.rag.graph.test

import org.sqlite.Function
import org.sqlite.SQLiteConnection
import java.lang.reflect.InvocationHandler
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.Statement
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import javax.sql.DataSource

/**
 * A data source that hands out [delegate]'s connections and, while [recording], keeps each statement run on them: its
 * SQL and the values bound to its parameters. Drivine compiles each read and write to SQL on its connection, so this
 * sees the store's statements as the database gets them, whichever way the store asked (object manager, Cypher, SQL).
 *
 * Drivine's writes on SQLite run their statements from inside SQL functions it registers on each connection
 * (`drivine_write`, `drivine_delete`, ...), on the driver's connection rather than the pool's. Those functions are
 * registered again on each connection, over a watched one ([SQL_FUNCTIONS]), so their statements are kept too, marked
 * [Ran.nested]. What SQLite does inside a statement of its own accord, as a foreign key's cascade, is not seen.
 */
class StatementCapturingDataSource(private val delegate: DataSource) : DataSource by delegate, AutoCloseable {

    /** A statement as it was run: its SQL, and its parameters by their 1-based position. */
    data class Ran(val sql: String, val parameters: Map<Int, Any?>, val nested: Boolean = false)

    @Volatile
    var recording: Boolean = false

    private val ran = ConcurrentLinkedQueue<Ran>()

    /** What was run while recording, in order. */
    val statements: List<Ran> get() = ran.toList()

    fun clear() = ran.clear()

    /** A connection of [delegate]'s that is not watched: for asking the database about what was run. */
    fun unwatchedConnection(): Connection = delegate.connection

    override fun getConnection(): Connection = watched(withWatchedFunctions(delegate.connection), nested = false)

    override fun getConnection(username: String?, password: String?): Connection =
        watched(withWatchedFunctions(delegate.getConnection(username, password)), nested = false)

    /** The driver's connections whose SQL functions run their statements on a watched connection. */
    private val watchedDrivers: MutableSet<SQLiteConnection> = Collections.newSetFromMap(WeakHashMap())

    private fun withWatchedFunctions(connection: Connection): Connection = connection.also {
        val driver = connection.unwrap(SQLiteConnection::class.java)
        synchronized(watchedDrivers) {
            if (watchedDrivers.add(driver)) {
                val watchedDriver = watched(driver, nested = true)
                SQL_FUNCTIONS.forEach { (className, constant, arguments) ->
                    val name = Class.forName(FUNCTIONS).getField(constant).get(null) as String
                    val function = Class.forName(className).getDeclaredConstructor(Connection::class.java).newInstance(watchedDriver)
                    Function.create(driver, name, function as Function, arguments, 0)
                }
            }
        }
    }

    override fun close() {
        (delegate as? AutoCloseable)?.close()
    }

    private fun record(sql: String, parameters: Map<Int, Any?>, nested: Boolean) {
        if (recording) ran.add(Ran(sql, parameters.toMap(), nested))
    }

    private fun watched(connection: Connection, nested: Boolean): Connection = proxy(Connection::class.java) { method, args ->
        val result = invoke(connection, method, args)
        when {
            method.name == "prepareStatement" && result is PreparedStatement -> preparedWatched(result, args!![0] as String, nested)
            method.name == "createStatement" && result is Statement -> statementWatched(result, nested)
            else -> result
        }
    }

    private fun preparedWatched(statement: PreparedStatement, sql: String, nested: Boolean): PreparedStatement {
        val bound = sortedMapOf<Int, Any?>()
        return proxy(PreparedStatement::class.java) { method, args ->
            when {
                method.name == "clearParameters" -> bound.clear()
                method.name.startsWith("set") && args != null && args.size >= 2 && args[0] is Int ->
                    bound[args[0] as Int] = if (method.name == "setNull") null else args[1]
                method.name in EXECUTIONS && args.isNullOrEmpty() -> record(sql, bound, nested)
                method.name == "addBatch" && args.isNullOrEmpty() -> record(sql, bound, nested)
            }
            invoke(statement, method, args)
        }
    }

    private fun statementWatched(statement: Statement, nested: Boolean): Statement = proxy(Statement::class.java) { method, args ->
        if ((method.name in EXECUTIONS || method.name == "addBatch") && args?.firstOrNull() is String) {
            record(args[0] as String, emptyMap(), nested)
        }
        invoke(statement, method, args)
    }

    private fun invoke(target: Any, method: Method, args: Array<out Any?>?): Any? = try {
        method.invoke(target, *(args ?: emptyArray()))
    } catch (e: InvocationTargetException) {
        throw e.targetException
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> proxy(type: Class<T>, handle: (Method, Array<out Any?>?) -> Any?): T =
        Proxy.newProxyInstance(type.classLoader, arrayOf(type), InvocationHandler { _, method, args -> handle(method, args) }) as T

    private companion object {
        val EXECUTIONS = setOf("execute", "executeQuery", "executeUpdate", "executeLargeUpdate")

        /** Where Drivine keeps the names of its SQLite functions. */
        const val FUNCTIONS = "org.drivine.backend.sqlite.SqliteFunctions"

        /** Drivine's SQLite functions that run statements on their connection: the class, the constant naming it, its arity. */
        val SQL_FUNCTIONS = listOf(
            Triple("org.drivine.backend.sqlite.SqliteWriteFunction", "WRITE", 6),
            Triple("org.drivine.backend.sqlite.SqliteDeleteFunction", "DELETE", 2),
            Triple("org.drivine.backend.sqlite.SqliteLowerCopiesFunction", "LOWER_COPIES", 4),
            Triple("org.drivine.backend.sqlite.SqliteCypherFunction", "CYPHER", 2),
        )
    }
}
