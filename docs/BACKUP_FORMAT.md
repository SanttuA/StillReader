# Reading backup format

Use **Settings → Export reading backup** to save a UTF-8 JSON file through the Android system picker. Keep the file in a location you trust. It contains book titles, last-opened dates, positions, and per-book reading preferences in plain text.

On another installation, choose **Settings → Restore reading backup**, select the file, and confirm. Restore uses the book's portable ID. A matching library entry keeps its existing document access and takes the backed-up reading state. A new entry shows **Locate file** so you can select its source again. Restore never opens a document from a backup and never grants file access. If a destination library already contains the same PDF under a different portable ID, the picker reports the duplicate when you try to link it. Restoring before linking those PDFs avoids this conflict.

## Version 2

Exports use version 2. Restore also accepts version 1 files, in which every book is a PDF and has no `format` field.

```json
{
  "format": "StillReader",
  "version": 2,
  "books": [
    {
      "id": "a0123456789abcdef0123456789abcde",
      "title": "Sample.pdf",
      "format": "PDF",
      "pageCount": 80,
      "lastOpened": 1770000000000,
      "position": [15, 15, 0.25, 1.5, 0.5],
      "comfort": ["SEPIA", true, false, true, 5]
    }
  ]
}
```

- `id` is a stable, random 32-character lowercase hexadecimal value. It contains no source-file location.
- `title` is the display name, limited to 160 characters after sanitization. `format` is `PDF` or `EPUB` and is required in version 2. `pageCount` is the number of PDF pages or EPUB sections (at most 10,000 sections). `lastOpened` is a UTC Unix timestamp in milliseconds.
- For a PDF, `position` contains the zero-based current page and scroll anchor, the fractional offset within the anchor page, zoom from 1 to 4, and horizontal pan from 0 to 1. For an EPUB, it contains the zero-based section, the first visible text block (below 50,000), the fractional offset within that block, the text scale from 1 to 3, and an unused pan value. Restore keeps an existing book's position when the backup describes the other format.
- `comfort` contains the theme, page recoloring, fit-to-page, keep-screen-awake, and margin crop. Themes are `SYSTEM`, `LIGHT`, `DARK`, `SEPIA`, or `HIGH_CONTRAST`. The crop percentage per edge is 0, 5, or 10.
- The parser accepts up to 4 MiB and 5,000 entries per file. It rejects duplicate IDs, duplicate or unknown fields, unsupported versions, and invalid values before any database changes. Restore applies the validated records in one transaction.

Exports omit document contents, private copies, thumbnails, paths, document URIs, access grants, search terms, and app-wide preferences.
