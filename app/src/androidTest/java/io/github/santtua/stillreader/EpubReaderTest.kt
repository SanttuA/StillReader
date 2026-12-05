package io.github.santtua.stillreader

import android.content.ContentValues
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.SystemClock
import android.provider.MediaStore
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayOutputStream
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class EpubReaderTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val resolver = context.contentResolver

    @Test
    fun opensReflowableTextNavigatesSectionsAndSavesTheBook() = withEpub(epub()) { uri ->
        val original = read(uri)
        withActivity(viewIntent(uri)) { activity ->
            awaitReader(activity, 2)
            // A temporary view grant is not kept, so store a private copy as the PDF tests do.
            click(activity, R.string.save_pdf_copy)
            val reader = awaitReader(activity, 2)
            expect("The first section text was not shown") { shown(activity, "Synthetic opening paragraph.") }
            expect("Scripts or styles leaked into the text") {
                !shown(activity, "leaked()") && !shown(activity, "color: red")
            }
            expect("The inline image did not render") { reader.childCount > 0 && imageRendered(reader) }
            click(activity, R.string.next_chapter)
            expect("Next section did not load") {
                reader.currentSection == 1 && shown(activity, "Second section body.")
            }
            click(activity, R.string.larger_text)
            expect("Larger text did not change the text scale") { reader.zoom > 1f }
            clickText(activity, context.getString(R.string.chapter_position, 2, 2))
            clickDialogItem("Opening")
            expect("The contents entry did not open the first section") { reader.currentSection == 0 }
            click(activity, R.string.next_chapter)
            expect("Second section did not reload") { shown(activity, "Second section body.") }
            click(activity, R.string.library_title)
        }
        val book = libraryBooks().single { it.uri == uri }
        try {
            assertEquals(DocumentFormat.EPUB, book.format)
            assertEquals("Synthetic EPUB fixture", book.title)
            assertEquals(2, book.pageCount)
            assertEquals(1, book.position.page)
            assertTrue(book.position.zoom > 1f)
            assertTrue(book.hasCover)
            withActivity(Intent(Intent.ACTION_MAIN)) { activity ->
                expect("The library did not show section progress") {
                    shown(activity, context.getString(R.string.book_chapter_progress, 2, 2))
                }
                clickText(activity, context.getString(R.string.resume_book, book.title))
                val reader = awaitReader(activity, 2)
                expect("The saved section and text size were not restored") {
                    reader.currentSection == 1 && reader.zoom > 1f && shown(activity, "Second section body.")
                }
                click(activity, R.string.library_title)
            }
        } finally {
            val reply = ArrayBlockingQueue<Boolean>(1)
            BookLibrary.get(context).remove(book) { reply.offer(it) }
            assertTrue(reply.poll(5, TimeUnit.SECONDS) == true)
        }
        assertArrayEquals(original, read(uri))
    }

    @Test
    fun reportsDrmProtectedAndDamagedBooks() {
        withEpub(epub(encrypted = true)) { uri ->
            withActivity(viewIntent(uri)) { activity ->
                expect("A DRM book was not reported") { shown(activity, context.getString(R.string.error_epub_protected)) }
            }
        }
        withEpub(zip(mapOf("mimetype" to "application/epub+zip".toByteArray()))) { uri ->
            withActivity(viewIntent(uri)) { activity ->
                expect("A book without a package was not reported") {
                    shown(activity, context.getString(R.string.error_invalid_epub))
                }
            }
        }
        withEpub(epub(entityBomb = true)) { uri ->
            withActivity(viewIntent(uri)) { activity ->
                expect("A package with entity declarations was accepted") {
                    shown(activity, context.getString(R.string.error_invalid_epub))
                }
            }
        }
    }

    private fun epub(encrypted: Boolean = false, entityBomb: Boolean = false): ByteArray {
        val cover = ByteArrayOutputStream().also { output ->
            val image = Bitmap.createBitmap(40, 60, Bitmap.Config.ARGB_8888)
            image.eraseColor(Color.BLUE)
            image.compress(Bitmap.CompressFormat.PNG, 100, output)
            image.recycle()
        }.toByteArray()
        val doctype = if (entityBomb) "<!DOCTYPE package [<!ENTITY a \"aaaaaaaa\"><!ENTITY b \"&a;&a;&a;&a;\">]>" else ""
        val files = linkedMapOf(
            "mimetype" to "application/epub+zip".toByteArray(),
            "META-INF/container.xml" to """
                <?xml version="1.0"?>
                <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
                  <rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles>
                </container>
            """.trimIndent().toByteArray(),
            "OEBPS/content.opf" to """
                <?xml version="1.0" encoding="UTF-8"?>$doctype
                <package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="id">
                  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                    <dc:identifier id="id">synthetic</dc:identifier>
                    <dc:title>Synthetic EPUB fixture</dc:title>
                  </metadata>
                  <manifest>
                    <item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>
                    <item id="one" href="text/one.xhtml" media-type="application/xhtml+xml"/>
                    <item id="two" href="text/two.xhtml" media-type="application/xhtml+xml"/>
                    <item id="cover" href="images/cover.png" media-type="image/png" properties="cover-image"/>
                  </manifest>
                  <spine><itemref idref="one"/><itemref idref="two"/></spine>
                </package>
            """.trimIndent().toByteArray(),
            "OEBPS/nav.xhtml" to """
                <?xml version="1.0" encoding="UTF-8"?>
                <html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops"><body>
                  <nav epub:type="toc"><ol>
                    <li><a href="text/one.xhtml">Opening</a></li>
                    <li><a href="text/two.xhtml#part">Second part</a></li>
                  </ol></nav>
                </body></html>
            """.trimIndent().toByteArray(),
            "OEBPS/text/one.xhtml" to """
                <?xml version="1.0" encoding="UTF-8"?>
                <!DOCTYPE html>
                <html xmlns="http://www.w3.org/1999/xhtml"><head><title>One</title>
                <style>p { color: red }</style><script>leaked()</script></head><body>
                  <h1>Opening</h1>
                  <p>Synthetic opening <i>paragraph</i>.</p>
                  <p><img src="../images/cover.png" alt="A blue rectangle"/></p>
                  <ul><li>First&nbsp;item</li><li>Second item</li></ul>
                </body></html>
            """.trimIndent().toByteArray(),
            "OEBPS/text/two.xhtml" to """
                <?xml version="1.0" encoding="UTF-8"?>
                <html xmlns="http://www.w3.org/1999/xhtml"><body>
                  <h2 id="part">Second part</h2><p>Second section body.</p>
                  <p><img src="https://example.invalid/remote.png" alt="Remote image"/></p>
                </body></html>
            """.trimIndent().toByteArray(),
            "OEBPS/images/cover.png" to cover
        )
        if (encrypted) {
            files["META-INF/encryption.xml"] = """
                <?xml version="1.0"?>
                <encryption xmlns="urn:oasis:names:tc:opendocument:xmlns:container" xmlns:enc="http://www.w3.org/2001/04/xmlenc#">
                  <enc:EncryptedData><enc:CipherData><enc:CipherReference URI="OEBPS/text/one.xhtml"/></enc:CipherData></enc:EncryptedData>
                </encryption>
            """.trimIndent().toByteArray()
        }
        return zip(files)
    }

    private fun zip(files: Map<String, ByteArray>): ByteArray {
        val output = ByteArrayOutputStream()
        ZipOutputStream(output).use { zip ->
            for ((name, data) in files) {
                val entry = ZipEntry(name)
                if (name == "mimetype") {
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

    private fun imageRendered(reader: EpubReaderView): Boolean {
        val row = (0 until reader.childCount).map(reader::getChildAt).firstOrNull {
            it !is TextView && it.contentDescription?.toString() == "A blue rectangle"
        } ?: return false
        if (row.width <= 0 || row.height <= 0) return false
        val pixel = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
        return try {
            val canvas = android.graphics.Canvas(pixel)
            canvas.translate(-row.width / 2f, -row.height / 2f)
            row.draw(canvas)
            pixel.getPixel(0, 0) == Color.BLUE
        } finally {
            pixel.recycle()
        }
    }

    private fun clickDialogItem(label: String) {
        val until = SystemClock.uptimeMillis() + 10_000L
        do {
            val root = instrumentation.uiAutomation.rootInActiveWindow
            val node = root?.findAccessibilityNodeInfosByText(label)?.firstOrNull { it.text?.toString()?.trim() == label }
            var item = node
            while (item != null) {
                if (item.isClickable && item.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK)) return
                item = item.parent
            }
            SystemClock.sleep(75)
        } while (SystemClock.uptimeMillis() < until)
        throw AssertionError("The contents dialog did not show \"$label\".")
    }

    private fun awaitReader(activity: MainActivity, sections: Int): EpubReaderView {
        lateinit var reader: EpubReaderView
        expect("The EPUB reader did not open") {
            reader = checkNotNull(views(activity.window.decorView).filterIsInstance<EpubReaderView>().firstOrNull())
            reader.visibility == View.VISIBLE && reader.sectionCount == sections && reader.sectionReady
        }
        return reader
    }

    private fun shown(activity: MainActivity, text: String): Boolean =
        views(activity.window.decorView).filterIsInstance<TextView>().any { it.isShown && it.text.toString().contains(text) }

    private fun click(activity: MainActivity, label: Int) = clickText(activity, context.getString(label))

    private fun clickText(activity: MainActivity, text: String) {
        expect("The button \"$text\" was not available") {
            views(activity.window.decorView).filterIsInstance<Button>().any { it.isShown && it.isEnabled && it.text.toString() == text }
        }
        instrumentation.runOnMainSync {
            views(activity.window.decorView).filterIsInstance<Button>()
                .first { it.isShown && it.text.toString() == text }.performClick()
        }
    }

    private fun libraryBooks(): List<Book> {
        val reply = ArrayBlockingQueue<List<Book>>(1)
        BookLibrary.get(context).list { reply.offer(it.orEmpty()) }
        return checkNotNull(reply.poll(5, TimeUnit.SECONDS))
    }

    private fun views(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (i in 0 until view.childCount) yieldAll(views(view.getChildAt(i)))
    }

    private fun expect(message: String, predicate: () -> Boolean) {
        val until = SystemClock.uptimeMillis() + 20_000L
        do {
            var matched = false
            instrumentation.runOnMainSync { matched = predicate() }
            if (matched) return
            SystemClock.sleep(40)
        } while (SystemClock.uptimeMillis() < until)
        throw AssertionError(message)
    }

    private fun viewIntent(uri: Uri): Intent = Intent(Intent.ACTION_VIEW)
        .setClass(context, MainActivity::class.java)
        .setDataAndType(uri, EPUB_MIME)
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)

    private fun withActivity(intent: Intent, block: (MainActivity) -> Unit) {
        val activity = instrumentation.startActivitySync(
            intent.setClass(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ) as MainActivity
        try {
            block(activity)
        } finally {
            instrumentation.runOnMainSync { activity.finish() }
            instrumentation.waitForIdleSync()
        }
    }

    private fun withEpub(bytes: ByteArray, block: (Uri) -> Unit) {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "stillreader-test-${SystemClock.uptimeMillis()}.epub")
            put(MediaStore.MediaColumns.MIME_TYPE, EPUB_MIME)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = checkNotNull(resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values))
        try {
            checkNotNull(resolver.openOutputStream(uri)).use { it.write(bytes) }
            resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            block(uri)
        } finally {
            resolver.delete(uri, null, null)
        }
    }

    private fun read(uri: Uri): ByteArray = checkNotNull(resolver.openInputStream(uri)).use { it.readBytes() }

    private companion object {
        const val EPUB_MIME = "application/epub+zip"
    }
}
