# Pocket Editor JSON Schemas

These versioned [JSON Schema draft 2020-12](https://json-schema.org/draft/2020-12)
documents are the machine-readable interchange contracts for files stored beside
a book in Open Edda or on Yandex Disk:

- [`manifest-v1.schema.json`](manifest-v1.schema.json) validates
  the v1 JSON payload under either `.spine` or the legacy `.pocket-editor.json` name.
  A chapter `title` can be a string, `null`, or omitted.
- [`review-v1.schema.json`](review-v1.schema.json) validates
  `<chapter>.review.json`.

New books use `.spine`. Pocket Editor reads v1 and v2 manifests, writes v2
without chapter titles, and allows an empty `chapters` array. The filename is
independent of `schema_version`. If both names are present, `.spine` wins
even when it fails validation. Legacy-only books remain at the old name until
an explicit upgrade.

Each published schema has a stable, absolute `$id`. An incompatible document
change requires a new schema file and `$id`. Objects
are closed with `additionalProperties: false`, and `schema_version` is fixed to
the matching integer so agents cannot silently write a newer shape as v1.

The schemas express all portable structural constraints implemented by the
Kotlin serializers. Kotlin validation remains authoritative for relational
rules JSON Schema cannot express directly, including unique chapter IDs and
paths, chapter/ignored-path disjointness, anchor range ordering, distinct record
IDs across arrays, and differing edit text. Overlapping stored edit ranges are
not rejected: the JSON Schema files are unchanged, and the Kotlin codec keeps
such sidecars readable and writable; overlaps are reported per record when the
stored anchors are classified against the current source instead.

The deterministic fixtures and their Kotlin canonical re-encodings are validated
against these exact files by `DocumentJsonSchemaTest`:

```sh
./gradlew testDebugUnitTest --tests '*DocumentJsonSchemaTest'
```

See the [approved design specification](../docs/archive/specs/2026-07-18-pocket-editor-design.md#durable-file-layout)
for the complete durable-file semantics.
