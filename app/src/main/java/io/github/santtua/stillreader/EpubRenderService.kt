package io.github.santtua.stillreader

import android.app.Service
import android.content.Intent
import android.graphics.Bitmap
import android.os.BadParcelableException
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Message
import android.os.Messenger
import android.os.ParcelFileDescriptor
import android.os.RemoteException
import android.os.SharedMemory
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.FileDescriptor
import java.io.IOException
import java.io.InterruptedIOException

/** Parses one EPUB in an isolated process. It receives a read-only descriptor and no URI, path, or app data. */
class EpubRenderService : Service() {
    private lateinit var worker: HandlerThread
    private lateinit var handler: Handler
    private lateinit var inbox: Messenger
    private var descriptor: ParcelFileDescriptor? = null
    private var document: EpubDocument? = null

    override fun onCreate() {
        super.onCreate()
        worker = HandlerThread("epub-renderer").apply { start() }
        handler = Handler(worker.looper) { request ->
            try {
                handle(request)
            } catch (_: BadParcelableException) {
                // The client times out and closes an invalid session.
            }
            true
        }
        inbox = Messenger(handler)
    }

    override fun onBind(intent: Intent): IBinder = inbox.binder

    override fun onDestroy() {
        handler.post {
            document = null
            descriptor?.close()
            descriptor = null
        }
        worker.quitSafely()
        super.onDestroy()
    }

    private fun handle(request: Message) {
        val reply = request.replyTo
        if (request.sendingUid != applicationInfo.uid || reply == null || request.arg1 <= 0) return

        val payload = when (request.what) {
            EpubRenderProtocol.OPEN -> open(request.data)
            EpubRenderProtocol.SECTION -> section(request.data)
            EpubRenderProtocol.IMAGE -> image(request.data)
            else -> return
        }
        try {
            reply.send(Message.obtain(null, EpubRenderProtocol.RESULT, request.arg1, request.what).apply {
                data = payload
            })
        } catch (_: RemoteException) {
            // The reader may have closed while parsing.
        } finally {
            payload.getParcelable(EpubRenderProtocol.MEMORY, SharedMemory::class.java)?.close()
        }
    }

    private fun open(data: Bundle): Bundle {
        val fd = data.getParcelable(EpubRenderProtocol.DESCRIPTOR, ParcelFileDescriptor::class.java)
            ?: return result(EpubRenderProtocol.UNREADABLE)
        return fd.use {
            if (descriptor != null) return@use result(EpubRenderProtocol.UNREADABLE)
            var owned: ParcelFileDescriptor? = null
            try {
                val flags = Os.fcntlInt(fd.fileDescriptor, OsConstants.F_GETFL, 0)
                val stat = Os.fstat(fd.fileDescriptor)
                if (flags and OsConstants.O_ACCMODE != OsConstants.O_RDONLY || !OsConstants.S_ISREG(stat.st_mode)) {
                    return@use result(EpubRenderProtocol.UNREADABLE)
                }
                owned = ParcelFileDescriptor.dup(fd.fileDescriptor)
                val opened = EpubDocument.open(EpubArchive.open(DescriptorSource(owned.fileDescriptor, stat.st_size)))
                val coverSize = opened.coverSize()
                descriptor = owned
                document = opened
                owned = null
                result(EpubRenderProtocol.OK).apply {
                    putInt(EpubRenderProtocol.COUNT, opened.sectionCount)
                    putString(EpubRenderProtocol.TITLE, opened.title)
                    putInt(EpubRenderProtocol.COVER, if (coverSize == null) -1 else opened.cover)
                    putInt(EpubRenderProtocol.COVER_WIDTH, coverSize?.get(0) ?: 0)
                    putInt(EpubRenderProtocol.COVER_HEIGHT, coverSize?.get(1) ?: 0)
                    putStringArray(EpubRenderProtocol.TOC_TITLES, opened.toc.map { it.title }.toTypedArray())
                    putIntArray(EpubRenderProtocol.TOC_SECTIONS, opened.toc.map { it.section }.toIntArray())
                    putIntArray(EpubRenderProtocol.TOC_DEPTHS, opened.toc.map { it.depth }.toIntArray())
                }
            } catch (failure: EpubException) {
                result(if (failure.status == EpubRenderProtocol.ENCRYPTED) failure.status else EpubRenderProtocol.UNREADABLE)
            } catch (_: IOException) {
                result(EpubRenderProtocol.UNREADABLE)
            } catch (_: ErrnoException) {
                result(EpubRenderProtocol.UNREADABLE)
            } catch (_: RuntimeException) {
                result(EpubRenderProtocol.UNREADABLE)
            } finally {
                owned?.close()
            }
        }
    }

    private fun section(data: Bundle): Bundle {
        val opened = document ?: return result(EpubRenderProtocol.UNAVAILABLE)
        val index = data.getInt(EpubRenderProtocol.SECTION_INDEX, -1)
        if (index !in 0 until opened.sectionCount) return result(EpubRenderProtocol.UNAVAILABLE)
        val section = try {
            opened.section(index)
        } catch (_: RuntimeException) {
            return result(EpubRenderProtocol.UNAVAILABLE)
        }
        val bytes = EpubRenderProtocol.byteCount(section.text.length, section.blockCount, section.spanCount, section.imageCount)
        return try {
            val memory = SharedMemory.create("epub-section", bytes)
            try {
                val buffer = memory.mapReadWrite()
                try {
                    EpubRenderProtocol.encode(section, buffer)
                } finally {
                    SharedMemory.unmap(buffer)
                }
                check(memory.setProtect(OsConstants.PROT_READ))
            } catch (failure: Exception) {
                memory.close()
                throw failure
            }
            result(EpubRenderProtocol.OK).apply {
                putInt(EpubRenderProtocol.SECTION_INDEX, index)
                putInt(EpubRenderProtocol.TEXT_LENGTH, section.text.length)
                putInt(EpubRenderProtocol.BLOCK_COUNT, section.blockCount)
                putInt(EpubRenderProtocol.SPAN_COUNT, section.spanCount)
                putInt(EpubRenderProtocol.IMAGE_COUNT, section.imageCount)
                putBoolean(EpubRenderProtocol.TRUNCATED, section.truncated)
                putParcelable(EpubRenderProtocol.MEMORY, memory)
            }
        } catch (_: ErrnoException) {
            result(EpubRenderProtocol.UNAVAILABLE)
        } catch (_: IllegalStateException) {
            result(EpubRenderProtocol.UNAVAILABLE)
        }
    }

    private fun image(data: Bundle): Bundle {
        val opened = document ?: return result(EpubRenderProtocol.UNAVAILABLE)
        val entry = data.getInt(EpubRenderProtocol.ENTRY, -1)
        val width = data.getInt(EpubRenderProtocol.REQUEST_WIDTH)
        if (width !in 1..PdfRenderProtocol.MAX_EDGE) return result(EpubRenderProtocol.UNAVAILABLE)
        val bitmap = try {
            opened.image(entry, width)
        } catch (_: IOException) {
            null
        } catch (_: RuntimeException) {
            null
        } ?: return result(EpubRenderProtocol.UNAVAILABLE)
        val size = opened.imageSize(entry) ?: return result(EpubRenderProtocol.UNAVAILABLE)
        return try {
            result(EpubRenderProtocol.OK).apply {
                putInt(EpubRenderProtocol.ENTRY, entry)
                putInt(EpubRenderProtocol.INTRINSIC_WIDTH, size[0])
                putInt(EpubRenderProtocol.INTRINSIC_HEIGHT, size[1])
                putInt(EpubRenderProtocol.WIDTH, bitmap.width)
                putInt(EpubRenderProtocol.HEIGHT, bitmap.height)
                putParcelable(EpubRenderProtocol.MEMORY, share(bitmap))
            }
        } catch (_: ErrnoException) {
            result(EpubRenderProtocol.UNAVAILABLE)
        } catch (_: IllegalStateException) {
            result(EpubRenderProtocol.UNAVAILABLE)
        } finally {
            bitmap.recycle()
        }
    }

    private fun share(bitmap: Bitmap): SharedMemory {
        val bytes = checkNotNull(PdfRenderProtocol.byteCount(bitmap.width, bitmap.height))
        check(bitmap.byteCount == bytes)
        val memory = SharedMemory.create("epub-image", bytes)
        try {
            val writable = memory.mapReadWrite()
            try {
                bitmap.copyPixelsToBuffer(writable)
            } finally {
                SharedMemory.unmap(writable)
            }
            check(memory.setProtect(OsConstants.PROT_READ))
            return memory
        } catch (failure: Exception) {
            memory.close()
            throw failure
        }
    }

    private fun result(status: Int): Bundle =
        Bundle().apply { putInt(EpubRenderProtocol.STATUS, status) }

    private class DescriptorSource(private val fd: FileDescriptor, override val size: Long) : ByteSource {
        override fun read(position: Long, buffer: ByteArray, offset: Int, length: Int): Int = try {
            Os.pread(fd, buffer, offset, length, position)
        } catch (_: ErrnoException) {
            throw EpubException(EpubRenderProtocol.UNREADABLE)
        } catch (_: InterruptedIOException) {
            throw EpubException(EpubRenderProtocol.UNREADABLE)
        }
    }
}
