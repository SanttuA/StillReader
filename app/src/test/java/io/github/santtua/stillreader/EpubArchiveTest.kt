package io.github.santtua.stillreader

import java.io.ByteArrayOutputStream
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EpubArchiveTest {
    private val chapter = "<p>Hello</p>".repeat(500).toByteArray()

    @Test
    fun readsStoredAndDeflatedEntries() {
        val archive = EpubArchive.open(ByteArraySource(zip(
            Triple("mimetype", "application/epub+zip".toByteArray(), true),
            Triple("OEBPS/chapter.xhtml", chapter, false),
            Triple("empty.txt", ByteArray(0), false)
        )))
        assertEquals(3, archive.entries.size)
        assertArrayEquals("application/epub+zip".toByteArray(), archive.read(checkNotNull(archive.find("mimetype")), 100))
        assertArrayEquals(chapter, archive.read(checkNotNull(archive.find("OEBPS/chapter.xhtml")), chapter.size))
        assertEquals(0, archive.read(checkNotNull(archive.find("empty.txt")), 0).size)
        assertNull(archive.find("missing"))
    }

    @Test
    fun enforcesTheEntryLimitBeforeInflating() {
        val archive = EpubArchive.open(ByteArraySource(zip(Triple("big.xhtml", chapter, false))))
        val failure = runCatching { archive.read(0, chapter.size - 1) }.exceptionOrNull()
        assertEquals(EpubRenderProtocol.TOO_LARGE, (failure as EpubException).status)
    }

    @Test
    fun rejectsALyingUncompressedSize() {
        val bytes = zip(Triple("a.xhtml", chapter, false))
        val directory = centralDirectory(bytes)
        // Shrink the declared uncompressed size so inflation produces more than declared.
        writeInt(bytes, directory + 24, chapter.size - 10)
        val archive = EpubArchive.open(ByteArraySource(bytes))
        assertTrue(runCatching { archive.read(0, chapter.size) }.isFailure)
    }

    @Test
    fun rejectsCorruptedDataThroughTheChecksum() {
        val bytes = zip(Triple("a.txt", "stored content".toByteArray(), true))
        val start = 30 + "a.txt".length
        bytes[start] = 'X'.code.toByte()
        val archive = EpubArchive.open(ByteArraySource(bytes))
        assertTrue(runCatching { archive.read(0, 100) }.isFailure)
    }

    @Test
    fun reportsEncryptedEntries() {
        val bytes = zip(Triple("a.txt", "secret".toByteArray(), true))
        val directory = centralDirectory(bytes)
        bytes[directory + 8] = (bytes[directory + 8].toInt() or 1).toByte()
        val archive = EpubArchive.open(ByteArraySource(bytes))
        val failure = runCatching { archive.read(0, 100) }.exceptionOrNull()
        assertEquals(EpubRenderProtocol.ENCRYPTED, (failure as EpubException).status)
    }

    @Test
    fun rejectsMalformedContainers() {
        val valid = zip(Triple("a.txt", "text".toByteArray(), true))
        val candidates = listOf(
            ByteArray(0),
            "%PDF-1.7 not a zip".toByteArray(),
            valid.copyOf(valid.size - 5),
            valid.copyOf().also { writeShort(it, it.size - 22 + 10, 0xffff) },
            valid.copyOf().also { writeInt(it, it.size - 22 + 16, 0xffffffff.toInt()) },
            zip(Triple("dup1", "1".toByteArray(), true), Triple("dup2", "2".toByteArray(), true)).also {
                // Rename the second central directory entry so it duplicates the first.
                val second = String(it, Charsets.ISO_8859_1).lastIndexOf("dup2")
                it[second + 3] = '1'.code.toByte()
            }
        )
        for ((index, candidate) in candidates.withIndex()) {
            val result = runCatching {
                val archive = EpubArchive.open(ByteArraySource(candidate))
                archive.entries.indices.forEach { archive.read(it, 1024) }
            }
            assertTrue("Malformed archive ${index + 1} was accepted", result.isFailure)
        }
    }

    @Test
    fun resolvesOnlyContainedRelativePaths() {
        assertEquals("OEBPS/text/ch1.xhtml", EpubPath.resolve("OEBPS/", "text/ch1.xhtml#start"))
        assertEquals("OEBPS/images/a b.png", EpubPath.resolve("OEBPS/text/", "../images/a%20b.png"))
        assertEquals("cover.jpg", EpubPath.resolve("OEBPS/", "/cover.jpg"))
        assertNull(EpubPath.resolve("OEBPS/", "../../etc/passwd"))
        assertNull(EpubPath.resolve("OEBPS/", "https://example.invalid/a.png"))
        assertNull(EpubPath.resolve("OEBPS/", "#only-fragment"))
        assertNull(EpubPath.resolve("OEBPS/", "bad%zzescape"))
        assertEquals("OEBPS/", EpubPath.directory("OEBPS/content.opf"))
    }

    @Test
    fun sniffsZipContainersAsEpub() {
        assertEquals(DocumentFormat.EPUB, DocumentFormat.sniff(byteArrayOf(0x50, 0x4b, 3, 4), 4))
        assertEquals(DocumentFormat.PDF, DocumentFormat.sniff("%PDF".toByteArray(), 4))
        assertEquals(DocumentFormat.PDF, DocumentFormat.sniff(byteArrayOf(0x50, 0x4b), 2))
    }

    private fun zip(vararg entries: Triple<String, ByteArray, Boolean>): ByteArray {
        val output = ByteArrayOutputStream()
        ZipOutputStream(output).use { zip ->
            for ((name, data, stored) in entries) {
                val entry = ZipEntry(name)
                if (stored) {
                    entry.method = ZipEntry.STORED
                    entry.size = data.size.toLong()
                    entry.compressedSize = data.size.toLong()
                    entry.crc = CRC32().apply { update(data) }.value
                }
                zip.putNextEntry(entry)
                zip.write(data)
                zip.closeEntry()
            }
        }
        return output.toByteArray()
    }

    private fun centralDirectory(bytes: ByteArray): Int {
        val end = bytes.size - 22
        return (bytes[end + 16].toInt() and 0xff) or ((bytes[end + 17].toInt() and 0xff) shl 8) or
            ((bytes[end + 18].toInt() and 0xff) shl 16) or ((bytes[end + 19].toInt() and 0xff) shl 24)
    }

    private fun writeShort(bytes: ByteArray, offset: Int, value: Int) {
        bytes[offset] = value.toByte()
        bytes[offset + 1] = (value shr 8).toByte()
    }

    private fun writeInt(bytes: ByteArray, offset: Int, value: Int) {
        writeShort(bytes, offset, value)
        writeShort(bytes, offset + 2, value shr 16)
    }
}
