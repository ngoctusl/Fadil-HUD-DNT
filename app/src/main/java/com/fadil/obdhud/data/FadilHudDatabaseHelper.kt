package com.fadil.obdhud.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/**
 * Cơ sở dữ liệu SQLite WAL (Write-Ahead Logging) cục bộ cho Fadil-HUD-DNT.
 * - Lưu bền vững lịch sử chuyến đi (`trip_records`), sổ đổ xăng (`fuel_entries`),
 *   và kho trạng thái quan trọng (`kv_store`: vân giọng nói chủ xe & ký ức trợ lý).
 * - Bật WAL mode giúp giao dịch ghi nguyên tử, chống hỏng dữ liệu tuyệt đối khi tắt khóa điện ACC đột ngột trên ô tô.
 */
class FadilHudDatabaseHelper private constructor(context: Context) :
    SQLiteOpenHelper(context.applicationContext, DB_NAME, null, DB_VERSION) {

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        runCatching { db.enableWriteAheadLogging() }
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $TABLE_TRIPS (
                timestamp_ms INTEGER PRIMARY KEY,
                month_key TEXT NOT NULL,
                date_label TEXT NOT NULL,
                distance_km REAL NOT NULL,
                duration_sec INTEGER NOT NULL,
                fuel_liters REAL NOT NULL,
                fuel_cost_vnd INTEGER NOT NULL,
                peak_ect_c INTEGER,
                eco_score INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_trips_month ON $TABLE_TRIPS(month_key)")

        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $TABLE_FUEL (
                timestamp_ms INTEGER PRIMARY KEY,
                liters REAL NOT NULL,
                total_vnd INTEGER NOT NULL,
                odo_km REAL NOT NULL,
                note TEXT NOT NULL
            )
            """.trimIndent()
        )

        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $TABLE_KV (
                store_key TEXT PRIMARY KEY,
                payload TEXT NOT NULL,
                updated_ms INTEGER NOT NULL
            )
            """.trimIndent()
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        onCreate(db)
    }

    fun getKv(key: String): String? {
        return runCatching {
            readableDatabase.query(
                TABLE_KV,
                arrayOf("payload"),
                "store_key = ?",
                arrayOf(key),
                null,
                null,
                null,
                "1"
            ).use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        }.getOrNull()
    }

    fun putKv(key: String, payload: String) {
        runCatching {
            val cv = ContentValues().apply {
                put("store_key", key)
                put("payload", payload)
                put("updated_ms", System.currentTimeMillis())
            }
            writableDatabase.insertWithOnConflict(
                TABLE_KV,
                null,
                cv,
                SQLiteDatabase.CONFLICT_REPLACE
            )
        }
    }

    companion object {
        private const val DB_NAME = "fadil_hud_dnt.db"
        private const val DB_VERSION = 2

        const val TABLE_TRIPS = "trip_records"
        const val TABLE_FUEL = "fuel_entries"
        const val TABLE_KV = "kv_store"

        @Volatile
        private var instance: FadilHudDatabaseHelper? = null

        fun getInstance(context: Context): FadilHudDatabaseHelper {
            return instance ?: synchronized(this) {
                instance ?: FadilHudDatabaseHelper(context.applicationContext).also { instance = it }
            }
        }
    }
}
