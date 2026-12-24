package dev.shibasis.reaktor.db.sql

import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper

/**
 * Leaves corrupt-file replacement to the framework and notifies [onUnreadable] afterwards so the
 * app can distinguish recovery from a fresh install.
 */
class ReaktorSqliteHelper(
    version: Int,
    private val onUnreadable: () -> Unit = {},
) : SupportSQLiteOpenHelper.Callback(version) {
    override fun onConfigure(db: SupportSQLiteDatabase) {
        if (!db.isReadOnly) {
            db.enableWriteAheadLogging()
            db.execSQL("PRAGMA synchronous = NORMAL")
        }
    }

    override fun onCorruption(db: SupportSQLiteDatabase) {
        super.onCorruption(db)
        onUnreadable()
    }

    override fun onCreate(db: SupportSQLiteDatabase) = Unit

    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
}
