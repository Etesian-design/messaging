// SPDX-License-Identifier: AGPL-3.0-only
package com.bompotis.etesian.messaging.chat

/** One row of a query's answer. */
interface Row {
    fun long(i: Int): Long
    fun int(i: Int): Int = long(i).toInt()
    fun text(i: Int): String
    fun blob(i: Int): ByteArray?
}

/**
 * The little of SQLite the module uses: Android's own on the phone ([AndroidSql]), another in the tests, so that the
 * queries themselves are tested without a phone. Safe to use from any thread.
 */
interface Sql {
    /** How many rows it changed. */
    fun run(sql: String, vararg args: Any?): Int
    /** The new row's id. */
    fun insert(sql: String, vararg args: Any?): Long
    fun <T> rows(sql: String, vararg args: Any?, row: (Row) -> T): List<T>
    /** All of [block] or nothing of it. */
    fun <T> together(block: () -> T): T
}
