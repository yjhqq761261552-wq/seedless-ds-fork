package com.seedlessds.app.emu

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.ByteBuffer

internal fun Context.importFileName(uri: Uri): String? =
    contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
        ?.use { if (it.moveToFirst()) it.getString(0) else null }

internal fun InputStream.readImportBytes(limit: Int): ByteArray {
    val output = ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    while (true) {
        val count = read(buffer)
        if (count < 0) return output.toByteArray()
        require(count <= limit - output.size())
        output.write(buffer, 0, count)
    }
}

internal fun ByteArray.decodeImportText(): String = Charsets.UTF_8.newDecoder()
    .decode(ByteBuffer.wrap(this)).toString().removePrefix("\uFEFF")
