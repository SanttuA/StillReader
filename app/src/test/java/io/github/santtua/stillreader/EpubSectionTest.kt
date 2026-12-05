package io.github.santtua.stillreader

import java.nio.ByteBuffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EpubSectionTest {
    @Test
    fun collapsesWhitespaceAndClipsStylesToBlocks() {
        val builder = EpubSectionBuilder()
        builder.startBlock(EpubRenderProtocol.HEADING_1)
        builder.text("  Chapter\n  One ")
        builder.endBlock()
        builder.startBlock(EpubRenderProtocol.PARAGRAPH)
        builder.text("Plain ")
        builder.startStyle(EpubRenderProtocol.ITALIC)
        builder.text("emphasis")
        builder.endBlock()
        builder.startBlock(EpubRenderProtocol.PARAGRAPH)
        builder.text("still italic")
        builder.endStyle(EpubRenderProtocol.ITALIC)
        builder.text(" then plain")
        builder.lineBreak()
        builder.text("next line")
        builder.endBlock()
        val section = builder.build()

        assertEquals("Chapter OnePlain emphasisstill italic then plain\nnext line", section.text)
        assertArrayEquals(intArrayOf(
            EpubRenderProtocol.HEADING_1, 0, 11,
            EpubRenderProtocol.PARAGRAPH, 11, 25,
            EpubRenderProtocol.PARAGRAPH, 25, 58
        ), section.blocks)
        assertArrayEquals(intArrayOf(
            EpubRenderProtocol.ITALIC, 16, 25,
            EpubRenderProtocol.ITALIC, 25, 37
        ), section.spans)
        assertTrue(EpubRenderProtocol.valid(section))
        assertFalse(section.truncated)
    }

    @Test
    fun addsListMarkersOnlyBeforeItemText() {
        val builder = EpubSectionBuilder()
        builder.startListItem("1. ")
        builder.startBlock(EpubRenderProtocol.PARAGRAPH)
        builder.text("First")
        builder.endBlock()
        builder.endBlock()
        builder.startListItem("2. ")
        builder.endBlock()
        builder.startBlock(EpubRenderProtocol.PARAGRAPH)
        builder.text("After")
        builder.endBlock()
        val section = builder.build()
        assertEquals("1. FirstAfter", section.text)
        assertEquals(EpubRenderProtocol.LIST_ITEM, section.blocks[0])
        assertEquals(EpubRenderProtocol.PARAGRAPH, section.blocks[3])
    }

    @Test
    fun preservesPreformattedText() {
        val builder = EpubSectionBuilder()
        builder.startBlock(EpubRenderProtocol.PREFORMATTED)
        builder.text("a  b\r\n  c\n")
        builder.endBlock()
        assertEquals("a  b\n  c", builder.build().text)
    }

    @Test
    fun keepsImagesWithAlternativeText() {
        val builder = EpubSectionBuilder()
        builder.text("Before")
        builder.image(12, 640, 480, "  A   map ")
        builder.image(13, 10, 10, null)
        builder.altText("broken picture")
        val section = builder.build()
        assertEquals("BeforeA map[broken picture]", section.text)
        assertArrayEquals(intArrayOf(
            EpubRenderProtocol.PARAGRAPH, 0, 6,
            EpubRenderProtocol.IMAGE_BLOCK, 6, 11,
            EpubRenderProtocol.IMAGE_BLOCK, 11, 11,
            EpubRenderProtocol.PARAGRAPH, 11, 27
        ), section.blocks)
        assertArrayEquals(intArrayOf(12, 640, 480, 13, 10, 10), section.images)
        assertTrue(EpubRenderProtocol.valid(section))
    }

    @Test
    fun truncatesOversizedSections() {
        val builder = EpubSectionBuilder()
        builder.startBlock(EpubRenderProtocol.PARAGRAPH)
        val chunk = "x".repeat(10_000)
        repeat(EpubRenderProtocol.MAX_SECTION_CHARS / chunk.length + 2) { builder.text(chunk) }
        val section = builder.build()
        assertEquals(EpubRenderProtocol.MAX_SECTION_CHARS, section.text.length)
        assertTrue(section.truncated)
    }

    @Test
    fun roundTripsThroughSharedMemoryEncoding() {
        val builder = EpubSectionBuilder()
        builder.startStyle(EpubRenderProtocol.BOLD)
        builder.text("Bold é ✓")
        builder.endStyle(EpubRenderProtocol.BOLD)
        builder.image(3, 100, 50, "alt")
        val section = builder.build()
        val buffer = encode(section)
        val decoded = EpubRenderProtocol.decode(buffer, section.text.length, section.blockCount,
            section.spanCount, section.imageCount, false)
        assertNotNull(decoded)
        assertEquals(section.text, decoded!!.text)
        assertArrayEquals(section.blocks, decoded.blocks)
        assertArrayEquals(section.spans, decoded.spans)
        assertArrayEquals(section.images, decoded.images)
    }

    @Test
    fun rejectsInconsistentSectionsFromTheRenderer() {
        val good = EpubSection("abcdef", intArrayOf(0, 0, 3, 0, 3, 6), intArrayOf(0, 1, 2), IntArray(0), false)
        assertTrue(EpubRenderProtocol.valid(good))
        val bad = listOf(
            EpubSection("abc", intArrayOf(0, 0, 4), IntArray(0), IntArray(0), false),
            EpubSection("abcdef", intArrayOf(0, 3, 6, 0, 0, 3), IntArray(0), IntArray(0), false),
            EpubSection("abc", intArrayOf(9, 0, 3), IntArray(0), IntArray(0), false),
            EpubSection("abc", intArrayOf(0, 1, 1), IntArray(0), IntArray(0), false),
            EpubSection("abcdef", intArrayOf(0, 0, 3, 0, 3, 6), intArrayOf(0, 2, 4), IntArray(0), false),
            EpubSection("abcdef", intArrayOf(0, 0, 3, 0, 3, 6), intArrayOf(0, 4, 5, 0, 1, 2), IntArray(0), false),
            EpubSection("abc", intArrayOf(0, 0, 3), intArrayOf(7, 0, 1), IntArray(0), false),
            EpubSection("abc", intArrayOf(7, 0, 3), IntArray(0), IntArray(0), false),
            EpubSection("abc", intArrayOf(7, 0, 3), IntArray(0), intArrayOf(1, 0, 10), false),
            EpubSection("abc", intArrayOf(7, 0, 3), intArrayOf(0, 0, 1), intArrayOf(1, 10, 10), false)
        )
        for ((index, section) in bad.withIndex()) {
            assertFalse("Invalid section ${index + 1} was accepted", EpubRenderProtocol.valid(section))
        }
        val buffer = encode(good)
        assertNull(EpubRenderProtocol.decode(buffer.duplicate(), 7, 2, 1, 0, false))
        assertNull(EpubRenderProtocol.decode(buffer.duplicate(), -1, 2, 1, 0, false))
        assertNull(EpubRenderProtocol.decode(buffer.duplicate().also { it.putInt(0, 1) }, 6, 2, 1, 0, false))
    }

    @Test
    fun detectsEntityDeclarationsInAnyByteEncoding() {
        assertTrue(EpubDocument.declaresEntities("<!DOCTYPE x [<!ENTITY a \"b\">]>".toByteArray()))
        assertTrue(EpubDocument.declaresEntities("<!doctype x [<!entity a 'b'>]>".toByteArray()))
        assertTrue(EpubDocument.declaresEntities("<!ENTITY".toByteArray(Charsets.UTF_16LE)))
        assertFalse(EpubDocument.declaresEntities("<!DOCTYPE html><p>&nbsp;ENTITY</p>".toByteArray()))
    }

    @Test
    fun boundsEpubPositionsSeparatelyFromPdfPages() {
        val position = ReadingPosition(9, 400, 0.5f, 3.5f, 0.1f)
        assertEquals(ReadingPosition(2, 400, 0.5f, 3f, 0.5f), position.bounded(3, DocumentFormat.EPUB))
        assertEquals(ReadingPosition(2, 2, 0.5f, 3.5f, 0.1f), position.bounded(3, DocumentFormat.PDF))
    }

    private fun encode(section: EpubSection): ByteBuffer {
        val buffer = ByteBuffer.allocate(EpubRenderProtocol.byteCount(section.text.length, section.blockCount,
            section.spanCount, section.imageCount))
        EpubRenderProtocol.encode(section, buffer)
        buffer.flip()
        return buffer
    }
}
