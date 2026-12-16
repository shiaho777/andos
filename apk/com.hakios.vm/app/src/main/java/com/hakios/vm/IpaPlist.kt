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

    private fun xml(text: String): Map<String, String> {
        val source = text.removePrefix("\uFEFF").replace(Regex("""<!DOCTYPE\s+plist\s+PUBLIC\s+"-//Apple//DTD PLIST 1\.0//EN"\s+"https?://www\.apple\.com/DTDs/PropertyList-1\.0\.dtd"\s*>"""), "")
        require("<!DOCTYPE" !in source && "<!ENTITY" !in source)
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

        fun strings(): Map<String, String> {
            require(table in 8 until trailer && offsetSize in 1..8 && refSize in 1..8)
            require(count <= (trailer - table) / offsetSize)
            val dict = offset(top)
            require(number(dict, 1) shr 4 == 13)
            val (start, size) = body(dict)
            require(size <= 4096 && start + 2 * size * refSize <= table)
            fun entry(i: Int) = offset(number(start + i * refSize, refSize))
            val keys = mutableSetOf<String>()
            return buildMap {
                repeat(size) { i ->
                    val field = requireNotNull(string(entry(i)))
                    require(keys.add(field))
                    if (field in fields) string(entry(size + i))?.let { put(field, it) }
                    if (field == CAPABILITIES && requiresMetal(entry(size + i))) put(field, "metal")
                }
            }
        }
    }
}
