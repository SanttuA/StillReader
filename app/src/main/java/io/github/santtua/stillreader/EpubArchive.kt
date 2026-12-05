package io.github.santtua.stillreader

import java.io.IOException
import java.util.zip.CRC32
import java.util.zip.DataFormatException
import java.util.zip.Inflater

/** Positional reads from an untrusted archive. */
internal interface ByteSource {
    val size: Long
    fun read(position: Long, buffer: ByteArray, offset: Int, length: Int): Int
}

internal class ByteArraySource(private val bytes: ByteArray) : ByteSource {
    override val size: Long get() = bytes.size.toLong()
    override fun read(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
        if (position >= bytes.size) return -1
        val count = minOf(length.toLong(), bytes.size - position).toInt()
        System.arraycopy(bytes, position.toInt(), buffer, offset, count)
        return count
    }
}

internal open class EpubException(val status: Int) : IOException()

/**
 * A bounded ZIP reader for EPUB containers. It reads the central directory only, supports stored and
 * deflated entries, and rejects ZIP64, multi-disk, encrypted, duplicate, and inconsistent entries.
 */
internal class EpubArchive private constructor(
    private val source: ByteSource,
    val entries: List<Entry>,
    private val directoryStart: Long
) {
    class Entry(
        val name: String,
        val method: Int,
        val encrypted: Boolean,
        val crc: Long,
        val compressedSize: Long,
        val size: Long,
        val localOffset: Long
    )

    private val byName: Map<String, Int> = HashMap<String, Int>(entries.size * 2).apply {
        this@EpubArchive.entries.forEachIndexed { index, entry -> if (put(entry.name, index) != null) throw invalid() }
    }

    fun find(name: String): Int? = byName[name]

    /** Inflates and verifies one entry. Throws when it is larger than [limit] bytes. */
    fun read(index: Int, limit: Int): ByteArray {
        val entry = entries[index]
        if (entry.encrypted) throw EpubException(EpubRenderProtocol.ENCRYPTED)
        if (entry.size > limit) throw EpubException(EpubRenderProtocol.TOO_LARGE)
        val header = readFully(entry.localOffset, LOCAL_HEADER)
        if (int32(header, 0) != LOCAL_SIGNATURE) throw invalid()
        val dataStart = entry.localOffset + LOCAL_HEADER + uint16(header, 26) + uint16(header, 28)
        if (dataStart + entry.compressedSize > directoryStart) throw invalid()
        val output = ByteArray(entry.size.toInt())
        when (entry.method) {
            STORED -> {
                if (entry.compressedSize != entry.size) throw invalid()
                readInto(dataStart, output, output.size)
            }
            DEFLATED -> inflate(dataStart, entry.compressedSize, output)
            else -> throw invalid()
        }
        val crc = CRC32().apply { update(output) }.value
        if (crc != entry.crc) throw invalid()
        return output
    }

    private fun inflate(start: Long, compressedSize: Long, output: ByteArray) {
        val inflater = Inflater(true)
        try {
            val chunk = ByteArray(CHUNK)
            var position = start
            var remaining = compressedSize
            var written = 0
            var padded = false
            val overflow = ByteArray(1)
            while (!inflater.finished()) {
                if (inflater.needsDictionary()) throw invalid()
                if (inflater.needsInput()) {
                    if (remaining > 0) {
                        val count = minOf(remaining, CHUNK.toLong()).toInt()
                        readInto(position, chunk, count)
                        position += count
                        remaining -= count
                        inflater.setInput(chunk, 0, count)
                    } else if (!padded) {
                        // Raw deflate can require one dummy byte after the compressed data.
                        padded = true
                        inflater.setInput(ByteArray(1), 0, 1)
                    } else {
                        throw invalid()
                    }
                }
                // Output beyond the declared size means the central directory is wrong.
                if (written == output.size) {
                    if (inflater.inflate(overflow, 0, 1) > 0) throw invalid()
                } else {
                    written += inflater.inflate(output, written, output.size - written)
                }
            }
            if (written != output.size) throw invalid()
        } catch (_: DataFormatException) {
            throw invalid()
        } finally {
            inflater.end()
        }
    }

    private fun readFully(position: Long, length: Int): ByteArray =
        ByteArray(length).also { readInto(position, it, length) }

    private fun readInto(position: Long, buffer: ByteArray, length: Int) =
        readExactly(source, position, buffer, length)

    companion object {
        const val MAX_ENTRIES = 20_000
        private const val MAX_DIRECTORY_BYTES = 8 * 1024 * 1024
        private const val MAX_NAME_BYTES = 1024
        private const val STORED = 0
        private const val DEFLATED = 8
        private const val CHUNK = 16 * 1024
        private const val LOCAL_HEADER = 30
        private const val CENTRAL_HEADER = 46
        private const val END_RECORD = 22
        private const val LOCAL_SIGNATURE = 0x04034b50
        private const val CENTRAL_SIGNATURE = 0x02014b50
        private const val END_SIGNATURE = 0x06054b50

        fun open(source: ByteSource): EpubArchive {
            val size = source.size
            if (size < END_RECORD) throw invalid()
            val tailLength = minOf(size, (END_RECORD + 0xffff).toLong()).toInt()
            val tailStart = size - tailLength
            val tail = ByteArray(tailLength).also { readExactly(source, tailStart, it, tailLength) }
            var end = -1
            for (offset in tailLength - END_RECORD downTo 0) {
                if (int32(tail, offset) == END_SIGNATURE && offset + END_RECORD + uint16(tail, offset + 20) == tailLength) {
                    end = offset
                    break
                }
            }
            if (end < 0) throw invalid()
            val diskEntries = uint16(tail, end + 8)
            val count = uint16(tail, end + 10)
            val directorySize = uint32(tail, end + 12)
            val directoryStart = uint32(tail, end + 16)
            if (uint16(tail, end + 4) != 0 || uint16(tail, end + 6) != 0 || diskEntries != count ||
                count == 0xffff || directorySize == 0xffffffffL || directoryStart == 0xffffffffL ||
                count !in 1..MAX_ENTRIES || directorySize > MAX_DIRECTORY_BYTES ||
                directoryStart + directorySize != tailStart + end
            ) throw invalid()

            val directory = ByteArray(directorySize.toInt()).also {
                readExactly(source, directoryStart, it, it.size)
            }
            var offset = 0
            val entries = ArrayList<Entry>(count)
            repeat(count) {
                if (offset + CENTRAL_HEADER > directory.size || int32(directory, offset) != CENTRAL_SIGNATURE) throw invalid()
                val flags = uint16(directory, offset + 8)
                val method = uint16(directory, offset + 10)
                val crc = uint32(directory, offset + 16)
                val compressed = uint32(directory, offset + 20)
                val uncompressed = uint32(directory, offset + 24)
                val nameLength = uint16(directory, offset + 28)
                val extraLength = uint16(directory, offset + 30)
                val commentLength = uint16(directory, offset + 32)
                val disk = uint16(directory, offset + 34)
                val local = uint32(directory, offset + 42)
                val next = offset + CENTRAL_HEADER + nameLength + extraLength + commentLength
                if (nameLength !in 1..MAX_NAME_BYTES || next > directory.size || disk != 0 ||
                    compressed == 0xffffffffL || uncompressed == 0xffffffffL || local == 0xffffffffL ||
                    local + LOCAL_HEADER + compressed > directoryStart
                ) throw invalid()
                val name = String(directory, offset + CENTRAL_HEADER, nameLength, Charsets.UTF_8)
                if (name.any { it == '\u0000' || it == '\\' }) throw invalid()
                entries += Entry(name, method, flags and 1 != 0, crc, compressed, uncompressed, local)
                offset = next
            }
            if (offset != directory.size) throw invalid()
            return EpubArchive(source, entries, directoryStart)
        }

        private fun readExactly(source: ByteSource, position: Long, buffer: ByteArray, length: Int) {
            if (position < 0 || position + length > source.size) throw invalid()
            var done = 0
            while (done < length) {
                val count = source.read(position + done, buffer, done, length - done)
                if (count <= 0) throw invalid()
                done += count
            }
        }

        private fun invalid() = EpubException(EpubRenderProtocol.UNREADABLE)

        private fun uint16(bytes: ByteArray, offset: Int): Int =
            (bytes[offset].toInt() and 0xff) or ((bytes[offset + 1].toInt() and 0xff) shl 8)

        private fun int32(bytes: ByteArray, offset: Int): Int =
            uint16(bytes, offset) or (uint16(bytes, offset + 2) shl 16)

        private fun uint32(bytes: ByteArray, offset: Int): Long = int32(bytes, offset).toLong() and 0xffffffffL
    }
}

/** Resolves EPUB-relative references to archive entry names without touching any file system. */
internal object EpubPath {
    fun directory(path: String): String = path.substring(0, path.lastIndexOf('/') + 1)

    /** Returns the normalized archive path, or null for external, empty, or escaping references. */
    fun resolve(baseDirectory: String, reference: String): String? {
        val withoutFragment = reference.substringBefore('#').substringBefore('?').trim()
        if (withoutFragment.isEmpty()) return null
        val schemeEnd = withoutFragment.indexOf(':')
        if (schemeEnd >= 0 && schemeEnd < withoutFragment.indexOf('/').let { if (it < 0) Int.MAX_VALUE else it }) {
            return null
        }
        val decoded = percentDecode(withoutFragment) ?: return null
        val combined = if (decoded.startsWith("/")) decoded.substring(1) else baseDirectory + decoded
        val parts = ArrayList<String>()
        for (part in combined.split('/')) {
            when (part) {
                "", "." -> Unit
                ".." -> if (parts.isEmpty()) return null else parts.removeAt(parts.lastIndex)
                else -> parts += part
            }
        }
        if (parts.isEmpty()) return null
        return parts.joinToString("/").takeIf { it.none { char -> char == '\u0000' || char == '\\' } }
    }

    private fun percentDecode(value: String): String? {
        if ('%' !in value) return value
        val bytes = java.io.ByteArrayOutputStream(value.length)
        var index = 0
        while (index < value.length) {
            val char = value[index]
            if (char == '%') {
                if (index + 2 >= value.length) return null
                val high = Character.digit(value[index + 1], 16)
                val low = Character.digit(value[index + 2], 16)
                if (high < 0 || low < 0) return null
                bytes.write(high * 16 + low)
                index += 3
            } else {
                val encoded = char.toString().toByteArray(Charsets.UTF_8)
                bytes.write(encoded, 0, encoded.size)
                index++
            }
        }
        return bytes.toString(Charsets.UTF_8.name())
    }
}
