package com.seedlessds.app.emu

import android.content.Context
import android.net.Uri
import android.system.Os
import java.io.File
import java.security.MessageDigest
import java.util.Locale
import java.util.zip.ZipInputStream

internal object FilterImport {
    private const val MAX_BYTES = 16 * 1024 * 1024
    private const val MAX_FILE_BYTES = 4 * 1024 * 1024
    private const val MAX_FILES = 96
    private val textureTag = Regex("<texture:(\\d+)>")
    private val samplerKey = Regex("sampler:[A-Za-z_][A-Za-z_0-9]{0,30}")
    private val textTags = setOf("header", "vheader", "fheader")
    private val textureFields = setOf("input", "width", "height", "format", "internalformat", "type",
        "min_filter", "mag_filter")

    private fun root(context: Context) = File(EmuAssets.systemDir(context), "shaders/custom")

    fun installed(context: Context): List<Pair<String, String>> =
        root(context).walkTopDown().filter { it.isFile && it.extension == "dfx" }.map {
            "custom/" + it.relativeTo(root(context)).invariantSeparatorsPath.removeSuffix(".dfx") to it.nameWithoutExtension
        }.sortedBy { it.second.lowercase(Locale.ROOT) }.toList()

    @Synchronized
    fun install(context: Context, uris: List<Uri>) {
        val files = linkedMapOf<String, ByteArray>()
        var remaining = MAX_BYTES
        fun add(path: String, input: java.io.InputStream) {
            require(safePath(path) && files.size < MAX_FILES && !files.containsKey(path))
            val data = input.readImportBytes(minOf(MAX_FILE_BYTES, remaining))
            files[path] = data
            remaining -= data.size
        }
        require(uris.isNotEmpty() && uris.size <= MAX_FILES)
        for (uri in uris) {
            val name = requireNotNull(context.importFileName(uri))
            require(safePath(name) && '/' !in name)
            requireNotNull(context.contentResolver.openInputStream(uri)).use { input ->
                if (name.endsWith(".zip", true)) {
                    require(uris.size == 1)
                    ZipInputStream(input.buffered()).use { zip ->
                        var count = 0
                        while (true) {
                            val entry = zip.nextEntry ?: break
                            require(++count <= MAX_FILES)
                            val path = entry.name.removeSuffix("/")
                            require(safePath(path))
                            if (entry.isDirectory) {
                                require(zip.read() == -1)
                            } else if (path.startsWith("__MACOSX/") || path.substringAfterLast('/') == ".DS_Store") {
                                remaining -= zip.readImportBytes(minOf(MAX_FILE_BYTES, remaining)).size
                            } else {
                                add(path, zip)
                            }
                            zip.closeEntry()
                        }
                    }
                } else add(name, input)
            }
        }

        prepare(files)
        // The directory name keeps recipe identifiers stable across re-imports.
        val digest = MessageDigest.getInstance("SHA-256")
        for ((name, bytes) in files.toSortedMap()) {
            digest.update(name.toByteArray(Charsets.UTF_8))
            digest.update(0.toByte())
            digest.update(MessageDigest.getInstance("SHA-256").digest(bytes))
        }
        val id = digest.digest().take(16).joinToString("") { "%02x".format(it.toInt() and 255) }
        val root = root(context)
        val installed = File(root, id)
        if (!installed.isDirectory) {
            require(root.mkdirs() || root.isDirectory)
            // Publish all files together after validation. Keep staging out of
            // the directory scanned by the filter picker.
            val stage = File.createTempFile("filter-", ".stage", root.parentFile).let {
                check(it.delete() && it.mkdir())
                it
            }
            try {
                for ((path, bytes) in files) {
                    val out = File(stage, path)
                    out.parentFile?.mkdirs()
                    out.writeBytes(bytes)
                }
                Os.rename(stage.absolutePath, installed.absolutePath)
            } finally {
                stage.deleteRecursively()
            }
        }
    }

    private fun safePath(path: String): Boolean = path.toByteArray(Charsets.UTF_8).size <= 224 &&
        path.split('/').let { parts ->
            parts.size <= 8 && parts.all { it.isNotBlank() && it != "." && it != ".." &&
                it.none { c -> c.isISOControl() || c in "\\:<>=\"*?|%" } }
        }

    internal fun prepare(files: MutableMap<String, ByteArray>): List<String> {
        require(files.keys.all(::safePath))
        // The native loader appends a lowercase .dfx to the selected id.
        for (path in files.keys.filter { it.endsWith(".dfx", true) && !it.endsWith(".dfx") }) {
            val normalized = path.dropLast(4) + ".dfx"
            require(normalized !in files)
            files[normalized] = files.remove(path)!!
        }
        val recipes = files.keys.filter { it.endsWith(".dfx") }.sorted()
        if (recipes.isNotEmpty()) {
            recipes.forEach { path -> validateRecipe(path, files) }
            return recipes
        }
        val source = files.keys.singleOrNull { it.endsWith(".dsd", true) }
        requireNotNull(source)
        val program = validateProgram(files.getValue(source))
        require(Regex("\\bu_texture\\b").containsMatchIn(program))
        val recipe = source.dropLast(4) + ".dfx"
        val fileName = source.substringAfterLast('/')
        files[recipe] = """
            <options>
            textures=1
            </options>
            <texture:0>
            input=framebuffer
            min_filter=GL_NEAREST
            mag_filter=GL_NEAREST
            </texture>
            <pass>
            shader=$fileName
            sampler:u_texture=0
            </pass>

        """.trimIndent().toByteArray(Charsets.UTF_8)
        return listOf(recipe)
    }

    private fun validateProgram(bytes: ByteArray): String {
        val text = bytes.toString(Charsets.ISO_8859_1)
        require('\u0000' !in text && text.contains("<vertex>") && text.contains("</vertex>") &&
            text.contains("<fragment>") && text.contains("</fragment>"))
        return text
    }

    private fun validateRecipe(path: String, files: MutableMap<String, ByteArray>) {
        val parent = path.substringBeforeLast('/', "")
        fun dependency(name: String): ByteArray {
            require(safePath(name))
            return requireNotNull(files[if (parent.isEmpty()) name else "$parent/$name"])
        }

        var section: String? = null
        var textureIndex = -1
        var textureCount = 0
        var passCount = 0
        var includedBytes = 0
        val inputs = mutableMapOf<Int, String>()
        val fields = linkedMapOf<String, String>()
        val normalized = StringBuilder()
        val passOutputs = mutableListOf<Int>()
        for (raw in files.getValue(path).decodeImportText().lineSequence()) {
            require('\u0000' !in raw && raw.toByteArray(Charsets.UTF_8).size < 1023)
            val line = raw.trim()
            val active = section
            if (active == null) {
                if (line.isEmpty() || line.startsWith("//") || line.all { it == '=' }) continue
                val texture = textureTag.matchEntire(line)
                textureIndex = texture?.groupValues?.get(1)?.toIntOrNull() ?: -1
                section = when {
                    texture != null -> "texture"
                    line in listOf("<options>", "<header>", "<vheader>", "<fheader>", "<include>", "<pass>") ->
                        line.drop(1).dropLast(1)
                    else -> throw IllegalArgumentException("Unknown filter section")
                }
                fields.clear()
                normalized.appendLine(line)
            } else if (line == "</$active>") {
                when (active) {
                    "options" -> {
                        require(textureCount == 0)
                        textureCount = requireNotNull(fields["textures"]?.toIntOrNull())
                        require(textureCount in 1..16)
                    }
                    "texture" -> {
                        require(textureIndex in 0 until textureCount && textureIndex !in inputs)
                        val input = fields.getValue("input")
                        inputs[textureIndex] = input
                        if (input != "framebuffer" && input != "null") {
                            val w = fields.getValue("width").toInt()
                            val h = fields.getValue("height").toInt()
                            val channels = when (fields["format"] ?: "GL_RGBA") {
                                "GL_RGBA" -> 4
                                "GL_RGB" -> 3
                                "GL_LUMINANCE_ALPHA" -> 2
                                "GL_LUMINANCE", "GL_ALPHA" -> 1
                                else -> throw IllegalArgumentException("Unknown raw texture format")
                            }
                            require(w in 1..2048 && h in 1..2048)
                            require((fields["type"] ?: "GL_UNSIGNED_BYTE") == "GL_UNSIGNED_BYTE")
                            // GLES uses 4-byte unpack alignment for uploaded rows.
                            val row = w * channels
                            require(dependency(input).size >= ((row + 3) and -4) * (h - 1) + row)
                        }
                    }
                    "include" -> {
                        val source = dependency(fields.getValue("file"))
                        require(0.toByte() !in source)
                        includedBytes += source.size
                        require(includedBytes <= MAX_BYTES)
                    }
                    "pass" -> {
                        require(inputs.size == textureCount && textureCount > 0 && ++passCount <= 16)
                        val source = fields.getValue("shader")
                        require(source.endsWith(".dsd", true))
                        validateProgram(dependency(source))
                        val samplers = fields.filterKeys { it.startsWith("sampler:") }.values.map { it.toInt() }
                        require(samplers.size in 1..8 && samplers.all { it in 0 until textureCount })
                        fields["output"]?.let { value ->
                            val parts = value.split(':').map { it.toInt() }
                            require(parts.size == 2 && parts[0] in 0 until textureCount && parts[1] in 1..4)
                            require(inputs[parts[0]] == "null" && parts[0] !in samplers)
                            passOutputs.add(parts[0])
                        }
                    }
                }
                normalized.appendLine(line)
                section = null
            } else if (active in textTags) {
                require(!raw.contains("</$active>"))
                normalized.appendLine(raw)
            } else if (line.isNotEmpty() && !line.startsWith("//")) {
                val key = line.substringBefore('=')
                // Some bundled recipes use this spelling for a disabled shader line.
                if (active == "pass" && key == "s_hader") continue
                val value = line.substringAfter('=', "")
                val allowed = when (active) {
                    "options" -> key == "name" || key == "textures"
                    "texture" -> key in textureFields
                    "include" -> key == "file"
                    "pass" -> key == "shader" || key == "output" || samplerKey.matches(key)
                    else -> false
                }
                require(allowed && value.isNotEmpty() && value == value.trim() && key !in fields)
                // Native recipe keys are matched as substrings inside lines.
                require('=' !in value && '<' !in value && '>' !in value)
                fields[key] = value
                normalized.appendLine(line)
            }
        }
        require(section == null && passCount > 0 && inputs.size == textureCount)
        require(inputs.filterValues { it == "null" }.keys.all { it in passOutputs })
        files[path] = normalized.toString().toByteArray(Charsets.UTF_8)
    }
}
