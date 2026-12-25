// SPDX-License-Identifier: AGPL-3.0-only
package com.bompotis.etesian.messaging.chat

import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.database.sqlite.SQLiteProgram

/** A database file of the app, made by [make]. */
class AndroidSql(ctx: Context, file: String, private val make: List<String>) : Sql {
    private val helper = object : SQLiteOpenHelper(ctx, file, null, 1) {
        override fun onCreate(d: SQLiteDatabase) = make.forEach { d.execSQL(it) }
        override fun onUpgrade(d: SQLiteDatabase, from: Int, to: Int) {}
    }
    private val db get() = helper.writableDatabase

    private fun bind(p: SQLiteProgram, args: Array<out Any?>) = args.forEachIndexed { i, a ->
        when (a) {
            null -> p.bindNull(i + 1)
            is ByteArray -> p.bindBlob(i + 1, a)
            is Boolean -> p.bindLong(i + 1, if (a) 1 else 0)
            is Number -> p.bindLong(i + 1, a.toLong())
            else -> p.bindString(i + 1, a.toString())
        }
    }

    override fun run(sql: String, vararg args: Any?): Int = db.compileStatement(sql).use { bind(it, args); it.executeUpdateDelete() }
    override fun insert(sql: String, vararg args: Any?): Long = db.compileStatement(sql).use { bind(it, args); it.executeInsert() }

    override fun <T> rows(sql: String, vararg args: Any?, row: (Row) -> T): List<T> =
        db.rawQueryWithFactory({ _, driver, table, q -> bind(q, args); android.database.sqlite.SQLiteCursor(driver, table, q) }, sql, null, "")
            .use { c -> val r = CursorRow(c); buildList { while (c.moveToNext()) add(row(r)) } }

    override fun <T> together(block: () -> T): T {
        val d = db
        d.beginTransaction()
        try { return block().also { d.setTransactionSuccessful() } } finally { d.endTransaction() }
    }

    private class CursorRow(private val c: Cursor) : Row {
        override fun long(i: Int) = c.getLong(i)
        override fun text(i: Int) = c.getString(i).orEmpty()
        override fun blob(i: Int): ByteArray? = c.getBlob(i)
    }
}
