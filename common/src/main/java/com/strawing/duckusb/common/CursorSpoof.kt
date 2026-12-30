package com.strawing.duckusb.common

import android.content.ContentResolver
import android.database.Cursor
import android.database.MatrixCursor
import com.strawing.duckusb.common.Config

object CursorSpoof {

    // The forms SettingsProvider accepts, brackets and double quotes included.
    private val NAME_ARG = Regex("""^\s*\(?\s*name\s*=\s*\?\s*\)?\s*$""", RegexOption.IGNORE_CASE)
    private val NAME_LITERAL = Regex("""^\s*\(?\s*name\s*=\s*['"](.*)['"]\s*\)?\s*$""", RegexOption.IGNORE_CASE)
    private const val QUERY_SELECTION = "android:query-arg-sql-selection"
    private const val QUERY_SELECTION_ARGS = "android:query-arg-sql-selection-args"

    fun keyOf(args: List<Any?>): String? {
        val uriAt = args.indexOfFirst { it is android.net.Uri }
        val uri = args.getOrNull(uriAt) as? android.net.Uri
        uri?.pathSegments?.getOrNull(1)?.let { return it }
        var where: String? = null
        var whereArgs: Array<*>? = null
        val bundle = args.firstOrNull { it is android.os.Bundle } as? android.os.Bundle
        if (bundle != null) {
            where = runCatching { bundle.getString(QUERY_SELECTION) }.getOrNull()
            whereArgs = runCatching { bundle.getStringArray(QUERY_SELECTION_ARGS) }.getOrNull()
        } else if (uriAt >= 0) {
            where = args.getOrNull(uriAt + 2) as? String
            whereArgs = args.getOrNull(uriAt + 3) as? Array<*>
        }
        where ?: return null
        if (NAME_ARG.matches(where)) return whereArgs?.firstOrNull() as? String
        return NAME_LITERAL.matchEntire(where)?.groupValues?.get(1)
    }

    fun projectionAt(args: List<Any?>): Int = args.indexOfFirst { it is android.net.Uri } + 1

    /** The columns plus "name" when a query for every value leaves it out, so its rows can be told apart. */
    fun withName(args: List<Any?>): Array<String>? {
        val at = projectionAt(args)
        val wanted = (if (at > 0) args.getOrNull(at) as? Array<*> else null)?.filterIsInstance<String>() ?: return null
        if ("value" !in wanted || "name" in wanted || keyOf(args) != null) return null
        return (wanted + "name").toTypedArray()
    }

    /** [named]: the app did not ask for the name column, [withName] added it. */
    fun rewrite(
        cursor: Cursor,
        fallbackKey: String?,
        resolver: ContentResolver? = null,
        named: Boolean = false,
        onSpoof: (() -> Unit)? = null,
    ): Cursor? {
        if (cursor.count <= 0 && !named) return null
        val columns = cursor.columnNames ?: return null
        val nameIdx = cursor.getColumnIndex("name")
        val valueIdx = columns.indices.filter { columns[it].equals("value", ignoreCase = true) }
        if (valueIdx.isEmpty()) return null

        val position = cursor.position
        val rows = ArrayList<Array<Any?>>(cursor.count)
        var hit = false
        cursor.moveToPosition(-1)
        while (cursor.moveToNext()) {
            val row = arrayOfNulls<Any?>(columns.size)
            for (i in columns.indices) {
                row[i] = when (cursor.getType(i)) {
                    Cursor.FIELD_TYPE_NULL -> null
                    Cursor.FIELD_TYPE_INTEGER -> cursor.getLong(i)
                    Cursor.FIELD_TYPE_FLOAT -> cursor.getDouble(i)
                    Cursor.FIELD_TYPE_BLOB -> cursor.getBlob(i)
                    else -> cursor.getString(i)
                }
            }
            val name = if (nameIdx >= 0) row[nameIdx] as? String else fallbackKey
            val spoofed = if (name != null) Config.SPOOF_VALUES[name] else null
            if (spoofed != null) {
                for (i in valueIdx) row[i] = spoofed
                hit = true
            }
            rows.add(row)
        }
        cursor.moveToPosition(position)
        if (!hit && !named) return null
        if (hit) onSpoof?.invoke()

        val shown = columns.indices.filter { !named || it != nameIdx }
        val matrix = MatrixCursor(shown.map { columns[it] }.toTypedArray(), rows.size)
        for (row in rows) matrix.addRow(shown.map { row[it] })
        runCatching { cursor.extras?.let { matrix.extras = it } }
        if (resolver != null) {
            runCatching { cursor.notificationUri?.let { matrix.setNotificationUri(resolver, it) } }
        }
        runCatching { cursor.close() }
        return matrix
    }
}
