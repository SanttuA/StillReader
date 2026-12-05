# Architecture

StillReader is a single native Android module with a Kotlin Activity and platform views. Android 15 is the minimum. The build compiles and targets API 37.

## Documents and library

The system picker requests a device-local, openable PDF or EPUB. File managers can open the same Activity with an application/pdf or application/epub+zip content URI and a read grant. The app checks the URI and opens a read-only, seekable file descriptor on a bounded background worker. It reads the first four bytes to choose a renderer: a ZIP signature selects the EPUB renderer and anything else goes to the PDF renderer, which rejects non-PDF content. The renderer receives the descriptor alone.

The library takes a read-only persisted grant when the provider offers one. A temporary grant can be used to read until the session ends. The user can choose to copy a PDF into StillReader’s private storage, including from a non-seekable provider that supplies a readable stream. Copies are staged, limited to 1 GiB and available disk space, and kept after the renderer validates the document. The original file is opened read-only. [Android Storage Access Framework](https://developer.android.com/training/data-storage/shared/documents-files)

A private SQLite database (schema version 4) stores one book per selected URI with its format, sanitized display name, optional cover, page or section count, date last opened, and reading state. For an EPUB, the stored page is the section, the anchor is the first visible text block, the offset is the fraction within that block, and zoom is the text scale from 1 to 3. A position saved for one format is not reused if the same URI later opens as the other format. PdfRenderer provides no reliable author metadata for this reader. The shelf supports title search, recent or alphabetical order, list and grid layouts, and a resume button. Books whose source cannot be opened can be relinked through the picker. Removing a book deletes its app-owned copy before deleting the library entry and releasing its grant. If the copy cannot be deleted, the entry remains available for retry.

The app saves position, offset within the current page, zoom, and horizontal pan periodically and when leaving the reader. It saves the theme, optional page recoloring, page fit, margin crop, and screen-awake preference separately for each library book. The Activity saves the current reader state and any in-progress open, copy, or relink request across recreation. Library information and copies remain on the device.

## Manual backup and storage

The system picker creates a new local JSON file for export and supplies read access for restore. Backup file I/O runs off the main and database threads. The app validates the entire input within fixed byte and book limits before showing the restore confirmation. A single SQLite transaction applies validated rows by stable portable ID. Relinking a restored entry requires selecting a PDF through the system picker. [Backup format](BACKUP_FORMAT.md)

App settings can clear cover thumbnails or delete library rows, saved progress, and app-private PDF copies. Deleting the library releases its persistent read grants. Reading defaults live in private preferences and apply when opening a new book.

## PDF rendering

The reader binds explicitly to a private isolated Android service for the current document. The service checks the caller UID and descriptor, then uses platform PdfRenderer on one worker thread. It returns a page count and bounded page rasters through read-only shared memory. The client validates request IDs, worker UID, dimensions, and buffer length before mapping a raster. The service receives no URI, path, or app data. [Android PDF framework](https://developer.android.com/develop/ui/views/layout/pdf/pdf-viewer)

A native scrolling list requests visible pages one at a time and caches up to 32 MiB of rasters in memory. Each raster is limited to 2,048 pixels per edge and 8 MiB. The app generates a small cached cover when page one is rendered. Zoom may scale existing pixels while a sharper raster is prepared. A renderer timeout or disconnect closes the current session. Native calls may run until the system reclaims the isolated process.

## EPUB rendering

No third-party EPUB engine or WebView is used. The reader binds to a second private isolated service, EpubRenderService, for each EPUB. The service checks the caller UID and descriptor and parses on one worker thread.

- A bounded ZIP reader uses positional reads on the descriptor. It reads only the central directory, supports stored and deflated entries, verifies CRC-32, and rejects ZIP64, multi-disk, encrypted, duplicate, and inconsistent entries. It allows at most 20,000 entries, 8 MiB per XML document, and 16 MiB per image. Each entry is inflated only up to its declared size.
- The platform XmlPullParser reads container.xml, the OPF package, and the EPUB 3 navigation document or EPUB 2 NCX. Documents that declare XML entities are rejected before parsing. Common HTML character entities are predefined. Archive paths are resolved and normalized in memory. External, escaping, and empty references are ignored.
- A book whose spine documents are listed in META-INF/encryption.xml is reported as protected.
- Each section is converted into plain text plus typed blocks (heading levels, paragraph, quote, list item, preformatted, and image) and inline bold, italic, and monospace ranges. Scripts, styles, media, forms, MathML, and ruby annotations are dropped. A section is limited to 1,000,000 characters, 50,000 blocks, 100,000 style ranges, and 256 images. Truncated sections are marked.
- Section data is returned through read-only shared memory. The client validates the size, a magic value, every block and style range, and every image size before use. Spans must stay within one text block.
- Raster images (JPEG, PNG, GIF, WebP, and BMP) are decoded with BitmapFactory in the isolated process, onto white, at no more than 2,048 pixels per edge and the same pixel limit as PDF pages. Only images already referenced by a parsed section or the cover may be requested. The client checks the expected raster size before mapping it.

The reader shows one section at a time in a native list with one row per block. It loads the current section first, then the cover thumbnail when needed, then visible images, one request at a time. Images are cached up to 24 MiB. The table of contents maps entries to sections. In-page fragments are ignored. The text uses the system font scaled by the book's text size, so the system font size setting still applies.

## Search and reading comfort

The isolated renderer searches one page at a time using the platform `PdfRenderer.Page.searchText` API. The UI prioritizes visible page renders between searches. The service uses text presence to distinguish image-only pages from pages with embedded text. It sends bounded match rectangles and a text-presence flag over IPC. It keeps extracted text inside the renderer. Search retains up to 256 matches per page, 1,000 per document, and eight rectangles per match. Cancellation drops queued searches and ignores a pending result. Native calls can finish or time out after cancellation.

PDF search is unavailable for EPUBs in this release. Reading themes tint the reader controls and set EPUB text and paper colors. The EPUB reading settings hide PDF-only options and keep their saved values. Original PDF colors are the default. Optional GPU recoloring primarily changes neutral tones, including grayscale photos and illustrations. Fit-to-page and fit-to-width work with manual zoom. Manual cropping hides an equal 5% or 10% on each edge and temporarily shows the whole page when a selected match lies outside the visible area.
