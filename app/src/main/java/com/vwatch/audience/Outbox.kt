package com.vwatch.audience

import java.io.File
import java.io.FileOutputStream

/**
 * Upload queue on disk. Records wait here until the server confirms them, so
 * nothing is lost when the bag is offline or the app is killed.
 *
 * New records are appended to current.jsonl. The uploader [seal]s that file into a
 * numbered batch, sends it, and deletes it only after the server accepts it. A batch
 * the server refuses as malformed is moved to rejected/ so it cannot block the rest.
 * Each line is "T <json>" for a track or "H <json>" for a health sample.
 *
 * Thread-safe: the analysis thread appends while the upload thread sends.
 */
class Outbox(private val dir: File) {

    private val current = File(dir, "current.jsonl")
    private val rejectedDir = File(dir, "rejected")
    private var seq = 0
    private var pending: Int

    init {
        dir.mkdirs()
        pending = (listOf(current) + batches()).sumOf { lineCount(it) }
    }

    /** Records waiting to be sent. */
    @get:Synchronized
    val pendingRecords: Int get() = pending

    @Synchronized
    fun addTrack(json: String) = append('T', json)

    @Synchronized
    fun addHealth(json: String) = append('H', json)

    private fun append(kind: Char, json: String) {
        require('\n' !in json) { "record must be one line" }
        FileOutputStream(current, true).bufferedWriter().use { it.write("$kind $json\n") }
        pending++
    }

    /** Closes what has been written so far into a batch. Returns every batch, oldest first. */
    @Synchronized
    fun seal(nowMs: Long): List<File> {
        if (current.length() > 0) {
            val batch = File(dir, String.format("batch-%013d-%04d.jsonl", nowMs, seq++ % 10_000))
            if (!current.renameTo(batch)) error("could not seal ${current.name}")
        }
        return batches()
    }

    fun batches(): List<File> =
        dir.listFiles { f -> f.isFile && f.name.startsWith("batch-") }?.sortedBy { it.name } ?: emptyList()

    /** A batch's records, split into tracks and health samples. */
    fun read(batch: File): Pair<List<String>, List<String>> {
        val tracks = ArrayList<String>()
        val health = ArrayList<String>()
        batch.forEachLine { line ->
            when {
                line.startsWith("T ") -> tracks += line.substring(2)
                line.startsWith("H ") -> health += line.substring(2)
            }
        }
        return tracks to health
    }

    /** The server accepted the batch. */
    @Synchronized
    fun done(batch: File) {
        val n = lineCount(batch)
        if (batch.delete()) pending -= n
    }

    /** The server refused the batch as malformed: keep it for inspection, stop resending it. */
    @Synchronized
    fun reject(batch: File) {
        val n = lineCount(batch)
        rejectedDir.mkdirs()
        if (batch.renameTo(File(rejectedDir, batch.name))) pending -= n
    }

    fun rejectedBatches(): Int = rejectedDir.listFiles()?.size ?: 0

    private fun lineCount(f: File): Int = if (f.exists()) f.useLines { it.count { l -> l.isNotBlank() } } else 0
}
