package io.github.santtua.stillreader

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.util.Xml
import java.io.ByteArrayInputStream
import java.io.IOException
import java.util.Locale
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserException

/**
 * Parses an untrusted EPUB inside the isolated renderer. It reads only archive entries named by the
 * package document, ignores scripts, styles, fonts, links, and remote references, and returns
 * sanitized text structure and bounded image rasters.
 */
internal class EpubDocument private constructor(
    private val archive: EpubArchive,
    private val spine: List<SpineItem>,
    private val mediaTypes: Map<String, String>,
    val title: String?,
    val cover: Int,
    val toc: List<TocEntry>
) {
    class SpineItem(val entry: Int, val path: String, val image: Boolean)
    class TocEntry(val title: String, val section: Int, val depth: Int)

    private val sizes = HashMap<Int, IntArray?>()
    private val exposed = HashSet<Int>()

    val sectionCount: Int get() = spine.size

    fun coverSize(): IntArray? = if (cover < 0) null else imageSize(cover)?.also { exposed += cover }

    fun section(index: Int): EpubSection {
        val item = spine[index]
        val builder = EpubSectionBuilder()
        if (item.image) {
            addImage(builder, item.entry, null)
        } else {
            try {
                walk(parser(archive.read(item.entry, EpubRenderProtocol.MAX_XML_BYTES)), builder, EpubPath.directory(item.path))
            } catch (_: XmlPullParserException) {
                builder.markTruncated()
            } catch (_: IOException) {
                builder.markTruncated()
            } catch (_: IllegalArgumentException) {
                builder.markTruncated()
            }
        }
        return builder.build()
    }

    /** Decodes an image the reader has already seen in a section or as the cover. */
    fun image(entry: Int, requestWidth: Int): Bitmap? {
        if (entry !in exposed) return null
        val size = imageSize(entry) ?: return null
        val target = PdfRenderProtocol.rasterSize(size[0], size[1], requestWidth)
        var sample = 1
        while (size[0] / (sample * 2) >= target.width && size[1] / (sample * 2) >= target.height) sample *= 2
        val bytes = archive.read(entry, EpubRenderProtocol.MAX_IMAGE_BYTES)
        val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }) ?: return null
        try {
            val output = Bitmap.createBitmap(target.width, target.height, Bitmap.Config.ARGB_8888)
            output.eraseColor(Color.WHITE)
            Canvas(output).drawBitmap(decoded, null, Rect(0, 0, target.width, target.height),
                Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG))
            return output
        } finally {
            decoded.recycle()
        }
    }

    fun imageSize(entry: Int): IntArray? {
        if (sizes.containsKey(entry)) return sizes[entry]
        val size = try {
            val bytes = archive.read(entry, EpubRenderProtocol.MAX_IMAGE_BYTES)
            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
            if (PdfRenderProtocol.acceptsPageSize(options.outWidth, options.outHeight)) {
                intArrayOf(options.outWidth, options.outHeight)
            } else null
        } catch (_: IOException) {
            null
        }
        sizes[entry] = size
        return size
    }

    private fun addImage(builder: EpubSectionBuilder, entry: Int?, alt: String?) {
        val size = if (entry != null && builder.acceptsImage) imageSize(entry) else null
        if (entry != null && size != null) {
            exposed += entry
            builder.image(entry, size[0], size[1], alt)
        } else if (!alt.isNullOrBlank()) {
            builder.altText(alt)
        }
    }

    private fun imageEntry(directory: String, reference: String?): Int? {
        val path = reference?.let { EpubPath.resolve(directory, it) } ?: return null
        val type = mediaTypes[path]
        val raster = if (type != null) rasterImage(type) else
            path.substringAfterLast('.').lowercase(Locale.ROOT) in RASTER_EXTENSIONS
        return if (raster) archive.find(path) else null
    }

    private fun walk(parser: XmlPullParser, builder: EpubSectionBuilder, directory: String) {
        val actions = ArrayList<Int>()
        val lists = ArrayList<IntArray>()
        var skip = 0
        var svg = 0
        var events = 0
        while (true) {
            if (++events > MAX_EVENTS) {
                builder.markTruncated()
                return
            }
            when (parser.next()) {
                XmlPullParser.END_DOCUMENT -> return
                XmlPullParser.TEXT -> if (skip == 0 && svg == 0) builder.text(parser.text)
                XmlPullParser.START_TAG -> {
                    val name = parser.name.lowercase(Locale.ROOT).substringAfterLast(':')
                    actions += when {
                        skip > 0 -> {
                            skip++
                            SKIP
                        }
                        name in SKIPPED -> {
                            skip++
                            SKIP
                        }
                        svg > 0 -> {
                            if (name == "image") addImage(builder, imageEntry(directory, attribute(parser, "href")), null)
                            if (name == "svg") {
                                svg++
                                SVG
                            } else NONE
                        }
                        name == "svg" -> {
                            svg++
                            SVG
                        }
                        name == "img" -> {
                            addImage(builder, imageEntry(directory, attribute(parser, "src")), attribute(parser, "alt"))
                            NONE
                        }
                        name == "br" -> {
                            builder.lineBreak()
                            NONE
                        }
                        name == "ul" || name == "ol" -> {
                            val start = attribute(parser, "start")?.trim()?.toIntOrNull()?.coerceIn(0, 1_000_000) ?: 1
                            lists += intArrayOf(if (name == "ol") 1 else 0, start)
                            builder.startBlock(EpubRenderProtocol.PARAGRAPH)
                            LIST
                        }
                        name == "li" -> {
                            val list = lists.lastOrNull()
                            builder.startListItem(if (list != null && list[0] == 1) "${list[1]++}. " else "• ")
                            BLOCK
                        }
                        name in BLOCKS -> {
                            builder.startBlock(blockKind(name))
                            BLOCK
                        }
                        name in BOLD_TAGS -> STYLE + EpubRenderProtocol.BOLD.also(builder::startStyle)
                        name in ITALIC_TAGS -> STYLE + EpubRenderProtocol.ITALIC.also(builder::startStyle)
                        name in MONOSPACE_TAGS -> STYLE + EpubRenderProtocol.MONOSPACE.also(builder::startStyle)
                        name == "td" || name == "th" -> {
                            builder.text(" ")
                            NONE
                        }
                        else -> NONE
                    }
                }
                XmlPullParser.END_TAG -> {
                    if (actions.isEmpty()) continue
                    when (val action = actions.removeAt(actions.lastIndex)) {
                        SKIP -> skip--
                        SVG -> svg--
                        BLOCK -> builder.endBlock()
                        LIST -> {
                            lists.removeAt(lists.lastIndex)
                            builder.endBlock()
                        }
                        NONE -> Unit
                        else -> builder.endStyle(action - STYLE)
                    }
                }
            }
        }
    }

    companion object {
        private const val MAX_EVENTS = 2_000_000
        private const val RELAXED = "http://xmlpull.org/v1/doc/features.html#relaxed"
        private const val NONE = 0
        private const val SKIP = 1
        private const val SVG = 2
        private const val BLOCK = 3
        private const val LIST = 4
        private const val STYLE = 10
        private val SKIPPED = setOf(
            "head", "script", "style", "template", "audio", "video", "object", "embed", "iframe", "canvas",
            "math", "rt", "rp", "input", "select", "button", "textarea"
        )
        private val BLOCKS = setOf(
            "p", "div", "section", "article", "header", "footer", "aside", "main", "nav", "figure",
            "figcaption", "address", "center", "dl", "dt", "dd", "table", "caption", "tr", "hr", "body",
            "h1", "h2", "h3", "h4", "h5", "h6", "hgroup", "blockquote", "pre", "details", "summary",
            "fieldset", "legend"
        )
        private val BOLD_TAGS = setOf("b", "strong")
        private val ITALIC_TAGS = setOf("i", "em", "cite", "var", "dfn")
        private val MONOSPACE_TAGS = setOf("code", "kbd", "samp", "tt")
        private val RASTER_EXTENSIONS = setOf("jpg", "jpeg", "png", "gif", "webp", "bmp")
        private val ENTITIES = mapOf(
            "nbsp" to " ", "shy" to "­", "ensp" to " ", "emsp" to " ", "thinsp" to " ",
            "zwnj" to "‌", "zwj" to "‍", "ndash" to "–", "mdash" to "—",
            "lsquo" to "‘", "rsquo" to "’", "sbquo" to "‚", "ldquo" to "“",
            "rdquo" to "”", "bdquo" to "„", "laquo" to "«", "raquo" to "»",
            "hellip" to "…", "bull" to "•", "middot" to "·", "copy" to "©",
            "reg" to "®", "trade" to "™", "deg" to "°", "times" to "×",
            "divide" to "÷", "sect" to "§", "para" to "¶", "dagger" to "†",
            "Dagger" to "‡", "prime" to "′", "Prime" to "″", "eacute" to "é",
            "egrave" to "è", "aacute" to "á", "agrave" to "à", "auml" to "ä",
            "ouml" to "ö", "uuml" to "ü", "Auml" to "Ä", "Ouml" to "Ö",
            "Uuml" to "Ü", "szlig" to "ß", "ccedil" to "ç", "ntilde" to "ñ",
            "iexcl" to "¡", "iquest" to "¿", "pound" to "£", "euro" to "€",
            "cent" to "¢", "yen" to "¥", "frac12" to "½", "frac14" to "¼",
            "frac34" to "¾", "minus" to "−", "larr" to "←", "rarr" to "→"
        )

        fun open(archive: EpubArchive): EpubDocument {
            try {
                return parse(archive)
            } catch (_: XmlPullParserException) {
                throw EpubException(EpubRenderProtocol.UNREADABLE)
            } catch (_: IllegalArgumentException) {
                throw EpubException(EpubRenderProtocol.UNREADABLE)
            } catch (_: IllegalStateException) {
                throw EpubException(EpubRenderProtocol.UNREADABLE)
            }
        }

        private class Item(val path: String?, val type: String, val properties: List<String>)

        private fun parse(archive: EpubArchive): EpubDocument {
            val container = archive.find("META-INF/container.xml") ?: throw unreadable()
            var packagePath: String? = null
            elements(archive, container) { parser, name ->
                if (name == "rootfile" && packagePath == null) {
                    val type = attribute(parser, "media-type")
                    if (type == null || type == "application/oebps-package+xml") {
                        packagePath = attribute(parser, "full-path")?.let { EpubPath.resolve("", it) }
                    }
                }
            }
            val opfPath = packagePath ?: throw unreadable()
            val opf = archive.find(opfPath) ?: throw unreadable()
            val base = EpubPath.directory(opfPath)

            val items = HashMap<String, Item>()
            val itemRefs = ArrayList<String>()
            var tocId: String? = null
            var coverId: String? = null
            var title: String? = null
            var metadata = false
            val parser = parser(archive.read(opf, EpubRenderProtocol.MAX_XML_BYTES))
            var events = 0
            loop@ while (true) {
                if (++events > MAX_EVENTS) throw unreadable()
                when (parser.next()) {
                    XmlPullParser.END_DOCUMENT -> break@loop
                    XmlPullParser.END_TAG -> if (parser.name == "metadata") metadata = false
                    XmlPullParser.START_TAG -> when (parser.name) {
                        "metadata" -> metadata = true
                        "title" -> if (metadata && title == null) {
                            title = try {
                                clean(parser.nextText(), EpubRenderProtocol.MAX_TITLE)
                            } catch (_: XmlPullParserException) {
                                null
                            }
                        }
                        "meta" -> if (attribute(parser, "name") == "cover") coverId = attribute(parser, "content")
                        "item" -> {
                            val id = attribute(parser, "id")
                            if (id != null && items.size < EpubArchive.MAX_ENTRIES && id !in items) {
                                items[id] = Item(
                                    attribute(parser, "href")?.let { EpubPath.resolve(base, it) },
                                    attribute(parser, "media-type")?.trim()?.lowercase(Locale.ROOT).orEmpty(),
                                    attribute(parser, "properties")?.split(' ').orEmpty()
                                )
                            }
                        }
                        "itemref" -> if (itemRefs.size < EpubArchive.MAX_ENTRIES) {
                            attribute(parser, "idref")?.let(itemRefs::add)
                        }
                        "spine" -> tocId = attribute(parser, "toc")
                    }
                }
            }

            val mediaTypes = HashMap<String, String>()
            for (item in items.values) item.path?.let { mediaTypes.putIfAbsent(it, item.type) }
            val spine = ArrayList<SpineItem>()
            val spineIndex = HashMap<String, Int>()
            for (reference in itemRefs) {
                if (spine.size >= EpubRenderProtocol.MAX_SECTIONS) break
                val item = items[reference] ?: continue
                val path = item.path ?: continue
                val entry = archive.find(path) ?: continue
                val image = when {
                    item.type == "application/xhtml+xml" || item.type == "text/html" -> false
                    rasterImage(item.type) -> true
                    else -> continue
                }
                spineIndex.putIfAbsent(path, spine.size)
                spine += SpineItem(entry, path, image)
            }
            if (spine.isEmpty()) throw unreadable()

            archive.find("META-INF/encryption.xml")?.let { encryption ->
                val protected = HashSet<String>()
                elements(archive, encryption) { element, name ->
                    if (name == "cipherreference") attribute(element, "uri")?.let { EpubPath.resolve("", it) }?.let(protected::add)
                }
                if (spine.any { it.path in protected }) throw EpubException(EpubRenderProtocol.ENCRYPTED)
            }

            val coverItem = items.values.firstOrNull { "cover-image" in it.properties } ?: coverId?.let(items::get)
            val cover = coverItem?.takeIf { rasterImage(it.type) }?.path?.let(archive::find) ?: -1

            val toc = try {
                val nav = items.values.firstOrNull { "nav" in it.properties }?.path
                val fromNav = nav?.let { navigation(archive, it, spineIndex, true).ifEmpty { navigation(archive, it, spineIndex, false) } }
                fromNav?.takeIf { it.isNotEmpty() } ?: run {
                    val ncx = tocId?.let(items::get) ?: items.values.firstOrNull { it.type == "application/x-dtbncx+xml" }
                    ncx?.path?.let { ncx(archive, it, spineIndex) }.orEmpty()
                }
            } catch (_: Exception) {
                // A broken table of contents should not prevent reading.
                emptyList()
            }
            return EpubDocument(archive, spine, mediaTypes, title, cover, toc)
        }

        private fun navigation(
            archive: EpubArchive,
            path: String,
            spine: Map<String, Int>,
            requireToc: Boolean
        ): List<TocEntry> {
            val entry = archive.find(path) ?: return emptyList()
            val directory = EpubPath.directory(path)
            val result = ArrayList<TocEntry>()
            val label = StringBuilder()
            var depth = 0
            var lists = 0
            var href: String? = null
            var link = false
            var finished = false
            stream(archive, entry) { parser, event ->
                if (finished) return@stream
                val name = if (event == XmlPullParser.TEXT) "" else parser.name.lowercase(Locale.ROOT)
                when (event) {
                    XmlPullParser.START_TAG -> {
                        if (depth == 0) {
                            val types = attribute(parser, "type")?.split(' ').orEmpty()
                            if (name == "nav" && (!requireToc || "toc" in types)) depth = 1
                        } else {
                            depth++
                            if (name == "ol") lists++
                            if (name == "a") {
                                link = true
                                href = attribute(parser, "href")
                                label.setLength(0)
                            }
                        }
                    }
                    XmlPullParser.TEXT -> if (link && label.length < 1000) label.append(parser.text)
                    XmlPullParser.END_TAG -> if (depth > 0) {
                        if (name == "a" && link) {
                            link = false
                            add(result, label.toString(), href, directory, spine, lists - 1)
                        }
                        if (name == "ol") lists--
                        if (--depth == 0) finished = true
                    }
                }
            }
            return result
        }

        private fun ncx(archive: EpubArchive, path: String, spine: Map<String, Int>): List<TocEntry> {
            val entry = archive.find(path) ?: return emptyList()
            val directory = EpubPath.directory(path)
            val result = ArrayList<TocEntry>()
            val label = StringBuilder()
            var depth = 0
            var reading = false
            stream(archive, entry) { parser, event ->
                when (event) {
                    XmlPullParser.START_TAG -> when (parser.name.lowercase(Locale.ROOT)) {
                        "navpoint" -> {
                            depth++
                            label.setLength(0)
                        }
                        "text" -> if (depth > 0) {
                            reading = true
                            label.setLength(0)
                        }
                        "content" -> if (depth > 0) {
                            add(result, label.toString(), attribute(parser, "src"), directory, spine, depth - 1)
                            label.setLength(0)
                        }
                    }
                    XmlPullParser.TEXT -> if (reading && label.length < 1000) label.append(parser.text)
                    XmlPullParser.END_TAG -> when (parser.name.lowercase(Locale.ROOT)) {
                        "navpoint" -> depth--
                        "text" -> reading = false
                    }
                }
            }
            return result
        }

        private fun add(
            result: MutableList<TocEntry>,
            label: String,
            href: String?,
            directory: String,
            spine: Map<String, Int>,
            depth: Int
        ) {
            if (result.size >= EpubRenderProtocol.MAX_TOC) return
            val section = href?.let { EpubPath.resolve(directory, it) }?.let(spine::get) ?: return
            val title = clean(label, EpubRenderProtocol.MAX_TOC_TITLE) ?: return
            result += TocEntry(title, section, depth.coerceIn(0, EpubRenderProtocol.MAX_TOC_DEPTH))
        }

        private fun elements(archive: EpubArchive, entry: Int, visit: (XmlPullParser, String) -> Unit) =
            stream(archive, entry) { parser, event ->
                if (event == XmlPullParser.START_TAG) visit(parser, parser.name.lowercase(Locale.ROOT))
            }

        private fun stream(archive: EpubArchive, entry: Int, visit: (XmlPullParser, Int) -> Unit) {
            val parser = parser(archive.read(entry, EpubRenderProtocol.MAX_XML_BYTES))
            var events = 0
            while (true) {
                if (++events > MAX_EVENTS) throw unreadable()
                val event = parser.next()
                if (event == XmlPullParser.END_DOCUMENT) return
                visit(parser, event)
            }
        }

        private fun parser(bytes: ByteArray): XmlPullParser {
            // Internal entity declarations allow expansion attacks and are not needed by EPUB content.
            if (declaresEntities(bytes)) throw unreadable()
            return Xml.newPullParser().apply {
                setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true)
                try {
                    setFeature(RELAXED, true)
                } catch (_: XmlPullParserException) {
                    // Strict parsing still works for well-formed XHTML.
                }
                setInput(ByteArrayInputStream(bytes), null)
                for ((name, value) in ENTITIES) {
                    try {
                        defineEntityReplacementText(name, value)
                    } catch (_: XmlPullParserException) {
                        break
                    } catch (_: IllegalStateException) {
                        break
                    }
                }
            }
        }

        internal fun declaresEntities(bytes: ByteArray): Boolean {
            val pattern = "<!ENTITY"
            var matched = 0
            for (byte in bytes) {
                if (byte.toInt() == 0) continue
                val char = (byte.toInt() and 0xff).toChar().uppercaseChar()
                matched = when {
                    char == pattern[matched] -> matched + 1
                    char == pattern[0] -> 1
                    else -> 0
                }
                if (matched == pattern.length) return true
            }
            return false
        }

        private fun attribute(parser: XmlPullParser, name: String): String? {
            for (index in 0 until parser.attributeCount) {
                if (parser.getAttributeName(index).substringAfterLast(':').equals(name, ignoreCase = true)) {
                    return parser.getAttributeValue(index)
                }
            }
            return null
        }

        private fun blockKind(name: String): Int = when (name) {
            "h1" -> EpubRenderProtocol.HEADING_1
            "h2" -> EpubRenderProtocol.HEADING_2
            "h3", "h4", "h5", "h6" -> EpubRenderProtocol.HEADING_3
            "blockquote" -> EpubRenderProtocol.QUOTE
            "pre" -> EpubRenderProtocol.PREFORMATTED
            else -> EpubRenderProtocol.PARAGRAPH
        }

        private fun rasterImage(type: String): Boolean = type.startsWith("image/") && type != "image/svg+xml"

        private fun clean(value: String, limit: Int): String? =
            cleanBookTitle(value.split(' ', '\n', '\t', '\r').filter { it.isNotEmpty() }.joinToString(" "))?.take(limit)

        private fun unreadable() = EpubException(EpubRenderProtocol.UNREADABLE)
    }
}
