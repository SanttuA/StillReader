package io.github.santtua.stillreader

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Bitmap
import android.os.BadParcelableException
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.RemoteException
import android.os.SharedMemory
import android.system.ErrnoException
import java.util.UUID

internal class EpubInfo(
    val sectionCount: Int,
    val title: String?,
    val cover: Int,
    val coverWidth: Int,
    val coverHeight: Int,
    val toc: List<TocItem>
)

internal class TocItem(val title: String, val section: Int, val depth: Int)

/** The client side of one isolated EPUB renderer. All methods and callbacks use the main thread. */
internal class EpubRenderSession(
    context: Context,
    private val onOpened: (EpubInfo) -> Unit,
    private val onSection: (Int, EpubSection?) -> Unit,
    private val onImage: (Int, Int, Bitmap?) -> Unit,
    private val onFailure: (Int) -> Unit
) : AutoCloseable, ServiceConnection {
    private val app = context.applicationContext
    private val handler = Handler(Looper.getMainLooper())
    private val watchdog = Runnable { fail(R.string.error_renderer_timeout) }
    private val reply = Messenger(Handler(Looper.getMainLooper()) {
        try {
            receive(it)
        } catch (_: BadParcelableException) {
            fail(R.string.error_renderer_stopped)
        }
        true
    })
    private var descriptor: ParcelFileDescriptor? = null
    private var remote: Messenger? = null
    private var bound = false
    private var closed = false
    private var count = 0
    private var workerUid = -1
    private var sequence = 0
    private var pending: Request? = null
    private val images = HashMap<Int, IntArray>()

    private class Request(val id: Int, val type: Int, val index: Int = -1, val width: Int = 0)

    val busy: Boolean get() = closed || pending != null || count == 0

    /** Takes ownership of the descriptor. */
    fun open(fd: ParcelFileDescriptor) {
        check(!closed && descriptor == null)
        descriptor = fd
        bound = try {
            app.bindIsolatedService(
                Intent(app, EpubRenderService::class.java),
                Context.BIND_AUTO_CREATE,
                UUID.randomUUID().toString().replace("-", ""),
                app.mainExecutor,
                this
            )
        } catch (_: IllegalArgumentException) {
            false
        } catch (_: SecurityException) {
            false
        }
        if (bound) watch() else fail(R.string.error_renderer_stopped)
    }

    override fun onServiceConnected(name: ComponentName, service: IBinder) {
        if (closed) return
        val fd = descriptor ?: return
        remote = Messenger(service)
        descriptor = null
        fd.use {
            send(Request(++sequence, EpubRenderProtocol.OPEN), Bundle().apply {
                putParcelable(EpubRenderProtocol.DESCRIPTOR, fd)
            })
        }
    }

    override fun onServiceDisconnected(name: ComponentName) = fail(R.string.error_renderer_stopped)
    override fun onBindingDied(name: ComponentName) = fail(R.string.error_renderer_stopped)
    override fun onNullBinding(name: ComponentName) = fail(R.string.error_renderer_stopped)

    fun section(index: Int): Boolean {
        if (busy || index !in 0 until count) return false
        send(Request(++sequence, EpubRenderProtocol.SECTION, index), Bundle().apply {
            putInt(EpubRenderProtocol.SECTION_INDEX, index)
        })
        return !closed
    }

    /** Requests an image that appeared in a validated section or as the cover. */
    fun image(entry: Int, width: Int): Boolean {
        if (busy || entry !in images || width !in 1..PdfRenderProtocol.MAX_EDGE) return false
        send(Request(++sequence, EpubRenderProtocol.IMAGE, entry, width), Bundle().apply {
            putInt(EpubRenderProtocol.ENTRY, entry)
            putInt(EpubRenderProtocol.REQUEST_WIDTH, width)
        })
        return !closed
    }

    private fun send(request: Request, payload: Bundle) {
        pending = request
        watch()
        try {
            checkNotNull(remote).send(Message.obtain(null, request.type, request.id, 0).apply {
                replyTo = reply
                data = payload
            })
        } catch (_: RemoteException) {
            fail(R.string.error_renderer_stopped)
        }
    }

    private fun receive(message: Message) {
        val payload = message.data
        payload.getParcelable(EpubRenderProtocol.MEMORY, SharedMemory::class.java).use { memory ->
            val request = pending
            if (closed || request == null || message.what != EpubRenderProtocol.RESULT ||
                message.arg1 != request.id || message.arg2 != request.type
            ) return
            val sender = message.sendingUid
            if (sender <= 0 || sender == Process.myUid() || (workerUid != -1 && workerUid != sender)) {
                fail(R.string.error_renderer_stopped)
                return
            }
            workerUid = sender
            pending = null
            handler.removeCallbacks(watchdog)
            val status = payload.getInt(EpubRenderProtocol.STATUS)
            when (request.type) {
                EpubRenderProtocol.OPEN -> {
                    val info = if (status == EpubRenderProtocol.OK && memory == null) decodeInfo(payload) else null
                    when {
                        info != null -> {
                            count = info.sectionCount
                            if (info.cover >= 0) images[info.cover] = intArrayOf(info.coverWidth, info.coverHeight)
                            onOpened(info)
                        }
                        status == EpubRenderProtocol.ENCRYPTED -> fail(R.string.error_epub_protected)
                        else -> fail(R.string.error_invalid_epub)
                    }
                }
                EpubRenderProtocol.SECTION -> when {
                    status == EpubRenderProtocol.UNAVAILABLE && memory == null -> onSection(request.index, null)
                    status != EpubRenderProtocol.OK || memory == null ||
                        payload.getInt(EpubRenderProtocol.SECTION_INDEX, -1) != request.index -> fail(R.string.error_renderer_stopped)
                    else -> {
                        val section = decodeSection(memory, payload)
                        if (section == null) {
                            fail(R.string.error_renderer_stopped)
                        } else {
                            for (index in 0 until section.imageCount) {
                                images[section.images[index * 3]] = intArrayOf(section.images[index * 3 + 1], section.images[index * 3 + 2])
                            }
                            onSection(request.index, section)
                        }
                    }
                }
                EpubRenderProtocol.IMAGE -> when {
                    status == EpubRenderProtocol.UNAVAILABLE && memory == null -> onImage(request.index, request.width, null)
                    status != EpubRenderProtocol.OK || memory == null -> fail(R.string.error_renderer_stopped)
                    else -> {
                        val bitmap = decodeImage(memory, payload, request)
                        if (bitmap == null) fail(R.string.error_renderer_stopped) else onImage(request.index, request.width, bitmap)
                    }
                }
            }
        }
    }

    private fun decodeInfo(payload: Bundle): EpubInfo? {
        val sections = payload.getInt(EpubRenderProtocol.COUNT)
        val titles = payload.getStringArray(EpubRenderProtocol.TOC_TITLES) ?: return null
        val targets = payload.getIntArray(EpubRenderProtocol.TOC_SECTIONS) ?: return null
        val depths = payload.getIntArray(EpubRenderProtocol.TOC_DEPTHS) ?: return null
        val cover = payload.getInt(EpubRenderProtocol.COVER, -1)
        val coverWidth = payload.getInt(EpubRenderProtocol.COVER_WIDTH)
        val coverHeight = payload.getInt(EpubRenderProtocol.COVER_HEIGHT)
        val title = payload.getString(EpubRenderProtocol.TITLE)
        if (sections !in 1..EpubRenderProtocol.MAX_SECTIONS || titles.size > EpubRenderProtocol.MAX_TOC ||
            targets.size != titles.size || depths.size != titles.size ||
            cover !in -1 until EpubArchive.MAX_ENTRIES ||
            (cover >= 0 && !PdfRenderProtocol.acceptsPageSize(coverWidth, coverHeight)) ||
            (title != null && title.length > EpubRenderProtocol.MAX_TITLE)
        ) return null
        val toc = ArrayList<TocItem>(titles.size)
        for (index in titles.indices) {
            val label = titles[index]
            if (label == null || label.length > EpubRenderProtocol.MAX_TOC_TITLE ||
                targets[index] !in 0 until sections || depths[index] !in 0..EpubRenderProtocol.MAX_TOC_DEPTH
            ) return null
            toc += TocItem(cleanBookTitle(label) ?: continue, targets[index], depths[index])
        }
        return EpubInfo(sections, cleanBookTitle(title), cover, coverWidth, coverHeight, toc)
    }

    private fun decodeSection(memory: SharedMemory, payload: Bundle): EpubSection? {
        val buffer = try {
            memory.mapReadOnly()
        } catch (_: ErrnoException) {
            return null
        }
        try {
            return EpubRenderProtocol.decode(
                buffer,
                payload.getInt(EpubRenderProtocol.TEXT_LENGTH, -1),
                payload.getInt(EpubRenderProtocol.BLOCK_COUNT, -1),
                payload.getInt(EpubRenderProtocol.SPAN_COUNT, -1),
                payload.getInt(EpubRenderProtocol.IMAGE_COUNT, -1),
                payload.getBoolean(EpubRenderProtocol.TRUNCATED)
            )
        } catch (_: RuntimeException) {
            return null
        } finally {
            SharedMemory.unmap(buffer)
        }
    }

    private fun decodeImage(memory: SharedMemory, payload: Bundle, request: Request): Bitmap? {
        val intrinsic = images[request.index] ?: return null
        if (payload.getInt(EpubRenderProtocol.ENTRY, -1) != request.index ||
            payload.getInt(EpubRenderProtocol.INTRINSIC_WIDTH) != intrinsic[0] ||
            payload.getInt(EpubRenderProtocol.INTRINSIC_HEIGHT) != intrinsic[1]
        ) return null
        val expected = PdfRenderProtocol.rasterSize(intrinsic[0], intrinsic[1], request.width)
        if (payload.getInt(EpubRenderProtocol.WIDTH) != expected.width ||
            payload.getInt(EpubRenderProtocol.HEIGHT) != expected.height ||
            PdfRenderProtocol.byteCount(expected.width, expected.height) != memory.size
        ) return null
        val buffer = try {
            memory.mapReadOnly()
        } catch (_: ErrnoException) {
            return null
        }
        try {
            val bitmap = Bitmap.createBitmap(expected.width, expected.height, Bitmap.Config.ARGB_8888)
            if (bitmap.byteCount != memory.size) {
                bitmap.recycle()
                return null
            }
            bitmap.copyPixelsFromBuffer(buffer)
            return bitmap
        } finally {
            SharedMemory.unmap(buffer)
        }
    }

    private fun watch() {
        handler.removeCallbacks(watchdog)
        handler.postDelayed(watchdog, 15_000)
    }

    private fun fail(message: Int) {
        if (closed) return
        close()
        onFailure(message)
    }

    override fun close() {
        if (closed) return
        closed = true
        handler.removeCallbacks(watchdog)
        pending = null
        descriptor?.close()
        descriptor = null
        remote = null
        if (bound) app.unbindService(this)
        bound = false
    }
}
