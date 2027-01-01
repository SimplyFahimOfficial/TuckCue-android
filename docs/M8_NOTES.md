# M8 notes: organization and personal planning

No schema change. Typed details are JSON in `entries.fields`; links, saved searches, cards and plan entries use the schema 7 tables. No new dependency.

## Implemented

| Area | Behaviour | Code |
|---|---|---|
| Types | Set, change and remove on the item screen, with status and per-type details. A type is suggested from a page recipe, an "Ingredients" heading, the link's host, a file kind or a retrieved article, and applied only on tap. Prices, addresses and dates read from the item can be copied into a field by tapping | `ui/KnowledgeSection.kt`, `planning/EntryTypes.kt` |
| Type screens | One per type, from type chips with counts in the Library. Random pick for films, series and books | `ui/TypeScreen.kt`, `ui/OrganizeSection.kt` |
| Links | Related items and backlinks with navigation and removal; `PART_OF` for projects; `EXTRACTED_FROM` on grocery lists and plan checklists. A card and a plan entry point at their item directly | `planning/Organizer.kt` |
| Smart collections | "Save search" in the Library; open, rename, delete | `ui/OrganizeSection.kt` |
| Grocery list | Ingredients from the typed details, else the page recipe, else the item's "Ingredients" section. Serving scaling, one or several recipes, an editable `- [ ]` note | `planning/Ingredients.kt` |
| Study | Cards typed or taken from a selection of the item's text; Leitner review at 1, 3, 7, 14, 30 days | `planning/Leitner.kt`, `ui/StudyScreen.kt` |
| Maps | `geo:` link only from saved, validated coordinates or a saved address | `planning/Places.kt` |
| Plans | Named plans, optional day, note and item, reorder within a day, done, delete, checklist note | `ui/PlanScreen.kt` |
| Catalog lookup | Open Library (books), Wikidata (films, series). Only on tap, not in Offline mode, showing the exact words first. Fills blank details only and records the source and date | `planning/Catalog.kt` |

`Online.fetcher` exposes the existing `SourceClient`, so lookups pass the same network policy. `KnowledgeDao` gained two read queries.

## Tested

- JVM (`PlanningLogicTest`): ingredient parsing, combination and scaling; Leitner intervals; catalog request URLs and malformed or hostile replies; map URIs and coordinate validation; type suggestions.
- Instrumentation (`PlanningTest`, compiled here, not run): entries and search, links and cascade, saved searches, cards, plans, grocery list creation.
- The reply shape of both catalogs was checked once with `curl` and public titles. The app itself has not made a live lookup.

## Limits

- Nothing was run on a device or emulator, so the screens have no visual, TalkBack, large-text or dark-mode check.
- Ingredient parsing reads English units. Ranges, "2 x 400 g" and "1 cup plus 2 tbsp" are kept as written and marked "(not scaled)" when scaling.
- Spoons and cups add up with US ratios (1 tbsp = 3 tsp, 1 cup = 16 tbsp). Volumes in cups and in millilitres stay on separate lines.
- Names are combined only when they match apart from case and a plural ending.
- A plan exists while it has entries. Plans cannot be renamed.
- Wikidata search is not limited to films and series, and returns a description rather than a director or year.
- Type screens leave out archived and trashed items.
- Restoring a backup adds typed details only to items the restore creates (existing backup behaviour).
- `docs/PRIVACY.md` is unchanged; it should gain a line about catalog lookups: the words the owner confirms go to openlibrary.org or www.wikidata.org.
