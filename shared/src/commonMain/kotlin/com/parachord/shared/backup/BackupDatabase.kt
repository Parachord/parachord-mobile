package com.parachord.shared.backup

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlCursor
import app.cash.sqldelight.db.SqlDriver
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** One database column, as SQLite itself describes it. */
internal data class DbColumn(val name: String, val declaredType: String) {
    private val upper: String get() = declaredType.uppercase()
    val isWhole: Boolean get() = upper.contains("INT") || upper.contains("BOOL")
    val isDecimal: Boolean get() = upper.contains("REAL") || upper.contains("FLOA") || upper.contains("DOUB")
}

/** A page of one table: its column names and the rows, in the same order. */
internal data class DbPage(val table: String, val columns: List<String>, val rows: List<List<Any?>>)

/**
 * Reads and writes the database without knowing its tables.
 *
 * A logical dump (rows, not the file) keeps the backup readable and lets a
 * restore land on a different app version: the target's own columns are what
 * an insert names, so a column added since the backup simply takes its
 * default, and a column the backup carries that this version doesn't know is
 * dropped. Nothing here relies on a table list in code — `sqlite_master` is
 * the list, so a table added later is carried without touching this file.
 */
internal object BackupDatabase {

    fun tables(driver: SqlDriver): List<String> = driver.executeQuery(
        identifier = null,
        sql = "SELECT name FROM sqlite_master WHERE type = 'table' " +
            "AND name NOT LIKE 'sqlite_%' AND name != 'android_metadata' ORDER BY name",
        mapper = { cursor ->
            val names = mutableListOf<String>()
            while (cursor.next().value) {
                cursor.getString(0)?.let { names.add(it) }
            }
            QueryResult.Value(names)
        },
        parameters = 0,
    ).value

    fun columns(driver: SqlDriver, table: String): List<DbColumn> = driver.executeQuery(
        identifier = null,
        sql = "PRAGMA table_info(\"$table\")",
        mapper = { cursor ->
            val columns = mutableListOf<DbColumn>()
            while (cursor.next().value) {
                val name = cursor.getString(1) ?: continue
                columns.add(DbColumn(name, cursor.getString(2) ?: ""))
            }
            QueryResult.Value(columns)
        },
        parameters = 0,
    ).value

    fun rowCount(driver: SqlDriver, table: String): Long = driver.executeQuery(
        identifier = null,
        sql = "SELECT COUNT(*) FROM \"$table\"",
        mapper = { cursor ->
            cursor.next()
            QueryResult.Value(cursor.getLong(0) ?: 0L)
        },
        parameters = 0,
    ).value

    /**
     * Reads [table] once and hands over pages of at most [pageRows] rows, so a
     * large library never has to exist in memory as a whole.
     */
    fun dump(
        driver: SqlDriver,
        table: String,
        columns: List<DbColumn>,
        pageRows: Int = BackupFormat.PAGE_ROWS,
        onPage: (DbPage) -> Unit,
    ): Long {
        if (columns.isEmpty()) return 0
        val columnList = columns.joinToString(", ") { "\"${it.name}\"" }
        var total = 0L
        var page = mutableListOf<List<Any?>>()
        driver.executeQuery(
            identifier = null,
            sql = "SELECT $columnList FROM \"$table\"",
            mapper = { cursor ->
                while (cursor.next().value) {
                    val row = ArrayList<Any?>(columns.size)
                    for ((index, column) in columns.withIndex()) {
                        row.add(readValue(cursor, index, column))
                    }
                    page.add(row)
                    total++
                    if (page.size >= pageRows) {
                        onPage(DbPage(table, columns.map { it.name }, page))
                        page = mutableListOf()
                    }
                }
                QueryResult.Unit
            },
            parameters = 0,
        )
        if (page.isNotEmpty()) onPage(DbPage(table, columns.map { it.name }, page))
        return total
    }

    fun clear(driver: SqlDriver, table: String) {
        driver.execute(null, "DELETE FROM \"$table\"", 0)
    }

    /**
     * Inserts one page into [table], naming only the columns both sides know
     * and converting each value to this schema's declared type.
     */
    fun insertPage(driver: SqlDriver, table: String, targetColumns: List<DbColumn>, page: DbPage) {
        if (targetColumns.isEmpty() || page.rows.isEmpty()) return
        val binding = columnBinding(targetColumns, page)
        if (binding.isEmpty()) return
        val names = binding.joinToString(", ") { "\"${it.first.name}\"" }
        val placeholders = binding.joinToString(", ") { "?" }
        val sql = "INSERT OR REPLACE INTO \"$table\" ($names) VALUES ($placeholders)"
        for (row in page.rows) {
            driver.execute(null, sql, binding.size) {
                binding.forEachIndexed { index, (column, source) ->
                    bind(index, column, row.getOrNull(source))
                }
            }
        }
    }

    /**
     * Which of this schema's columns the page can fill, with where each value
     * sits in the page's own column order. A column only one side knows is
     * left to that side: this version's defaults for a column added since the
     * backup, and nothing for one this version no longer has.
     */
    fun columnBinding(targetColumns: List<DbColumn>, page: DbPage): List<Pair<DbColumn, Int>> {
        val sourceIndex = page.columns.withIndex().associate { (index, name) -> name.lowercase() to index }
        return targetColumns.mapNotNull { column ->
            sourceIndex[column.name.lowercase()]?.let { column to it }
        }
    }

    private fun readValue(cursor: SqlCursor, index: Int, column: DbColumn): Any? = when {
        // SQLDelight's typed getters answer 0 for NULL, so NULL-ness is asked
        // of the text form — which is NULL exactly when the value is.
        column.isWhole -> if (cursor.getString(index) == null) null else cursor.getLong(index)
        column.isDecimal -> if (cursor.getString(index) == null) null else cursor.getDouble(index)
        else -> cursor.getString(index)
    }

    private fun app.cash.sqldelight.db.SqlPreparedStatement.bind(
        index: Int,
        column: DbColumn,
        value: Any?,
    ) {
        // There's no `bindNull`; every binder takes a nullable value and
        // stores SQL NULL for it, so the column's own type says which to use.
        when {
            column.isWhole -> bindLong(index, value?.let(::wholeValue))
            column.isDecimal -> bindDouble(index, value?.let(::decimalValue))
            else -> bindString(index, value?.toString())
        }
    }

    private fun wholeValue(value: Any?): Long = when (value) {
        is Long -> value
        is Int -> value.toLong()
        is Boolean -> if (value) 1L else 0L
        is Double -> value.toLong()
        null -> 0L
        else -> value.toString().toLongOrNull() ?: 0L
    }

    private fun decimalValue(value: Any?): Double = when (value) {
        is Double -> value
        is Long -> value.toDouble()
        is Int -> value.toDouble()
        null -> 0.0
        else -> value.toString().toDoubleOrNull() ?: 0.0
    }
}

/** A page on its way in or out of the archive: `{"columns": […], "rows": [[…], …]}`. */
internal object DbPageJson {

    fun encode(page: DbPage, json: Json): ByteArray {
        val root = buildJsonObject {
            put("columns", JsonArray(page.columns.map { JsonPrimitive(it) }))
            put(
                "rows",
                JsonArray(
                    page.rows.map { row -> JsonArray(row.map { toJson(it) }) },
                ),
            )
        }
        return json.encodeToString(JsonObject.serializer(), root).encodeToByteArray()
    }

    fun decode(table: String, bytes: ByteArray, json: Json): DbPage {
        val root = json.parseToJsonElement(bytes.decodeToString()).jsonObject
        val columns = root["columns"]?.jsonArray?.map { it.jsonPrimitive.content } ?: emptyList()
        if (columns.isEmpty()) return DbPage(table, columns, emptyList())
        val rows = root["rows"]?.jsonArray?.map { row ->
            row.jsonArray.map { element -> fromJson(element) }
        } ?: emptyList()
        return DbPage(table, columns, rows)
    }

    private fun toJson(value: Any?): JsonElement = when (value) {
        null -> JsonNull
        is String -> JsonPrimitive(value)
        is Long -> JsonPrimitive(value)
        is Int -> JsonPrimitive(value)
        is Double -> JsonPrimitive(value)
        is Float -> JsonPrimitive(value)
        is Boolean -> JsonPrimitive(value)
        else -> JsonPrimitive(value.toString())
    }

    private fun fromJson(element: JsonElement): Any? {
        if (element is JsonNull) return null
        val primitive = element.jsonPrimitive
        if (primitive.isString) return primitive.content
        // Numbers keep their integer-ness: a whole literal stays a Long (and
        // comes back exact), anything with a fraction or an exponent is a
        // Double.
        val text = primitive.content
        val looksWhole = text.none { it == '.' || it == 'e' || it == 'E' }
        return if (looksWhole) text.toLongOrNull() ?: text.toDoubleOrNull() ?: text
        else text.toDoubleOrNull() ?: text
    }
}
