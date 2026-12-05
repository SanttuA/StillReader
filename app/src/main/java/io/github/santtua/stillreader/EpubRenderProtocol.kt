package io.github.santtua.stillreader

import java.nio.ByteBuffer

internal object EpubRenderProtocol {
    const val OPEN = 1
    const val SECTION = 2
    const val IMAGE = 3
    const val RESULT = 4

    const val DESCRIPTOR = "descriptor"
    const val MEMORY = "memory"
    const val STATUS = "status"
    const val COUNT = "count"
    const val TITLE = "title"
    const val COVER = "cover"
    const val COVER_WIDTH = "coverWidth"
    const val COVER_HEIGHT = "coverHeight"
    const val TOC_TITLES = "tocTitles"
    const val TOC_SECTIONS = "tocSections"
    const val TOC_DEPTHS = "tocDepths"
    const val SECTION_INDEX = "section"
    const val TEXT_LENGTH = "textLength"
    const val BLOCK_COUNT = "blockCount"
    const val SPAN_COUNT = "spanCount"
    const val IMAGE_COUNT = "imageCount"
    const val TRUNCATED = "truncated"
    const val ENTRY = "entry"
    const val INTRINSIC_WIDTH = "intrinsicWidth"
    const val INTRINSIC_HEIGHT = "intrinsicHeight"
    const val REQUEST_WIDTH = "requestWidth"
    const val WIDTH = "width"
    const val HEIGHT = "height"

    const val OK = 1
    const val UNREADABLE = 2
    const val ENCRYPTED = 3
    const val UNAVAILABLE = 4
    const val TOO_LARGE = 5

    const val MAX_SECTIONS = 10_000
    const val MAX_TOC = 1_000
    const val MAX_TOC_TITLE = 100
    const val MAX_TOC_DEPTH = 8
    const val MAX_TITLE = 160
    const val MAX_SECTION_CHARS = 1_000_000
    const val MAX_BLOCKS = 50_000
    const val MAX_SPANS = 100_000
    const val MAX_SECTION_IMAGES = 256
    const val MAX_ALT = 500
    const val MAX_XML_BYTES = 8 * 1024 * 1024
    const val MAX_IMAGE_BYTES = 16 * 1024 * 1024
    const val MAX_TEXT_ZOOM = 3f

    // Block kinds
    const val PARAGRAPH = 0
    const val HEADING_1 = 1
    const val HEADING_2 = 2
    const val HEADING_3 = 3
    const val QUOTE = 4
    const val LIST_ITEM = 5
    const val PREFORMATTED = 6
    const val IMAGE_BLOCK = 7

    // Inline styles
    const val BOLD = 0
    const val ITALIC = 1
    const val MONOSPACE = 2
    const val STYLE_COUNT = 3

    private const val MAGIC = 0x45505531

    fun byteCount(textLength: Int, blockCount: Int, spanCount: Int, imageCount: Int): Int =
        4 + textLength * 2 + (blockCount + spanCount + imageCount) * 12

    fun encode(section: EpubSection, buffer: ByteBuffer) {
        buffer.putInt(MAGIC)
        for (char in section.text) buffer.putChar(char)
        for (value in section.blocks) buffer.putInt(value)
        for (value in section.spans) buffer.putInt(value)
        for (value in section.images) buffer.putInt(value)
    }

    /** Validates every offset and limit before the reader uses a section from the isolated process. */
    fun decode(
        buffer: ByteBuffer,
        textLength: Int,
        blockCount: Int,
        spanCount: Int,
        imageCount: Int,
        truncated: Boolean
    ): EpubSection? {
        if (textLength !in 0..MAX_SECTION_CHARS || blockCount !in 0..MAX_BLOCKS ||
            spanCount !in 0..MAX_SPANS || imageCount !in 0..MAX_SECTION_IMAGES ||
            buffer.remaining() != byteCount(textLength, blockCount, spanCount, imageCount) ||
            buffer.getInt() != MAGIC
        ) return null
        val chars = CharArray(textLength) { buffer.getChar() }
        val blocks = IntArray(blockCount * 3) { buffer.getInt() }
        val spans = IntArray(spanCount * 3) { buffer.getInt() }
        val images = IntArray(imageCount * 3) { buffer.getInt() }
        val section = EpubSection(String(chars), blocks, spans, images, truncated)
        return section.takeIf { valid(it) }
    }

    fun valid(section: EpubSection): Boolean {
        val text = section.text.length
        val blocks = section.blocks
        var previousEnd = 0
        var imageBlocks = 0
        for (index in 0 until section.blockCount) {
            val kind = blocks[index * 3]
            val start = blocks[index * 3 + 1]
            val end = blocks[index * 3 + 2]
            if (kind !in PARAGRAPH..IMAGE_BLOCK || start < previousEnd || end > text) return false
            if (if (kind == IMAGE_BLOCK) start > end else start >= end) return false
            if (kind == IMAGE_BLOCK) imageBlocks++
            previousEnd = end
        }
        if (imageBlocks * 3 != section.images.size) return false
        for (index in 0 until section.images.size / 3) {
            if (section.images[index * 3] !in 0 until EpubArchive.MAX_ENTRIES ||
                !PdfRenderProtocol.acceptsPageSize(section.images[index * 3 + 1], section.images[index * 3 + 2])
            ) return false
        }
        // Spans are grouped by block in block order and stay within one text block.
        var block = 0
        val spans = section.spans
        for (index in 0 until spans.size / 3) {
            val style = spans[index * 3]
            val start = spans[index * 3 + 1]
            val end = spans[index * 3 + 2]
            if (style !in 0 until STYLE_COUNT || start >= end) return false
            while (block < section.blockCount && blocks[block * 3 + 2] < end) block++
            if (block == section.blockCount || blocks[block * 3] == IMAGE_BLOCK ||
                start < blocks[block * 3 + 1]
            ) return false
        }
        return true
    }
}

internal class EpubSection(
    val text: String,
    /** Triples of kind, text start, and text end. Image blocks use the range for alternative text. */
    val blocks: IntArray,
    /** Triples of style, text start, and text end, grouped by block. */
    val spans: IntArray,
    /** Triples of archive entry, intrinsic width, and intrinsic height for each image block in order. */
    val images: IntArray,
    val truncated: Boolean
) {
    val blockCount: Int get() = blocks.size / 3
    val spanCount: Int get() = spans.size / 3
    val imageCount: Int get() = images.size / 3
}

/**
 * Collects sanitized structure for one EPUB section. The XHTML walker calls it in document order.
 * It collapses HTML whitespace, clips inline styles to blocks, and enforces all section limits.
 */
internal class EpubSectionBuilder {
    private val text = StringBuilder()
    private val blocks = IntList()
    private val spans = IntList()
    private val images = IntList()
    private val pendingSpans = IntList()
    private val kinds = ArrayList<Int>()
    private val styleDepth = IntArray(EpubRenderProtocol.STYLE_COUNT)
    private val styleStart = IntArray(EpubRenderProtocol.STYLE_COUNT)
    private var paragraphStart = 0
    private var pendingSpace = false
    private var marker: String? = null
    private var preformatted = 0
    var truncated = false
        private set

    val acceptsImage: Boolean get() = images.size / 3 < EpubRenderProtocol.MAX_SECTION_IMAGES

    fun markTruncated() {
        truncated = true
    }

    fun startBlock(kind: Int) {
        flush()
        kinds += kind
        if (kind == EpubRenderProtocol.PREFORMATTED) preformatted++
    }

    fun endBlock() {
        flush()
        if (kinds.isEmpty()) return
        when (kinds.removeAt(kinds.lastIndex)) {
            EpubRenderProtocol.PREFORMATTED -> preformatted--
            EpubRenderProtocol.LIST_ITEM -> marker = null
        }
    }

    /** Starts a list item. The marker appears before the item's first text. */
    fun startListItem(label: String) {
        startBlock(EpubRenderProtocol.LIST_ITEM)
        marker = label
    }

    fun startStyle(style: Int) {
        if (styleDepth[style]++ == 0) styleStart[style] = text.length
    }

    fun endStyle(style: Int) {
        if (styleDepth[style] == 0) return
        if (--styleDepth[style] == 0) pendingSpans.add(style, styleStart[style], text.length)
    }

    fun lineBreak() {
        if (text.length > paragraphStart && !full()) {
            text.append('\n')
            pendingSpace = false
        }
    }

    fun text(value: CharSequence) {
        if (preformatted > 0) {
            for (char in value) if (char != '\r') append(char)
            return
        }
        for (char in value) {
            if (char == ' ' || char == '\n' || char == '\t' || char == '\r' || char == '\u000c') {
                pendingSpace = true
            } else {
                if (pendingSpace && text.length > paragraphStart) append(' ')
                pendingSpace = false
                append(char)
            }
        }
    }

    fun image(entry: Int, width: Int, height: Int, alt: String?) {
        flush()
        val label = alt?.let(::collapse)?.take(EpubRenderProtocol.MAX_ALT).orEmpty()
        if (images.size / 3 >= EpubRenderProtocol.MAX_SECTION_IMAGES || blocks.size / 3 >= EpubRenderProtocol.MAX_BLOCKS ||
            text.length + label.length > EpubRenderProtocol.MAX_SECTION_CHARS
        ) {
            if (label.isNotEmpty()) altText(label) else truncated = true
            return
        }
        val start = text.length
        text.append(label)
        blocks.add(EpubRenderProtocol.IMAGE_BLOCK, start, text.length)
        images.add(entry, width, height)
        paragraphStart = text.length
    }

    /** Shows the description of an image that cannot be decoded. */
    fun altText(value: String) {
        val label = collapse(value).take(EpubRenderProtocol.MAX_ALT)
        if (label.isEmpty()) return
        flush()
        startStyle(EpubRenderProtocol.ITALIC)
        text("[$label]")
        endStyle(EpubRenderProtocol.ITALIC)
        flush()
    }

    fun build(): EpubSection {
        flush()
        return EpubSection(text.toString(), blocks.toArray(), spans.toArray(), images.toArray(), truncated)
    }

    private fun append(char: Char) {
        if (full()) return
        marker?.let { label ->
            marker = null
            if (text.length == paragraphStart) {
                text.append(label)
                if (full()) return
            }
        }
        text.append(char)
    }

    private fun full(): Boolean {
        if (text.length < EpubRenderProtocol.MAX_SECTION_CHARS) return false
        truncated = true
        return true
    }

    private fun flush() {
        var end = text.length
        while (end > paragraphStart && text[end - 1] == '\n') end--
        text.setLength(end)
        if (end > paragraphStart) {
            if (blocks.size / 3 < EpubRenderProtocol.MAX_BLOCKS) {
                blocks.add(kind(), paragraphStart, end)
                for (index in 0 until pendingSpans.size / 3) {
                    addSpan(pendingSpans[index * 3], pendingSpans[index * 3 + 1], pendingSpans[index * 3 + 2], end)
                }
                for (style in 0 until EpubRenderProtocol.STYLE_COUNT) {
                    if (styleDepth[style] > 0) addSpan(style, styleStart[style], end, end)
                }
            } else {
                truncated = true
                text.setLength(paragraphStart)
            }
        }
        pendingSpans.clear()
        paragraphStart = text.length
        for (style in 0 until EpubRenderProtocol.STYLE_COUNT) styleStart[style] = paragraphStart
        pendingSpace = false
    }

    private fun addSpan(style: Int, start: Int, end: Int, limit: Int) {
        val from = maxOf(start, paragraphStart)
        val to = minOf(end, limit)
        if (from >= to) return
        if (spans.size / 3 < EpubRenderProtocol.MAX_SPANS) spans.add(style, from, to) else truncated = true
    }

    private fun kind(): Int {
        for (index in kinds.indices.reversed()) {
            if (kinds[index] != EpubRenderProtocol.PARAGRAPH) return kinds[index]
        }
        return EpubRenderProtocol.PARAGRAPH
    }

    private fun collapse(value: String): String =
        value.split(' ', '\n', '\t', '\r', '\u000c').filter { it.isNotEmpty() }.joinToString(" ")

    private class IntList {
        private var values = IntArray(48)
        var size = 0
            private set

        operator fun get(index: Int): Int = values[index]

        fun add(first: Int, second: Int, third: Int) {
            if (size + 3 > values.size) values = values.copyOf(values.size * 2)
            values[size++] = first
            values[size++] = second
            values[size++] = third
        }

        fun clear() {
            size = 0
        }

        fun toArray(): IntArray = values.copyOf(size)
    }
}
