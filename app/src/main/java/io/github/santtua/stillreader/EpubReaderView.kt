package io.github.santtua.stillreader

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.text.LineBreaker
import android.text.Layout
import android.text.SpannableString
import android.text.Spanned
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan
import android.util.LruCache
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.AbsListView
import android.widget.BaseAdapter
import android.widget.ListView
import android.widget.TextView
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Shows one EPUB section at a time as reflowable text. Each block is a list row, so long chapters
 * lay out lazily. The position is the section, the first visible block, and the offset within it.
 */
@SuppressLint("ViewConstructor")
internal class EpubReaderView(
    context: Context,
    private val onChange: () -> Unit,
    private val onNeedWork: () -> Unit,
    private val onNextSection: () -> Unit
) : ListView(context), AbsListView.OnScrollListener {
    private val images = object : LruCache<Int, CachedImage>(24 * 1024 * 1024) {
        override fun sizeOf(key: Int, value: CachedImage): Int = value.bitmap.allocationByteCount
    }
    private val failedImages = HashSet<Int>()
    private val rows = RowsAdapter()
    private val density = resources.displayMetrics.density
    private var section: EpubSection? = null
    private var loaded = false
    private var wanted: Int? = null
    private var pendingRestore: ReadingPosition? = null
    private var imageOrdinals = IntArray(0)
    private var spanStarts = IntArray(1)
    private var paper = Color.WHITE
    private var ink = Color.BLACK
    private var muted = Color.DKGRAY

    private class CachedImage(val requestWidth: Int, val bitmap: Bitmap)

    var sectionCount = 0
        private set
    var currentSection = 0
        private set
    var zoom = 1f
        private set

    /** True after the current section has loaded or failed to load. */
    val sectionReady: Boolean get() = loaded

    init {
        adapter = rows
        divider = null
        dividerHeight = 0
        isVerticalFadingEdgeEnabled = false
        setOnScrollListener(this)
        isFocusable = true
        setOnItemClickListener { _, _, position, _ ->
            if (position == footerRow() && currentSection + 1 < sectionCount) onNextSection()
        }
    }

    fun showBook(count: Int, start: ReadingPosition) {
        sectionCount = count
        images.evictAll()
        failedImages.clear()
        zoom = clampZoom(start.zoom)
        if (count == 0) {
            section = null
            loaded = false
            wanted = null
            pendingRestore = null
            rows.notifyDataSetChanged()
            onChange()
            return
        }
        load(start.page.coerceIn(0, count - 1), start)
    }

    fun openSection(index: Int) {
        if (index in 0 until sectionCount) load(index, ReadingPosition(index, 0, 0f, zoom))
    }

    private fun load(index: Int, start: ReadingPosition) {
        currentSection = index
        section = null
        loaded = false
        wanted = index
        pendingRestore = start.copy(page = index)
        imageOrdinals = IntArray(0)
        spanStarts = IntArray(1)
        rows.notifyDataSetChanged()
        onChange()
        onNeedWork()
    }

    /** The section the renderer should parse next, if any. */
    fun pendingSection(): Int? = wanted

    fun sectionRequested(index: Int) {
        if (wanted == index) wanted = null
    }

    fun onSection(index: Int, content: EpubSection?) {
        if (index != currentSection || loaded) {
            onNeedWork()
            return
        }
        wanted = null
        section = content
        loaded = true
        index(content)
        rows.notifyDataSetChanged()
        val restore = pendingRestore
        setSelection(restore?.anchor?.coerceIn(0, (content?.blockCount ?: 1).coerceAtLeast(1) - 1) ?: 0)
        if (restore == null || restore.offset == 0f) pendingRestore = null
        onChange()
        post(onNeedWork)
    }

    /** Returns the archive entry and width of the next visible image to decode. */
    fun nextImage(): IntArray? {
        val content = section ?: return null
        if (!loaded || width <= 0 || childCount == 0) return null
        for (position in firstVisiblePosition..lastVisiblePosition) {
            val ordinal = imageOrdinals.getOrElse(position) { -1 }
            if (ordinal < 0) continue
            val entry = content.images[ordinal * 3]
            if (entry in failedImages) continue
            val request = requestWidth(content, ordinal)
            if ((images.get(entry)?.requestWidth ?: 0) >= request) continue
            return intArrayOf(entry, request)
        }
        return null
    }

    fun onImage(entry: Int, requestWidth: Int, bitmap: Bitmap?) {
        if (bitmap == null) failedImages += entry else images.put(entry, CachedImage(requestWidth, bitmap))
        for (index in 0 until childCount) getChildAt(index).invalidate()
        onNeedWork()
    }

    fun position(): ReadingPosition {
        pendingRestore?.let { return it.copy(page = currentSection, zoom = zoom, pan = 0.5f) }
        val blocks = section?.blockCount ?: 0
        if (!loaded || blocks == 0 || childCount == 0) return ReadingPosition(currentSection, 0, 0f, zoom)
        val first = firstVisiblePosition
        if (first >= blocks) return ReadingPosition(currentSection, blocks - 1, 0f, zoom)
        val row = getChildAt(0)
        val fraction = if (row.height > 0) -row.top.toFloat() / row.height else 0f
        return ReadingPosition(currentSection, first, fraction, zoom).bounded(sectionCount, DocumentFormat.EPUB)
    }

    fun changeZoom(value: Float) {
        val next = clampZoom(value)
        if (abs(next - zoom) < 0.005f) return
        val anchor = position()
        zoom = next
        if (loaded) {
            pendingRestore = anchor.copy(zoom = next)
            rows.notifyDataSetChanged()
            setSelection(anchor.anchor.coerceIn(0, (rows.count - 1).coerceAtLeast(0)))
        }
        onChange()
    }

    fun setPalette(background: Int, text: Int, secondary: Int) {
        if (paper == background && ink == text && muted == secondary) return
        paper = background
        ink = text
        muted = secondary
        setBackgroundColor(paper)
        cacheColorHint = paper
        rows.notifyDataSetChanged()
    }

    override fun layoutChildren() {
        super.layoutChildren()
        val restore = pendingRestore ?: return
        if (!loaded || childCount == 0) return
        val blocks = section?.blockCount ?: 0
        pendingRestore = null
        if (blocks == 0) return
        val anchor = restore.anchor.coerceIn(0, blocks - 1)
        val row = getChildAt(anchor - firstVisiblePosition) ?: return
        if (row.height > 0) setSelectionFromTop(anchor, -(row.height * restore.offset).roundToInt())
    }

    override fun onScroll(view: AbsListView, firstVisibleItem: Int, visibleItemCount: Int, totalItemCount: Int) {
        if (loaded) onChange()
        onNeedWork()
    }

    override fun onScrollStateChanged(view: AbsListView, state: Int) {
        if (state != OnScrollListener.SCROLL_STATE_IDLE) pendingRestore = null
        onChange()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (oldw > 0 && loaded && (w != oldw || h != oldh)) {
            val anchor = position()
            post {
                pendingRestore = anchor
                rows.notifyDataSetChanged()
                setSelection(anchor.anchor.coerceIn(0, (rows.count - 1).coerceAtLeast(0)))
                onNeedWork()
            }
        }
    }

    private fun index(content: EpubSection?) {
        if (content == null) {
            imageOrdinals = IntArray(0)
            spanStarts = IntArray(1)
            return
        }
        var ordinal = 0
        imageOrdinals = IntArray(content.blockCount) { block ->
            if (content.blocks[block * 3] == EpubRenderProtocol.IMAGE_BLOCK) ordinal++ else -1
        }
        // Validated spans are grouped by block in block order.
        spanStarts = IntArray(content.blockCount + 1)
        var span = 0
        for (block in 0 until content.blockCount) {
            spanStarts[block] = span
            val end = content.blocks[block * 3 + 2]
            while (span < content.spanCount && content.spans[span * 3 + 2] <= end) span++
        }
        spanStarts[content.blockCount] = span
    }

    private fun footerRow(): Int = if (!loaded) -1 else rows.count - 1

    private fun hasNotice(): Boolean = loaded && (section == null || section?.truncated == true)

    private fun clampZoom(value: Float): Float =
        if (value.isFinite()) value.coerceIn(1f, EpubRenderProtocol.MAX_TEXT_ZOOM) else 1f

    private fun baseTextSize(): Float = BASE_TEXT_SP * zoom

    private fun available(): Int = (width - 2 * dp(MARGIN)).coerceAtLeast(1)

    private fun displaySize(content: EpubSection, ordinal: Int): Pair<Int, Int> {
        val intrinsicWidth = content.images[ordinal * 3 + 1]
        val intrinsicHeight = content.images[ordinal * 3 + 2]
        var shownWidth = minOf(available().toFloat(), intrinsicWidth * density)
        var shownHeight = shownWidth * intrinsicHeight / intrinsicWidth
        val maxHeight = (height * 0.85f).coerceAtLeast(dp(48).toFloat())
        if (shownHeight > maxHeight) {
            shownWidth *= maxHeight / shownHeight
            shownHeight = maxHeight
        }
        return shownWidth.roundToInt().coerceAtLeast(1) to shownHeight.roundToInt().coerceAtLeast(1)
    }

    private fun requestWidth(content: EpubSection, ordinal: Int): Int =
        minOf(displaySize(content, ordinal).first, content.images[ordinal * 3 + 1], PdfRenderProtocol.MAX_EDGE)
            .coerceAtLeast(1)

    private fun blockText(content: EpubSection, block: Int): CharSequence {
        val start = content.blocks[block * 3 + 1]
        val text = SpannableString(content.text.substring(start, content.blocks[block * 3 + 2]))
        for (span in spanStarts[block] until spanStarts[block + 1]) {
            val style = when (content.spans[span * 3]) {
                EpubRenderProtocol.BOLD -> StyleSpan(Typeface.BOLD)
                EpubRenderProtocol.ITALIC -> StyleSpan(Typeface.ITALIC)
                else -> TypefaceSpan("monospace")
            }
            text.setSpan(style, content.spans[span * 3 + 1] - start, content.spans[span * 3 + 2] - start,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        return text
    }

    private fun dp(value: Int): Int = (value * density + 0.5f).toInt()

    private inner class RowsAdapter : BaseAdapter() {
        override fun getCount(): Int {
            if (!loaded) return 0
            return (section?.blockCount ?: 0) + (if (hasNotice()) 1 else 0) + 1
        }

        override fun getItem(position: Int): Int = position
        override fun getItemId(position: Int): Long = position.toLong()
        override fun getViewTypeCount(): Int = 3
        override fun isEnabled(position: Int): Boolean =
            position == footerRow() && currentSection + 1 < sectionCount

        override fun getItemViewType(position: Int): Int {
            val blocks = section?.blockCount ?: 0
            return when {
                position >= blocks -> NOTE
                imageOrdinals.getOrElse(position) { -1 } >= 0 -> IMAGE
                else -> TEXT
            }
        }

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val content = section
            return when (getItemViewType(position)) {
                IMAGE -> {
                    val row = convertView as? ImageRow ?: ImageRow()
                    row.bind(checkNotNull(content), position, imageOrdinals[position])
                    row
                }
                TEXT -> {
                    val row = convertView as? TextView ?: textRow()
                    bindText(row, checkNotNull(content), position)
                    row
                }
                else -> {
                    val row = convertView as? TextView ?: textRow()
                    bindNote(row, position)
                    row
                }
            }
        }
    }

    private fun textRow() = TextView(context).apply {
        layoutParams = AbsListView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        hyphenationFrequency = Layout.HYPHENATION_FREQUENCY_NORMAL
        breakStrategy = LineBreaker.BREAK_STRATEGY_HIGH_QUALITY
        includeFontPadding = true
    }

    private fun bindText(row: TextView, content: EpubSection, block: Int) {
        val kind = content.blocks[block * 3]
        val scale = when (kind) {
            EpubRenderProtocol.HEADING_1 -> 1.5f
            EpubRenderProtocol.HEADING_2 -> 1.3f
            EpubRenderProtocol.HEADING_3 -> 1.15f
            EpubRenderProtocol.PREFORMATTED -> 0.9f
            else -> 1f
        }
        val heading = kind in EpubRenderProtocol.HEADING_1..EpubRenderProtocol.HEADING_3
        row.setTextSize(TypedValue.COMPLEX_UNIT_SP, baseTextSize() * scale)
        row.typeface = when {
            heading -> Typeface.DEFAULT_BOLD
            kind == EpubRenderProtocol.PREFORMATTED -> Typeface.MONOSPACE
            else -> Typeface.DEFAULT
        }
        row.gravity = Gravity.START
        row.setLineSpacing(0f, if (heading) 1.15f else 1.35f)
        row.setTextColor(ink)
        row.isAccessibilityHeading = heading
        val indent = when (kind) {
            EpubRenderProtocol.QUOTE -> dp(24)
            EpubRenderProtocol.LIST_ITEM -> dp(12)
            else -> 0
        }
        val gap = (row.textSize * if (heading) 0.6f else 0.45f).roundToInt()
        val before = if (heading && block > 0) (row.textSize * 0.8f).roundToInt() else 0
        row.setPaddingRelative(dp(MARGIN) + indent, before, dp(MARGIN) + (if (kind == EpubRenderProtocol.QUOTE) dp(12) else 0), gap)
        row.text = blockText(content, block)
    }

    private fun bindNote(row: TextView, position: Int) {
        row.setTextSize(TypedValue.COMPLEX_UNIT_SP, BASE_TEXT_SP)
        row.typeface = Typeface.DEFAULT
        row.gravity = Gravity.CENTER
        row.setLineSpacing(0f, 1.2f)
        row.isAccessibilityHeading = false
        row.setPaddingRelative(dp(MARGIN), dp(16), dp(MARGIN), dp(24))
        if (position == footerRow()) {
            val hasNext = currentSection + 1 < sectionCount
            row.setTextColor(if (hasNext) ink else muted)
            row.setText(if (hasNext) R.string.next_chapter_row else R.string.end_of_book)
            row.minHeight = dp(64)
        } else {
            row.setTextColor(muted)
            row.setText(if (section == null) R.string.epub_section_unavailable else R.string.epub_section_truncated)
            row.minHeight = 0
        }
    }

    private inner class ImageRow : View(context) {
        private val brush = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        private val bounds = RectF()
        private var entry = -1
        private var shownWidth = 1
        private var shownHeight = 1

        init {
            layoutParams = AbsListView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48))
        }

        fun bind(content: EpubSection, block: Int, ordinal: Int) {
            entry = content.images[ordinal * 3]
            val size = displaySize(content, ordinal)
            shownWidth = size.first
            shownHeight = size.second
            val label = content.text.substring(content.blocks[block * 3 + 1], content.blocks[block * 3 + 2])
            contentDescription = label.ifEmpty { context.getString(R.string.epub_image) }
            val rowHeight = shownHeight + dp(16)
            if (layoutParams.height != rowHeight) {
                layoutParams = AbsListView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, rowHeight)
            }
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            val left = (width - shownWidth) / 2f
            bounds.set(left, dp(8).toFloat(), left + shownWidth, dp(8).toFloat() + shownHeight)
            val bitmap = images.get(entry)?.bitmap
            if (bitmap != null) {
                canvas.drawBitmap(bitmap, null, bounds, brush)
            } else {
                brush.color = muted
                brush.alpha = 48
                canvas.drawRect(bounds, brush)
                brush.alpha = 255
            }
        }
    }

    private companion object {
        const val BASE_TEXT_SP = 16f
        const val MARGIN = 16
        const val TEXT = 0
        const val IMAGE = 1
        const val NOTE = 2
    }
}
