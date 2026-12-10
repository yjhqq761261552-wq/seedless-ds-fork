package com.seedlessds.app.emu

import android.content.Context
import android.net.Uri
import android.system.Os
import com.seedlessds.app.control.RuntimeControl
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

internal object CheatImport {
    private const val MAX_TEXT_BYTES = 512 * 1024
    private const val MAX_DATABASE_BYTES = 64 * 1024 * 1024
    private const val MAX_CODES = 128
    private const val MAX_WORDS = 8192
    private const val INDEX_START = 0x100
    private const val INDEX_ENTRY_SIZE = 16
    private const val FOLDER_FLAG = 0x10000000
    private val arLine = Regex("([0-9a-fA-F]{8})[ \\t]+([0-9a-fA-F]{8})")
    private val heading = Regex("\\[([^\\[\\]]+)\\][+-]?")

    data class Code(val name: String, val words: IntArray)

    fun readCodes(context: Context, uri: Uri): List<Code> {
        val name = context.importFileName(uri)?.substringBeforeLast('.')?.trim().orEmpty()
        val data = requireNotNull(context.contentResolver.openInputStream(uri)).use {
            it.readImportBytes(MAX_TEXT_BYTES)
        }
        return parseCodes(data.decodeImportText(), name.ifBlank { "Action Replay" })
    }

    fun parseCodes(text: String, fallbackName: String): List<Code> = buildList {
        var name = fallbackName
        var hasHeading = false
        val words = ArrayList<Int>()
        fun finishCode() {
            require(words.isNotEmpty() && size < MAX_CODES)
            // The native writer persists the title in a 256-byte line. JNI
            // encodes supplementary characters as two three-byte units.
            require(name.isNotBlank() && name.none { it.isISOControl() || it == '[' || it == ']' })
            val nativeBytes = name.fold(0) { count, c ->
                count + when {
                    c.code < 0x80 -> 1
                    c.code < 0x800 -> 2
                    else -> 3
                }
            }
            require(nativeBytes <= 240)
            add(Code(name, words.toIntArray()))
            words.clear()
        }
        for (raw in text.lineSequence()) {
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith('#') || line.startsWith("//") || line.startsWith(';')) continue
            val title = heading.matchEntire(line)
            if (title != null) {
                if (hasHeading || words.isNotEmpty()) finishCode()
                name = title.groupValues[1].trim()
                hasHeading = true
            } else {
                val match = requireNotNull(arLine.matchEntire(line))
                require(words.size < MAX_WORDS)
                words.add(match.groupValues[1].toUInt(16).toInt())
                words.add(match.groupValues[2].toUInt(16).toInt())
            }
        }
        finishCode()
    }

    fun databaseFile(context: Context): File =
        File(EmuAssets.systemDir(context), "user/${EmuAssets.IMPORTED_CHEAT_DB}")

    suspend fun installDatabase(context: Context, uri: Uri) = withContext(Dispatchers.IO) {
        val content = requireNotNull(context.contentResolver.openInputStream(uri)).use {
            it.readImportBytes(MAX_DATABASE_BYTES)
        }
        validateAndDisableDatabaseCodes(content)

        val target = databaseFile(context)
        val parent = requireNotNull(target.parentFile)
        check(parent.mkdirs() || parent.isDirectory)
        val stage = File.createTempFile("cheats-", ".stage", parent)
        try {
            stage.outputStream().use {
                it.write(content)
                it.fd.sync()
            }
            // Serialize publication with the activity that starts the core.
            withContext(Dispatchers.Main) {
                check(!RuntimeControl.running)
                Os.rename(stage.absolutePath, target.absolutePath)
            }
        } finally {
            stage.delete()
        }
    }
    // Check the R4 index and every record before the native reader sees it.
    // The native engine stores each action's enable state in its descriptor.
    internal fun validateAndDisableDatabaseCodes(bytes: ByteArray) {
        require(bytes.size >= INDEX_START + 2 * INDEX_ENTRY_SIZE)
        require(bytes.copyOfRange(0, 12).contentEquals("R4 CheatCode".toByteArray(Charsets.US_ASCII)))
        val data = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val offsets = ArrayList<Int>()
        var index = INDEX_START
        var previousOffset = 0
        while (true) {
            require(index <= bytes.size - INDEX_ENTRY_SIZE)
            val offset = data.getLong(index + 8)
            index += INDEX_ENTRY_SIZE
            if (offset == 0L) break
            require(offset in index.toLong() until bytes.size.toLong() && offset > previousOffset)
            previousOffset = offset.toInt()
            offsets.add(previousOffset)
        }
        require(offsets.isNotEmpty() && offsets.first() >= index)

        fun nextString(start: Int, limit: Int): Int {
            for (p in start until limit) if (bytes[p] == 0.toByte()) return p + 1
            throw IllegalArgumentException("Unterminated R4 record")
        }
        for (game in offsets.indices) {
            val start = offsets[game]
            val end = offsets.getOrElse(game + 1) { bytes.size }
            val header = start + ((nextString(start, end) - start + 3) and -4)
            require(header <= end - 0x24)
            val count = data.getInt(header) and 0x0fffffff
            var cursor = header + 0x24
            require(count <= (end - cursor) / 8 && count <= 32768)
            repeat(count) {
                require(cursor <= end - 4)
                val descriptor = data.getInt(cursor)
                val words = descriptor and 0x00ffffff
                val folder = descriptor and FOLDER_FLAG != 0
                val recordEnd = if (folder) end else (cursor.toLong() + 4L + 4L * words)
                    .also { require(it <= end) }.toInt()
                val nameEnd = nextString(cursor + 4, recordEnd)
                val noteEnd = nextString(nameEnd, recordEnd)
                val body = cursor + 4 + ((noteEnd - cursor - 4 + 3) and -4)
                require(body <= recordEnd)
                if (folder) {
                    cursor = body
                } else {
                    require(body <= recordEnd - 4)
                    val codeWords = data.getInt(body)
                    require(codeWords >= 0 && codeWords <= (recordEnd - body - 4) / 4)
                    bytes[cursor + 3] = 0
                    cursor = recordEnd
                }
            }
        }
    }
}
