package com.hakios.vm

import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.helpers.DefaultHandler
import java.io.StringReader
import java.nio.ByteBuffer
import javax.xml.parsers.SAXParserFactory

internal object IpaPlist {
    const val CAPABILITIES = "UIRequiredDeviceCapabilities"

    private val fields = setOf("CFBundleIdentifier", "CFBundleDisplayName", "CFBundleName",
        "CFBundleShortVersionString", "CFBundleVersion", "CFBundleExecutable", "CFBundlePackageType", "MinimumOSVersion",
        "MCMMetadataIdentifier")

    fun read(data: ByteArray): Map<String, String> = try {
        if (data.size >= 8 && data.decodeToString(0, 8) == "bplist00") Binary(data).strings()
        else xml(data.decodeToString(throwOnInvalidSequence = true))
    } catch (error: Exception) {
        throw IllegalArgumentException("无法读取应用的 Info.plist。", error)
    }

    private fun source(text: String): String {
        val source = text.removePrefix("\uFEFF").replace(Regex("""<!DOCTYPE\s+plist\s+PUBLIC\s+"-//Apple//DTD PLIST 1\.0//EN"\s+"https?://www\.apple\.com/DTDs/PropertyList-1\.0\.dtd"\s*>"""), "")
        require("<!DOCTYPE" !in source && "<!ENTITY" !in source)
        return source
    }

    private fun xml(text: String): Map<String, String> {
        val source = source(text)
        val values = mutableMapOf<String, String>()
        val keys = mutableSetOf<String>()
        val handler = object : DefaultHandler() {
            var depth = 0
            var key: String? = null
            var root = false
            var capabilities: String? = null
            var capabilityKey: String? = null
            val capabilityKeys = mutableSetOf<String>()
            val content = StringBuilder()

            override fun startElement(uri: String?, local: String?, name: String, attributes: Attributes) {
                when (++depth) {
                    1 -> require(name == "plist")
                    2 -> {
                        require(!root && name == "dict")
                        root = true
                    }
                    3 -> {
                        require((name == "key") == (key == null))
                        if (key == CAPABILITIES && (name == "array" || name == "dict")) capabilities = name
                        content.clear()
                    }
                    4 -> if (capabilities != null) {
                        if (capabilities == "dict") require((name == "key") == (capabilityKey == null))
                        content.clear()
                    }
                    else -> require(depth <= 64)
                }
            }

            override fun characters(chars: CharArray, start: Int, length: Int) {
                if (depth == 3 || depth == 4 && capabilities != null) content.append(chars, start, length)
            }

            override fun endElement(uri: String?, local: String?, name: String) {
                if (depth == 4 && capabilities != null) {
                    when {
                        capabilities == "array" -> {
                            if (name == "string" && content.toString() == "metal") values[CAPABILITIES] = "metal"
                        }
                        name == "key" -> capabilityKey = content.toString().also { require(capabilityKeys.add(it)) }
                        else -> {
                            if (capabilityKey == "metal" && name == "true") values[CAPABILITIES] = "metal"
                            capabilityKey = null
                        }
                    }
                }
                if (depth == 3) {
                    require(capabilityKey == null)
                    capabilities = null
                    if (name == "key") {
                        key = content.toString().also { require(keys.add(it)) }
                    } else {
                        val field = checkNotNull(key)
                        if (field in fields && name == "string") values[field] = content.toString()
                        key = null
                    }
                }
                depth--
            }
        }
        SAXParserFactory.newInstance().newSAXParser().parse(InputSource(StringReader(source)), handler)
        require(handler.root && handler.key == null)
        return values
    }

    private val iconGroups = listOf("CFBundleIcons~iphone", "CFBundleIcons", "", "CFBundleIcons~ipad")
    private val iconFields = listOf("CFBundleIconFiles", "CFBundleIconFile", "CFBundleIconName")
    private const val PRIMARY = "CFBundlePrimaryIcon"

    fun iconFiles(data: ByteArray): List<List<String>> = try {
        val groups = mutableMapOf<String, MutableList<String>>()
        fun add(group: String, value: String) {
            if (value.length !in 1..160 || value.any { it == '/' || it == '\\' || it.isISOControl() }) return
            val names = groups.getOrPut(group) { mutableListOf() }
            if (names.size < 32) names.add(value)
        }
        if (data.size >= 8 && data.decodeToString(0, 8) == "bplist00") Binary(data).icons(::add)
        else xmlIcons(source(data.decodeToString(throwOnInvalidSequence = true)), ::add)
        iconGroups.mapNotNull { groups[it]?.distinct() }.distinct()
    } catch (_: Exception) {
        emptyList()
    }

    private fun xmlIcons(text: String, add: (String, String) -> Unit) {
        val handler = object : DefaultHandler() {
            val tags = mutableListOf<String>()
            val keys = Array(6) { "" }
            val content = StringBuilder()

            override fun startElement(uri: String?, local: String?, name: String, attributes: Attributes) {
                require(tags.size < 64)
                tags.add(name)
                content.clear()
                if (tags.size < keys.size) keys[tags.size] = ""
            }

            override fun characters(chars: CharArray, start: Int, length: Int) {
                if (tags.size <= 6 && content.length <= 160) content.append(chars, start, length)
            }

            override fun endElement(uri: String?, local: String?, name: String) {
                val depth = tags.size
                if (name == "key" && depth in 3..5) keys[depth - 1] = content.toString()
                if (name == "string" && depth in 3..6 && tags[0] == "plist" && tags[1] == "dict") {
                    val level = if (tags[depth - 2] == "array") depth - 2 else depth - 1
                    if (keys[level] in iconFields && tags[level - 1] == "dict") {
                        if (level == 2) add("", content.toString())
                        if (level == 4 && tags[2] == "dict" && keys[2] in iconGroups &&
                            keys[2].isNotEmpty() && keys[3] == PRIMARY) add(keys[2], content.toString())
                    }
                }
                tags.removeAt(depth - 1)
                content.clear()
            }
        }
        SAXParserFactory.newInstance().newSAXParser().parse(InputSource(StringReader(text)), handler)
    }

    private class Binary(val bytes: ByteArray) {
        private val trailer = bytes.size - 32
        private val offsetSize = number(trailer + 6, 1)
        private val refSize = number(trailer + 7, 1)
        private val count = number(trailer + 8, 8)
        private val top = number(trailer + 16, 8)
        private val table = number(trailer + 24, 8)

        private fun number(pos: Int, size: Int): Int {
            require(size in 1..8 && pos in 0..bytes.size - size)
            var n = 0L
            repeat(size) { n = (n shl 8) or (bytes[pos + it].toLong() and 255) }
            require(n in 0..Int.MAX_VALUE.toLong())
            return n.toInt()
        }

        private fun offset(index: Int): Int {
            require(index in 0 until count)
            return number(table + index * offsetSize, offsetSize).also { require(it in 8 until table) }
        }

        private fun body(pos: Int): Pair<Int, Int> {
            val length = number(pos, 1) and 15
            if (length < 15) return pos + 1 to length
            val marker = number(pos + 1, 1)
            require(marker in 0x10..0x13)
            val size = 1 shl (marker and 15)
            return pos + 2 + size to number(pos + 2, size)
        }

        private fun string(pos: Int): String? {
            val type = number(pos, 1) shr 4
            if (type !in 5..6) return null
            val (start, length) = body(pos)
            val width = if (type == 6) 2 else 1
            require(length <= 4096 && start + length * width <= table)
            val encoding = if (type == 6) Charsets.UTF_16BE else Charsets.US_ASCII
            return encoding.newDecoder().decode(ByteBuffer.wrap(bytes, start, length * width)).toString()
        }

        private fun requiresMetal(pos: Int): Boolean {
            val type = number(pos, 1) shr 4
            if (type != 10 && type != 13) return false
            val (start, size) = body(pos)
            val slots = if (type == 13) 2 else 1
            require(size <= 4096 && start + slots * size * refSize <= table)
            fun entry(i: Int) = offset(number(start + i * refSize, refSize))
            val keys = mutableSetOf<String>()
            var required = false
            repeat(size) { i ->
                val key = string(entry(i))
                if (type == 13) require(keys.add(requireNotNull(key)))
                if (key == "metal") required = type == 10 || number(entry(size + i), 1) == 9
            }
            return required
        }

        private fun root(): Int {
            require(table in 8 until trailer && offsetSize in 1..8 && refSize in 1..8)
            require(count <= (trailer - table) / offsetSize)
            return offset(top)
        }

        private fun dictionary(dict: Int, field: (String, Int) -> Unit) {
            require(number(dict, 1) shr 4 == 13)
            val (start, size) = body(dict)
            require(size <= 4096 && start + 2 * size * refSize <= table)
            fun entry(i: Int) = offset(number(start + i * refSize, refSize))
            val keys = mutableSetOf<String>()
            repeat(size) { i ->
                val key = requireNotNull(string(entry(i)))
                require(keys.add(key))
                field(key, start + (size + i) * refSize)
            }
        }

        fun icons(add: (String, String) -> Unit) {
            fun value(ref: Int) = offset(number(ref, refSize))
            fun files(group: String, pos: Int) {
                if (number(pos, 1) shr 4 != 10) {
                    string(pos)?.let { add(group, it) }
                    return
                }
                val (start, size) = body(pos)
                require(size <= 4096 && start + size * refSize <= table)
                repeat(minOf(size, 32)) { i -> string(value(start + i * refSize))?.let { add(group, it) } }
            }
            dictionary(root()) { key, ref ->
                if (key in iconFields) files("", value(ref))
                if (key.isNotEmpty() && key in iconGroups) dictionary(value(ref)) { sub, primary ->
                    if (sub == PRIMARY) dictionary(value(primary)) { name, item ->
                        if (name in iconFields) files(key, value(item))
                    }
                }
            }
        }

        fun strings(): Map<String, String> = buildMap {
            dictionary(root()) { field, ref ->
                if (field in fields || field == CAPABILITIES) {
                    val pos = offset(number(ref, refSize))
                    if (field in fields) string(pos)?.let { put(field, it) }
                    if (field == CAPABILITIES && requiresMetal(pos)) put(field, "metal")
                }
            }
        }
    }
}
