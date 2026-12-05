package io.github.santtua.stillreader

internal enum class DocumentFormat(val mime: String, val extension: String) {
    PDF("application/pdf", "pdf"),
    EPUB("application/epub+zip", "epub");

    companion object {
        val MIME_TYPES = entries.map { it.mime }.toTypedArray()

        fun stored(value: String?): DocumentFormat = entries.firstOrNull { it.name == value } ?: PDF

        /** Chooses a parser from the file signature. Unknown content goes to the PDF renderer, which rejects it. */
        fun sniff(header: ByteArray, length: Int): DocumentFormat =
            if (length >= 4 && header[0] == 'P'.code.toByte() && header[1] == 'K'.code.toByte() &&
                header[2] == 3.toByte() && header[3] == 4.toByte()
            ) EPUB else PDF
    }
}
