package com.hakios.vm

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.nio.ByteBuffer
import java.util.Base64
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream
import org.junit.Assert.*
import org.junit.Test

internal fun testIcon(size: Int = 16, apple: Boolean = true, filter: Int = 0, extra: Int = 0): ByteArray {
    val file = ByteArrayOutputStream()
    val stream = DataOutputStream(file)
    stream.writeLong(0x89504e470d0a1a0aUL.toLong())
    fun chunk(name: String, data: ByteArray) {
        val bytes = name.toByteArray() + data
        stream.writeInt(data.size)
        stream.write(bytes)
        stream.writeInt(CRC32().apply { update(bytes) }.value.toInt())
    }
    if (apple) chunk("CgBI", byteArrayOf(16, 0, 32, 6))
    chunk("IHDR", ByteBuffer.allocate(13).putInt(size).putInt(size).put(8).put(6).array())
    val raw = ByteArrayOutputStream()
    val compressor = Deflater(6, apple)
    DeflaterOutputStream(raw, compressor).use { out ->
        for (y in 0 until size) {
            out.write(if (y == 0) 0 else filter)
            for (x in 0 until size) {
                val factor = when {
                    y == 0 || filter == 0 -> 2
                    filter == 1 && x == 0 -> 2
                    filter == 3 && x == 0 -> 1
                    else -> 0
                }
                for (v in listOf(16, 32, 48, 64)) out.write(v * factor)
            }
        }
        out.write(ByteArray(extra))
    }
    compressor.end()
    val encoded = raw.toByteArray()
    chunk("IDAT", encoded.copyOfRange(0, 4))
    chunk("IDAT", encoded.copyOfRange(4, encoded.size))
    chunk("IEND", ByteArray(0))
    return file.toByteArray()
}

class AppIconTest {
    @Test fun extractsPrimaryFilesWithoutAlternatesAndHonorsPhoneOverrides() {
        val xml = """<plist><dict>
            <key>CFBundleIcons</key><dict>
            <key>CFBundleAlternateIcons</key><dict><key>X</key><dict><key>CFBundleIconFiles</key><array><string>Alt</string></array></dict></dict>
            <key>CFBundlePrimaryIcon</key><dict><key>CFBundleIconFiles</key>
            <array><string>Logo</string><string>Logo</string><string>../Other</string><string>a/b</string><string>Logo2</string></array>
            <key>CFBundleIconName</key><string>Artwork</string></dict></dict>
            <key>CFBundleIconFile</key><string>Classic.png</string>
            <key>CFBundleIcons~iphone</key><dict><key>CFBundlePrimaryIcon</key><dict>
            <key>CFBundleIconFiles</key><array><string>Phone</string></array></dict></dict>
            </dict></plist>"""
        assertEquals(listOf(listOf("Phone"), listOf("Logo", "Logo2", "Artwork"), listOf("Classic.png")),
            IpaPlist.iconFiles(xml.toByteArray()))
        assertTrue(IpaPlist.iconFiles("<!DOCTYPE plist><plist/>".toByteArray()).isEmpty())
    }

    @Test fun readsUnicodeAndNestedIconNamesFromBinaryPlist() {
        val data = Base64.getDecoder().decode("YnBsaXN0MDDRAQJdQ0ZCdW5kbGVJY29uc9IDBAUKXxAWQ0ZCdW5kbGVBbHRlcm5hdGVJY29uc18QE0NGQnVuZGxlUHJpbWFyeUljb27RBgdVT3RoZXLRCAlfEBFDRkJ1bmRsZUljb25GaWxlc6EG0QgLogwNXEFwcEljb242MHg2MGJW/mgHCAsZHjdNUFZZbW9ydYIAAAAAAAABAQAAAAAAAAAOAAAAAAAAAAAAAAAAAAAAhw==")
        assertEquals(listOf(listOf("AppIcon60x60", "图标")), IpaPlist.iconFiles(data))
        assertTrue(IpaPlist.iconFiles(data.copyOf(56)).isEmpty())
    }

    @Test fun restoresPremultipliedBgraWithEveryPngFilterAndSplitChunks() {
        for (filter in 0..4) {
            val bytes = testIcon(filter = filter)
            assertEquals(16, AppIcon.side(bytes))
            assertArrayEquals(IntArray(256) { 0x80bf8040.toInt() }, AppIcon.pixels(bytes))
        }
        assertNull(AppIcon.pixels(testIcon(apple = false)))
    }

    @Test fun rejectsBadChecksumsInvalidFiltersAndOversizedOutput() {
        val bytes = testIcon()
        val bad = listOf(bytes.copyOf(bytes.size - 1), bytes + 0, testIcon(filter = 5), testIcon(extra = 1),
            bytes.clone().apply { this[21] = 0 }, bytes.clone().apply { ByteBuffer.wrap(this).putInt(32, 513) },
            bytes.clone().apply { ByteBuffer.wrap(this).putInt(49, Int.MAX_VALUE) })
        for (data in bad) assertThrows(IllegalArgumentException::class.java) { AppIcon.pixels(data) }
        assertEquals(0, AppIcon.side(ByteArray(AppIcon.MAX_BYTES + 1)))
    }
}
