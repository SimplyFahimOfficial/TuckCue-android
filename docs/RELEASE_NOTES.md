# Release notes

## 0.6.0 (version code 6)

Not released: there is no signed APK, and nothing has run on a phone or against a live AI provider.

**New**

- Start days, blocked tasks, custom fields, covers, manual order in collections and a preview before merging.
- CSV and JSON link import, and saving the links written in a note.
- Search finds other words for the same thing; long recordings are transcribed in approved parts.
- Save an unencrypted copy of any stored file. Tap a tag to list it. Create is on every tab.
- A reminder can keep its time zone. Done on a one-off reminder completes its task.
- An edited note offers to update the task made from it. An AI reading of a picture can set the item's type and title.

**Fixed**

- A paused recording stays paused, and a change saved while a request connects stops it.
- The owner's "Retrieve" no longer lets a redirect reach a signed or private link.
- Undo keeps a collection's order, restored study cards and plan lines are searchable, and replacing a cover during export no longer fails it.
- Texts about private items now say that a reviewed and ticked recording or picture is sent whole.

**Upgrading and recovery**

- The database upgrades in place from any earlier schema.
- Backups are now format 6. This version restores formats 1 to 5; 0.5.0 and earlier cannot restore format 6.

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
