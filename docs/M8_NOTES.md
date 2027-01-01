# M8 notes: organization and personal planning

No schema change. Typed details are JSON in `entries.fields`; links, saved searches, cards and plan entries use the schema 7 tables. No new dependency.

## Implemented

| Area | Behaviour | Code |
|---|---|---|
| Types | Set, change and remove on the item screen, with status and per-type details. A type is suggested from a page recipe, an "Ingredients" heading, the link's host, a file kind or a retrieved article, and applied only on tap. Prices, addresses and dates read from the item can be copied into a field by tapping | `ui/KnowledgeSection.kt`, `planning/EntryTypes.kt` |
| Type screens | One per type, from type chips with counts in the Library. Random pick for films, series, books and music | `ui/TypeScreen.kt`, `ui/OrganizeSection.kt` |
| Links | Related items and backlinks with navigation and removal; `PART_OF` for projects; `EXTRACTED_FROM` on grocery lists and plan checklists. A card and a plan entry point at their item directly | `planning/Organizer.kt` |
| Smart collections | "Save search" in the Library; open, rename, delete | `ui/OrganizeSection.kt` |
| Grocery list | Ingredients from the typed details, else the page recipe, else the item's "Ingredients" section. Serving scaling, one or several recipes, an editable `- [ ]` note. Leaves out what the "Pantry" plan lists | `planning/Ingredients.kt` |
| Study | Cards typed, pasted or taken from a selection of the item's text; Leitner review at 1, 3, 7, 14, 30 days, showing when each answer brings the card back. Space, 1 and 2 on a keyboard | `planning/Leitner.kt`, `ui/StudyScreen.kt` |
| Maps | `geo:` link only from saved, validated coordinates or a saved address | `planning/Places.kt` |
| Plans | Named plans, optional day, note and item, rename, reorder plans and entries within a day, done, uncheck all, delete, checklist note | `ui/PlanScreen.kt` |
| Catalog lookup | Open Library (books), Wikidata (films, series; kept apart by "instance of"). Only on tap, not in Offline mode, showing the exact words first. Fills blank details only and records the source and date |
| Suggestions | Items sharing a tag, maker, subject or link, linked only on tap. A recipe, product or place in an item can be saved as its own private note linked `EXTRACTED_FROM` | `planning/Organizer.kt` | `planning/Catalog.kt` |

`Online.fetcher` exposes the existing `SourceClient`, so lookups pass the same network policy. `KnowledgeDao` gained two read queries.

## Tested

- JVM (`PlanningLogicTest`): ingredient parsing, combination and scaling; Leitner intervals; catalog request URLs and malformed or hostile replies; map URIs and coordinate validation; type suggestions.
- Instrumentation (`PlanningTest`, run in CI): entries and search, links and cascade, saved searches, cards, plans, grocery list creation.
- The reply shape of both catalogs was checked once with `curl` and public titles. The app itself has not made a live lookup.

## Limits

- The plan, study and type screens are in the CI screenshots. TalkBack has not been tried.
- Amounts are read only before the name, in English, Hindi and Bengali. "2 x 400 g" and "1 cup plus 2 tbsp" are kept as written. Ranges are added up at the recipe's own size and kept as written when scaled.
- Bare spoons and cups add up with US ratios (1 tbsp = 3 tsp, 1 cup = 16 tbsp) and stay apart from millilitres. "US", "UK"/"metric" spoons and "US", "metric" and "imperial" cups convert to millilitres. Katori, chammach, glass, pav, seer, "UK cup", fl oz and pinch are never converted.
- The pantry matches on the name alone, and is not reduced when a list is made.
- Plan order is kept in entry positions (100,000 per plan), so it needs no schema change.
- A film or series Wikidata classes only under a narrower class not in `Catalogs` is left out. Year and director come from its one-line description.
- Names are combined only when they match apart from case and a plural ending.
- A plan exists while it has entries.
- Music, Guide and Bill entries can be restored only by a version that knows these types.
- Type screens leave out archived and trashed items.
- Restoring a backup adds typed details only to items the restore creates (existing backup behaviour).
