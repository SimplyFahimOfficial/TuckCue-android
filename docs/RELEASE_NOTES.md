# Release notes

## 0.5.0 (version code 5)

Not released: there is no signed APK, and nothing has run on a phone or against a live AI provider. CI attaches a debug APK whose signing key changes between runs, so export a backup before replacing one.

**New**

- Read text from pictures and chosen areas; record and play audio; play video and read frames; view and search PDF pages; read EPUB and XLSX.
- Transcribe recordings and describe pictures with your own provider key, after reviewing exactly what is sent.
- Typed entries (recipes, films, books, places and more), links between items, smart collections, grocery lists, study cards and plans.
- Ask questions in English, Hindi or Bengali and open the sources.
- Optional resurfacing, launcher shortcuts and a capture widget.

**Upgrading and recovery**

- The database upgrades in place from any earlier schema. Search is reindexed once in the background.
- Backups are now format 5. This version restores formats 1 to 4; earlier versions cannot restore format 5.
- New permission: microphone, asked when you first record.
