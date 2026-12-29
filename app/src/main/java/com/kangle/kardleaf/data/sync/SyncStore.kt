package com.kangle.kardleaf.data.sync

import android.util.AtomicFile
import android.database.sqlite.SQLiteDatabase
import com.google.gson.JsonParser
import java.io.File

// The engine only mutates records via put/remove/clear and serializes concurrent puts.
internal class PendingRecords(private val rows: MutableMap<String, SyncRecord>) : MutableMap<String, SyncRecord> by rows {
    val dirty = linkedSetOf<String>()
    override fun put(key: String, value: SyncRecord): SyncRecord? = rows.put(key, value).also {
        if (it != value) dirty.add(key)
    }
    override fun remove(key: String): SyncRecord? = rows.remove(key)?.also { dirty.add(key) }
    override fun clear() {
        dirty.addAll(rows.keys)
        rows.clear()
    }
}

internal class SyncStore(base: File, id: String) : java.io.Closeable {
    private val folder = File(base, "sync-engine").also { check(it.isDirectory || it.mkdirs()) }
    private val legacy = File(folder, "$id.json")
    private val backup = File(folder, "$id.json.migrated")
    private val db = SQLiteDatabase.openDatabase(File(folder, "$id.db").path, null,
        SQLiteDatabase.CREATE_IF_NECESSARY) { throw java.io.IOException("同步记录损坏") }
    private lateinit var loaded: PendingRecords

    private inline fun transaction(block: () -> Unit) {
        db.beginTransaction()
        try {
            block()
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    fun read(): PendingRecords {
        if (db.version == 0) {
            check(!backup.exists()) { "同步记录不完整" }
            val old = if (legacy.exists() || File(legacy.path + ".bak").exists()) {
                decodeRecords(AtomicFile(legacy).openRead().bufferedReader().use { it.readText() })
            } else emptyMap()
            // Schema, all rows and the migration marker commit together. Never fall back to
            // an empty map if the legacy file or an existing database cannot be read.
            transaction {
                db.execSQL("CREATE TABLE pairs(path TEXT PRIMARY KEY, local TEXT NOT NULL, remote TEXT NOT NULL, dir INTEGER NOT NULL)")
                update(old, old.keys)
                check(query() == old) { "同步记录写入失败" }
                db.version = 1
            }
        }
        if (db.version == 1) transaction {
            val before = query()
            db.execSQL("ALTER TABLE pairs ADD COLUMN digest TEXT NOT NULL DEFAULT ''")
            db.execSQL("ALTER TABLE pairs ADD COLUMN checked INTEGER NOT NULL DEFAULT 0")
            db.version = 2
            check(query() == before) { "同步记录升级校验失败" }
        }
        check(db.version == 2) { "同步记录不完整" }
        val rows = query()
        if (legacy.exists() && !backup.exists()) check(legacy.renameTo(backup)) { "同步记录写入失败" }
        return PendingRecords(rows).also { loaded = it }
    }

    private fun query(): MutableMap<String, SyncRecord> {
        val rows = linkedMapOf<String, SyncRecord>()
        val extra = if (db.version >= 2) ", digest, checked" else ", '', 0"
        db.rawQuery("SELECT path, local, remote, dir$extra FROM pairs", null).use { cursor ->
            while (cursor.moveToNext()) {
                val row = SyncRecord(cursor.getString(1), cursor.getString(2), cursor.getInt(3) == 1, cursor.getString(4), cursor.getLong(5))
                require(row.directory || row.local.isNotBlank() && row.remote.isNotBlank()) { "同步记录不完整" }
                rows[cursor.getString(0)] = row
            }
        }
        return rows
    }

    private fun update(rows: Records, keys: Set<String>) {
        val modern = db.version >= 2
        val values = if (modern) "?,?,?,?,?,?" else "?,?,?,?"
        db.compileStatement("INSERT OR REPLACE INTO pairs VALUES($values)").use { insert ->
            db.compileStatement("DELETE FROM pairs WHERE path=?").use { delete ->
                for (key in keys) {
                    val row = rows[key]
                    if (row == null) {
                        delete.bindString(1, key)
                        delete.execute()
                    } else {
                        insert.bindString(1, key)
                        insert.bindString(2, row.local)
                        insert.bindString(3, row.remote)
                        insert.bindLong(4, if (row.directory) 1L else 0L)
                        if (modern) {
                            insert.bindString(5, row.hash)
                            insert.bindLong(6, row.checkedAt)
                        }
                        insert.execute()
                    }
                }
            }
        }
    }

    fun write(records: Records) {
        check(records === loaded)
        if (loaded.dirty.isEmpty()) return
        transaction { update(loaded, loaded.dirty) }
        loaded.dirty.clear()
    }

    override fun close() = db.close()
}

internal fun decodeRecords(json: String): MutableMap<String, SyncRecord> {
    val result = linkedMapOf<String, SyncRecord>()
    for ((path, node) in JsonParser.parseString(json).asJsonObject.entrySet()) {
        SyncPaths.validate(path)
        val data = node.asJsonObject
        val record = SyncRecord(data.get("local").asString, data.get("remote").asString, data.get("isDir").asBoolean)
        require(record.directory || record.local.isNotBlank() && record.remote.isNotBlank()) { "同步记录不完整" }
        result[path] = record
    }
    return result
}

internal fun writeSyncAtomic(file: File, text: String) {
    check(file.parentFile?.let { it.isDirectory || it.mkdirs() } == true) { "无法创建同步状态目录" }
    val atomic = AtomicFile(file)
    val output = atomic.startWrite()
    try {
        output.write(text.toByteArray(Charsets.UTF_8))
        atomic.finishWrite(output)
    } catch (error: Exception) {
        atomic.failWrite(output)
        throw error
    }
    check(atomic.openRead().bufferedReader().use { it.readText() } == text) { "同步记录写入失败" }
}
