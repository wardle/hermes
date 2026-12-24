# Changes

This log documents significant changes for each release.

## Not yet released

* Add `/v1/snomed/crossmap/:refset-id?code=`, which accepts any code, including one that contains a slash, such as `8033/3` in ICD-O. It returns an empty array if nothing maps to the code
* Fix `/v1/snomed/crossmap/:refset-id/:code` not finding codes that need URL encoding, such as `#NC`
* Accept more than one `dialectId` on `/v1/snomed/expand`, in order of preference. A `dialectId` that is not a number was ignored, so terms were returned in another language or dialect; it is now a 400
* Reject both `constraint` and `ecl` on `/v1/snomed/search` with a 400. They are synonyms, and `constraint` was ignored if both were given
* Fix fallback to the default locale, which was used only if none of the languages requested was installed. It is now used for each concept without a preferred term in those languages. On a UK database, `Accept-Language: en-US` gave a 404 for the preferred description of a UK-only concept, no preferred term in search results, and left the concept out of `/v1/snomed/expand` with `preferred`. `match-locale` with `fallback?` now returns the default reference sets after those matched
* Fix `/v1/snomed/concepts/:concept-id/properties` ignoring `Accept-Language` when a format is given, so that terms were always in the server's default locale
* Fix `Accept-Language` with a language reference set in a list, such as `en-gb-x-999001261000000100,en-GB`. Either the reference set or the other languages were ignored. Each is now used, in order of preference
* Fix `ja-JP` not matching the Japanese language reference set, which was listed under the invalid locale `ja-JA`
* Add the ECL dialect aliases that were missing from those in the specification: `de`, `en-gb-x-drug`, `en-gb-x-ext`, `en-nz-x-pat`, `en-x-gmdn`, `en-x-nhs-clinical`, `en-x-nhs-dmd`, `en-x-nhs-pharmacy`, `es`, `fr` and `ja`. A query using one, such as `{{ dialect = en-x-nhs-clinical }}`, failed with an unknown dialect error
* Fix `Accept-Language` being ignored if it had an empty element, such as `en-US,,en`
* Fix `:info.snomed.Concept/fullySpecifiedName` in the graph API ignoring `:accept-language`, so that the name was always in the default locale
* Remove `include_historic` from the MCP tool `expand_ecl`, which now always returns one preferred term for each concept, in the language requested. Add `{{ + HISTORY }}` to the ECL expression to include inactive historical concepts
* Fix ECL member filters with a set of dates, such as `{{ M effectiveTime = ("20020131" "20100401") }}`, which matched nothing. A member now matches if it has any of the dates. An empty date, `effectiveTime = ""`, threw an exception and now matches no members
* Add ECL description filters for module, `{{ D moduleId = 900000000000207008 }}`, and description id, `{{ D id = 670169018 }}`, and support `!=` in dialect filters, such as `{{ D dialect != en-us }}`
* Fix ECL dialect filters with more than one acceptability, such as `{{ D dialect = en-us (prefer accept) }}`, which used only the first. A description now matches if it has any of them
* Fix ECL dialect sets, such as `{{ D dialect = (en-gb en-us) }}`, which also matched the dialects of any filter later in the expression. A set with an acceptability for one dialect and another for the whole filter, `dialect = (en-us en-gb (accept)) (prefer)`, threw an exception and is now accepted
* Fix ECL `>` applied to a set, such as `> (24700007 OR 426373005)` or `> ^ 723264001`, which left out any member that is an ancestor of another member
* Fix ECL member filters on boolean fields, such as `{{ M grouped = true }}`, which matched nothing
* Fix ECL `{{ + HISTORY (*) }}`, which threw an exception. A history subset is now limited to the historical association reference sets
* Reject the ECL description type `def`, as in `{{ D type = def }}`, as not supported. Text definitions are not imported, so it matched nothing before

## [1.4.1713] - 2026-12-22

* Support ECL v2.3. Add refsetContainingAny (`^R`), exact strings in attribute refinements, and `active = *` in concept, description and member filters. Evaluate `> *` and `>! *` as every concept with a subtype, and top and bottom of set on a single concept (`!!> 24700007`). Accept the v2.2 `match:` and `wild:` search terms in refinements. Support `!!> *` and `!!< *`, which were rejected as not implemented
* Fix ECL description filters, which were evaluated per description rather than per concept. Each `{{ }}` filter constraint may now be satisfied by a different description of a concept, as the specification requires. `AND` and `MINUS` act on concepts rather than descriptions. `expand-ecl*`, `expand-ecl` and `search` with a constraint no longer drop concepts whose matching description is not the preferred synonym, which affected the HTTP `/v1/snomed/expand` endpoint and the MCP `expand_ecl` tool. A description filter now matches only active descriptions unless it includes an active filter
* Fix `OR` between ungrouped attributes in an ECL refinement: `< A : b = c OR d = e` was evaluated as `< A : b = c`
* Fix ECL attribute cardinality. `[n..m] A = V` counted the distinct values of `A`; it now counts the attributes whose value matches `V`, counting a value once in each relationship group in which it appears. Cardinality on a numeric value (`[0..0] A = #250`) was ignored and is now applied. `[1..*]` on an attribute name that matches several attributes (`[1..*] << A = V`) required every one of them, so usually returned no concepts; it now requires any one
* Extend ECL coverage: cardinality on an attribute group (`[2..*] { a = b }`) and on an attribute within a group (`{ [0..0] a = b }`), `OR` and brackets within an attribute group (`{ (a = b, c = d) OR e = f }`), and boolean values in attribute refinements (`A = true`). Each was rejected as not supported. String and boolean values are evaluated both ungrouped and within an attribute group
* Reject ECL that was evaluated without error to a result that did not mean what was written. A member filter without memberOf, as in `( ^ A OR ^ B ) {{ M ... }}`, was ignored. A refinement that mixes `AND` and `OR` without brackets is ambiguous, and the specification requires brackets. A reverse flag with a concrete value (`R A = #250`) was ignored. MemberOf on a language reference set (`^ 900000000000509007`) returned no concepts, as its members are descriptions. Each now throws
* Fix member filters on a wildcard memberOf: `^ * {{ M ... }}` ignored the filter, or threw Lucene's `TooManyNestedClauses` on a database with many reference sets. `^ ( expression ) {{ M ... }}` over many reference sets is no longer subject to that limit
* Match ECL wildcard search terms (`wild:"..."`) in time linear in the length of each description, using RE2J rather than `java.util.regex`. A term with many wildcards, such as thirty `*` before a literal, took time exponential in that length
* Add a count of relationships for each attribute type to the search index, from which attribute cardinality is decided where possible. An index built by an earlier version continues to work: the count is then read from the store, with the same results. Re-index to add it
* Upgrade Jetty in the server and uberjar to 12.0.40, for CVE-2026-12611 (HTTP/2 thread exhaustion) and CVE-2026-19203 (request smuggling via LF in chunk extensions). Pedestal 1.0.0 brings Jetty 12.0.36
* Disable HTTP/2 over cleartext (h2c) in the server, which Pedestal's Jetty connector enables by default. The server now serves HTTP/1.1 only
* Fix the server running out of memory on large responses. JSON and EDN responses are now written straight to the connection, rather than built as a string and then copied to a byte array. A single `/v1/snomed/expand?ecl=*` request exhausted a 1 GB heap
* Change the body of HTTP error responses. `error` is now always the kind of error, such as `invalid-value`, `syntax-error` or `not-supported`, and `message` is the readable text; some responses had the text in `error`. An ECL or expression syntax error adds `line`, `column` and `text`. Internal data is no longer sent. An exception that does not name its kind of error is now reported as a 500 rather than a 400
* Reject a repeated single-valued HTTP query parameter, such as `?s=a&s=b`, with a 400 that names the parameter. It was reported as a 500. `isA`, `refset` and `conceptId` may still be repeated
* Name the kind of error under `:error` in the `ex-data` of exceptions that a caller can avoid by changing its arguments. An unknown download provider, an unknown acceptability, and an unreadable or incompatible database manifest now throw `ex-info` rather than `IllegalArgumentException` or `Exception`. The HTTP client's error on a failed download moves from `:error` to `:http-error`
* Fix the specs for `search` rejecting a collection of concept identifiers for a property in `:properties` when instrumented, as documented
* Read and write JSON with charred rather than `clojure.data.json`, which hermes used without declaring. The fields of a JSON object may be in a different order
* Upgrade trud to 1.0.123, which no longer depends on Bouncy Castle
* Fix `necessary-normal-form`, which needs OWL reasoning, to match the form in which SNOMED CT releases inferred relationships. Its focus concepts are now the proximal supertypes, not the proximal primitive supertypes. It now includes inherited concrete values, and attributes inherited from supertypes that the reasoner infers. Redundancy is now also removed between attribute types, and between an ungrouped attribute and a group. A focus concept without an OWL axiom now throws
* Fix OWL reasoning for expressions with ungrouped attributes. Their supertypes and normal form could be wrong, and so could the result of a subsumption test. An ungrouped attribute is now put in a role group of its own, unless the MRCM says that it is never grouped, as in SNOMED CT definitions
* Fix a memory leak in OWL reasoning. Each request for a broad concept, such as 404684003 |Clinical finding|, kept up to 70 MB that was never released, so a server could eventually run out of memory. These requests are also much faster: classifying that concept took about 3 seconds, and now takes milliseconds
* Fix whole numbers in compositional grammar expressions, which were read as decimals: `#500` was rendered as `#500.0`, and OWL reasoning did not match it to the same integer in a concept's definition. They are now read as integers. A decimal with the same value, such as `#500.0`, also matches
* Fix numbers below 0.001, and of 10,000,000 or more, in compositional grammar expressions, which were rendered with an exponent (`#1.0E-4`, `#1.0E7`)
* Sort the attributes of a group by attribute identifier when rendering a compositional grammar expression. They were rendered in no defined order. Affects `render-expression`, `render-expression*` and the MCP `render_expression` tool
* Change `/v1/snomed/necessary-normal-form` to return a compositional grammar string, `{"expression": "<<< ..."}`, rather than an internal data structure
* Reject an unsupported `mode` on `/v1/snomed/subsumes` with a 400. Any value other than `owl` was treated as `structural`

## [1.4.1651] - 2026-12-15

* Fix import of the UK edition 43.2.0: tolerate a missing trailing `guideURL` column in MRCM domain reference set rows where that value is empty
* Import errors now report the file, its column headings and the offending row when a release file row cannot be parsed
* `member-field`, `member-field-prefix` and `member-field-wildcard` take an optional options map, and `refset-members` takes one after its reference set identifiers; `{:active true}` matches only active reference set items, `{:active false}` only inactive items. Without it, both match, as before. The MCP `refset_members` tool takes an optional `active` input, which defaults to true: it now returns only components with an active item unless `active` is false, which returns only those with an inactive item
* Fix `map-into` and `map-concept-into` with a reference set identifier as the target: only components with an active item in that reference set are targets. A component whose items were all inactive was a target, so a concept could map to one no longer in the reference set, hiding an ancestor that is. Also fixes the HTTP `/v1/snomed/concepts/:concept-id/map/:refset-id` endpoint and the MCP `map_to` and `map_into` tools
* Fix the graph resolver from a Read CTV3 code to a concept: only an active map item resolves. A code whose only map item was inactive resolved to that item's concept
* `compact` now rewrites each database in key order so that every page is filled, rather than copying pages as import left them, which in most databases were only 57–71% full. On the UK edition the compacted store is 27% smaller (3.96 GB rather than 5.46 GB). Run `compact` again to shrink an existing database
* On Windows, a new database no longer takes 10 GB of disk whatever it holds: its files are created as sparse files, so only the pages written are allocated. LMDB sets each file to its full 5 GB map size on Windows, which NTFS otherwise allocates in full. Files that already exist are not converted
* Fix opening a database leaving files open when it fails part way, for example when the disk is full or a database from an older version is opened
* Tests now run on Windows as well as Linux
* Upgrade Pedestal to 1.0.0, which brings Jetty 12.0.36, and netty-buffer to 4.1.142.Final, for security fixes in Jetty and Netty
* Upgrade other dependencies, including Clojure 1.12.8, logback 1.6.8 and lmdbjava 0.9.4, which bundles LMDB 0.9.38 rather than 0.9.33. Existing databases open unchanged
* The Lucene 10 build moves from Lucene 10.4.0 to 10.6.1. A search index written by Lucene 10.6.1 cannot be opened by Lucene 10.4.0, so a database built with this Lucene 10 build cannot be opened by an earlier one
* Speed up `all-parents`, `all-children`, `paths-to-root` and `subsumed-by?`. Each walk of the hierarchy now uses one LMDB cursor and one key buffer, rather than opening a cursor and allocating buffers for every concept visited, and `subsumed-by?` stops at the first match rather than building the full set of ancestors. On the UK edition, for multiple sclerosis, `all-parents` takes 11 µs rather than 44 µs, `all-children` 11 µs rather than 36 µs, `paths-to-root` 38 µs rather than 138 µs, and `subsumed-by?` between 2 and 11 µs rather than 42 µs. Functions built on them gain too: `extended-concept` takes 85 µs rather than 161 µs and `properties` 176 µs rather than 414 µs. `subsumed-by?` with a nil subsumer now throws rather than returning false

## [1.4.1629] - 2026-09-01

* Make live locale tests edition-neutral while explicitly validating English and, when installed, Argentinian Spanish terms

## [1.4.1627] - 2026-08-29

* Fix ECL attribute resolution: explicit expression attribute names are validated against `246061005 |Attribute|`, allowing IS-A and extension attributes such as UK dm+d `8653101000001104 |Has excipient|`; concrete comparisons remain restricted to `762706009 |Concept model data attribute|`. Literal wildcard attribute names use the same `Attribute` hierarchy while excluding `116680003 |Is a|`, preventing taxonomic relationships from polluting wildcard refinements.
* ECL attribute names matching more relationship types than Lucene's `maxClauseCount` (e.g. `<< 408739003`) now raise a `:not-supported` error identifying the limit, rather than surfacing a raw Lucene `TooManyClauses`
* Fix ECL: a constraint operator before `memberOf` (e.g. `< ^ X`) is now applied to the member set instead of being dropped
* Fix ECL member `effectiveTime` filters (`!=` now works and is the complement of `=`)
* Fix locale selection so a national locale is preferred over `en-US` as the default
* Fix Norwegian (`nb`/`nn`) folding
* Fix MCP server stdout corruption by redirecting startup logging to stderr

## [1.4.1614] - 2026-05-10 

* Improve consistency of internal errors when parsing SNOMED ECL
* ECL concept references are now Verhoeff-validated at parse time. Malformed concept ids (e.g. `< 99999999`) throw instead of silently returning zero results

## [1.4.1611] - 2026-05-05

* Simplify identifier function specs to plain `int?` / `pos-int?` (removing the Verhoeff-validating `:info.snomed.Concept/id` spec from `:args`). This unblocks consumer libraries that want to enable spec instrumentation without their own integer IDs being rejected.
* `validate-expression` now returns a `:parse-error` validation result instead of throwing when the expression fails to parse

## [1.4.1607] - 2026-04-22

* Fix ECL conformance bugs: `!=` now uses existential semantics (§6.5), attribute groups `{...}` match same-group only, `>> *`/`<<! *`/`>>! *` all match all concepts, and `{{ M moduleId != ... }}` correctly negates
* Tighten ECL refinement attribute umbrella to `410662002 |Concept model attribute|` (§8.5); out-of-umbrella attributes now throw rather than being silently accepted
* Extend ECL coverage: wildcard attribute names on refinement LHS (`* = V`, `{ * = V }`), wildcard term filters (`{{ D term = wild:"*sclero*" }}`)
* Add public API `ecl->concept-ids` and `ecl-count` for concept-id projection without materialising full `Result` records
* Add `intersect-ecl` to the HTTP API
* Speed up ECL concept-id projection and refset member enumeration by ~100–250× on large result sets, via two changes: (1) new `NumericDocValuesField` columns on the descriptions-index `concept-id` and members-index `referencedComponentId`, avoiding stored-fields block decompression; and (2) a primitive `LongHashSet`-backed custom Lucene collector, avoiding `Long` autoboxing. `ecl-count` returns the collector's size directly without allocating a Clojure set. Read path auto-detects the new indexes; older indexes continue to work, but to benefit, re-indexing or building a new database is required.
* Reduce LMDB transaction churn in `preferred-synonym` and `preferred-fully-specified-name` by opening a single transaction pair across the language-refset iteration loop instead of per-refset

## [1.4.1585] - 2026-04-09

* Improve localisation / preferred term selection when expanding ECL expressions
* Much improved documentation

## [1.4.1582] - 2026-04-08

* Add support for '!=' in ECL term filters
* Undo changes from '1.4.1518' as credentials no longer needed to view available distributions from MLDS
* Fix AOT compiling for different versions of Lucene
* Improve `status*` response: add hermes version, reasoning status, and structured module versions (name + date instead of flat string)
* Add homebrew installation instructions
* Code quality: fix shadowed vars, clean up unused requires/imports

## [1.4.1560] - 2026-04-07

* Optimise LMDB read transactions — composite operations now share a single read transaction, reducing overhead
* Use hermes-java-api dependency from Clojars instead of in-tree Java source
* Add benchmark suites (store and HTTP/wrk) and README benchmark tables
* Update dependencies: core.async, tools.build, tools.cli, splint

## [1.4.1550] - 2026-03-25

* Update Java API to expose reference set and compositional grammar API
* Migrate Java API source code into project and add build step compilation for mixed Clojure/Java build
* Improve import for demonstration and conformance test datasets that lack valid 'effectiveTime' fields

## [1.4.1545] - 2026-03-24

* `validate-expression` returns structured error maps instead of plain strings, with `:mrcm` option to skip MRCM constraint checking
* Add `:definition-status` rendering option for `render-expression*` (`:auto` omits default `===` prefix)
* This release designed to fix HL7 FHIR terminology conformance for [hades](https://github.com/wardle/hades)

## [1.4.1540] - 2026-03-17

* Add SNOMED CT compositional grammar (SCG) support (issue #84): parsing, rendering, normalization to long normal form, structural expression subsumption, and validation
* Add OWL reasoning via ELK reasoner with opt-in initialization: expression classification, necessary normal form, and OWL-based expression subsumption
* New library API functions: `subsumes`, `classify-expression`, `necessary-normal-form`, `activate-reasoner`, `reasoning-status`, `validate-expression`, `render-expression`, `render-expression*`, `refinements`, `refinements*`
* New HTTP endpoints: `/v1/snomed/subsumes` (FHIR-aligned expression subsumption), `/v1/snomed/classify`, `/v1/snomed/necessary-normal-form`
* New MCP tools: `expression_subsumes` (structural/OWL modes), `validate_expression`, `render_expression`, `refinements`
* New `--owl` CLI flag for `import`, `install`, `serve` and `mcp` commands to enable OWL reasoning
* MCP server now initializes OWL reasoner in background thread, avoiding connection timeout during startup
* Extract MRCM operations into dedicated `impl.mrcm` namespace with attribute range constraint lookups
* Fix ECL member filter conjunction — filters within `{{ }}` were incorrectly combined with OR instead of AND
* Add default `active=true` filtering for ECL member filter constraints per the ECL specification
* Streamline MCP tool descriptions to reduce context token usage

## [1.4.1520] - 2026-03-03

* Fix CLI 'available' list to work gracefully if user does not have MLDS credentials

## [1.4.1518] - 2026-03-03

* Minor improvements to MCP server
* Make MCP tooling, prompts and guides available as a library for in-process usage
* Require MLDS user credentials to show available distributions MLDS now requires user credentials even to show the available distributions so update CLI to reflect that change

## [1.4.1515] - 2026-03-01

* Add new MCP (model context protocol) server
* Update dependencies

## [1.4.1510] - 2026-01-14

* Add `expand*` mutation to graph API returning only preferred descriptions for specified language, suitable for UI and value sets
* Add `fsn` parameter to HTTP server (#81)
* Improve test coverage for ICD-10 complex map reference sets, supporting both international (447562003) and UK (999002271000000101) editions

## [1.4.1502] - 2026-01-10

* Add `expand` mutation to graph API exposing ECL expansion for Pathom clients

## [1.4.1498] - 2025-11-26

* Improve handling of filename parsing for reference sets
* Upgrade Pedestal to v0.8.1, which uses Jetty 12; as such `hermes` now requires JDK>=17
* Improve GitHub Actions to test against multiple Java versions
* Upgrade other dependencies

## [1.4.1474] - 2025-07-30

* Improve automated downloads for distributions using [MLDS service - 'Member Licensing and Distribution Service'](https://mlds.ihtsdotools.org)
* Add GitHub Actions to test MLDS downloads for International, and Argentinian distributions and exclude some UK specific tests (localisation)

## [1.4.1364] - 2025-07-26

* More lenient import of null/empty string reference set fields
* Improved logging to help with automated pipelines and distribution files
* Improve search for empty search strings

## [1.4.1454] - 2025-02-21

* Fix #70 with handling Unicode characters in ECL parsing
* Fix #72 by forcing ordered choice to reduce ambiguity in parsing member filters
* Fix #73 by updating ECL parser with newer 2.2 updates
* Fix #75 with handling of Unicode characters and normalization (folding) for search within ECL description term filter
* Upgrade dependencies including lmdbjava 0.9.1

## [1.4.1433] - 2024-12-07

* Fix #69 by improving import of custom reference sets in which there are missing custom field values
* Improve build process for uberjar to ensure backwards compatibility with JDK>=11
* Update to latest [trud](https://github.com/wardle/trud) library as the NHS TRUD service now supports SHA256 for integrity checks on downloaded files
* Add `intersect-ecl-fn` to improve performance in data pipelines when an ECL expression may be re-used many times

## [1.4.1425] - 2024-11-07

* Improve ranked-search
* Add support for Lucene 10 for testing and evaluation via a runtime switch

## [1.4.1420] - 2024-10-19

* Add ranked search
* Fix #68 and permit both additional custom query AND a constraint
* Upgrade dependencies

## [1.4.1400] - 2024-05-21

* Add support for ECL v2.2, including the operators top and bottom

## [1.4.1388] - 2024-05-19

* Avoid deprecated methods in Lucene 9.10 series (e.g. use CollectorManager and not Collector) - preparing for Lucene 10 release
* Upgrade dependencies
* Add more comprehensive tests for arbitrarily large descriptions (see #66) to prove Hermes will have no issues if maximum description length increases

## [1.4.1368] - 2024-03-20

* Upgrade dependencies - Clojure 1.11.2 and miscellaneous libraries
* Improve GitHub actions to run tests after every release automatically

## [1.4.1362] - 2024-03-11

* Fix #64 such that integrity always maintained during updates-in-place and re-indexing
* Upgrade to Apache Lucene 9.10.0

## [1.4.1351] - 2024-01-27

* Upgrade to lmdbjava 0.9.0 - includes embedded lmdb binaries for multiple architectures and operating systems
* Upgrade to Apache Lucene 9.9.1

## [1.4.1346] - 2023-11-29

* Fix #61 - attribute values defined by a subexpression that returns no results should not result in invalid expression error
* Bump to pedestal v0.6.2 - fixes CVE-2023-36478
* Fix resolution of relationship modifier in the graph API
* Improve documentation and functional specifications

## [1.4.1320] - 2023-10-12

* Eclipse Public License v2.0
* Include license in build products
* Add support for automatically installing the new UK 'monolith' edition

## [1.4.1312] - 2023-10-10

* Upgrade to Apache Lucene 9.8
* Automatically generate CITATION.cff file for GitHub during build
* Generated artifacts such as library jar now include improved metadata (pom.xml)

## [1.4.1296] - 2023-09-20

* #60 When not explicitly set, derive database default fallback locale on the basis
of installed reference sets rather than the system default locale

## [1.4.1292] - 2023-09-19

* #59 Improve error reporting if installed reference sets do not support the requested, or default fallback locale

## [1.4.1278] - 2023-09-15

* #58 In case of an aborted `compact`, delete intermediary files prior to another attempt
* #58 Close store after copying datafiles and before moving to new location during `compact`

## [1.4.1265] - 2023-09-09

* Always use normalized search and normalized index (Fixes #56)

This version breaks compatibility with previously indexed databases.

## [1.3.1262] - 2023-09-07

* Use 'Accept-Language' header in HTTP server to select preferred terms
* Better logging during indexing
* Fail fast rather than trying to continue when there is a critical error during
import (e.g. running out of disk space)
* Add term folding / normalization to improve search in content with diacritics (Fixes #55)

This version updates the index to add a search field for normalized (folded) text, particularly
helpful in international deployments in which release centres do not include synonyms
with and without non-semantically meaningful diacritics. This does not break
compatibility with older indexes, but search using the folded index will obviously
not work with indexes created by prior versions; as such, this release will
show a warning to say that index is missing. This can be safely ignored if you do
not need search against a folded index.

## [1.3.1232] - 2023-07-14

* Change to search index structure to better handle runtime, dynamic results  
  based on requested locale. This version is therefore incompatible with
  databases created by previous versions. Hermes always permitted getting a
  preferred term given localisation preferences, but the search index, for
  convenience, cached a preferred term at the time of index creation. Instead,
  v1.3 series caches all preferred terms so that search can return
  locale-specific results without requiring further round-trips.
* Remove --locale as an option during index creation given now unnecessary
* Add options `:accept-language` `:language-refset-ids` to core search API

## [1.2.1244] - 2023-07-07

* Add language preferences to `synonyms` in core (Clojure), graph (Pathom) and Java APIs
* For graph API, expect service to be under key `:com.eldrix/hermes` in environment

## [1.2.1218] - 2023-06-26

* Fix build of library jar

## [1.2.1214] - 2023-06-25

* Unmerge Java source files and resume using hermes-api as an internal dependency
* Upgrade dependencies, include Lucene 9.7.0 and Pedestal 0.6.0, with performance benefits, particularly on modern Java.

## [1.2.1208] - 2023-06-03

* Explicitly define Java 11 as the compilation target for Java source code files, as otherwise whatever is installed on build server is used.

## [1.2.1204] - 2023-05-29

* Add `expand-ecl*` to core API for human-readable results optimising fetch of preferred synonym for each result
(and add `expandEclPreferred` for Java API clients)
* Merge Java API wrapper ('hermes-api') into the main source repository
* Add build steps to compile Java source code as part of 'prep-lib' and build of jar/uberjar artefacts thus
deprecating code in <https://github.com/wardle/hermes-api>. That repository will now be archived.

## [1.2.1190] - 2023-05-18

* Add `search-concept-ids` to facilitate pre-populating search results in pick lists
* When streaming concepts from store, abort if channel is closed rather than continuing to send to a closed channel
* Better reporting of errors when installing directly from MLDS

## [1.2.1172] - 2023-05-02

* Make `mrcm-domains` public in library API
* Add `/v1/snomed/mrcm-domains` to HTTP API
* More uniform error reporting when parsing SNOMED ECL
* More comprehensive unit testing for SNOMED ECL
* Update instructions for use under different architectures and operating systems

## [1.2.1150] - 2023-04-23

* HTTP 404 for concept/properties if concept not found, rather than HTTP 200 response with empty data
* Upgrade to latest version of [trud](https://github.com/wardle/trud)

## [1.2.1142] - 2023-04-18

* Make `properties` public in top-level library API
* Add `match-locale` to top-level library API for when consumers need to parse
the same language preferences for a number of separate calls
* Add `/v1/snomed/concepts/:concept-id/properties` endpoint to HTTP API with
configuration options for pretty printing for human users, and `expand` for machine users
* Improve handling of invalid parameters in HTTP API
* Improve documentation, including links to live examples

## [1.2.1115] - 2023-04-15

* Return HTTP 200 and empty collection instead of HTTP 404 when search gives no results
* Add trace logging for all HTTP requests although default configuration logs only at the INFO level. This means this can be configured at deployment.
* Add concrete values to 'status' and 'statistics' reports

## [1.2.1108] - 2023-04-13

* Avoid HTTP 500 errors for bad client input in HTTP server.
* More consistent responses for HTTP server (result vs. empty result vs. not found).
* Automated testing of HTTP server responses

## [1.2.1102] - 2023-04-12

* Show progress reporting when downloading from the UK's 'TRUD'
* Avoid unnecessary network calls for distribution metadata
* Fix import of concrete values when updating in place
* Add `valid-ecl?` and `isValidEcl()` to top-level Clojure and Java APIs respectively.

## [1.2.1088] - 2023-04-07

* Add support for the MLDS (Member Licensing and Distribution Service) for automated
downloads and install of a number of distributions across the World.

## [1.2.1080] - 2023-04-06

* Add support for the MRCM (Machine Readable Concept Model)
* Use MRCM to return concept properties according to cardinality rules

## [1.2.1060] - 2023-04-04

* Add support for concrete values for store, indexing and search
* Improve server error handling and reporting
* Improve cardinality queries in ECL parsing/expansion
* Improve wildcard attribute search

## [1.2.1040] - 2023-04-03

* Improve cardinality constraints during ECL processing

## [1.2.1032] - 2023-04-01

* Optimise handling wildcard value for attribute in an ECL refinement; the prior implementation had no special
handling for this, and so expanded the value to all concepts, impacting performance.
* Fix handling of cardinality in expressions with a minimum of '0' (e.g. [0..1] or [0..0]).

## [1.2.1026] - 2023-03-29

* Significant but backwards-compatible change in top-level API with improved, and shortened function names (e.g. `concept` rather than `get-concept` for Clojure-based library clients)
* Miscellaneous code style and performance improvements
* Internal (private) API changes
* Improve tests
* More deterministic derivation of 'replace by' in graph API.
* Remove unnecessary dependencies when building uberjar, improving start-up performance

## [1.1.1000] - 2023-03-23

* Update to version 1.1 series given drop in support for Lucene 8.x series and therefore Java 1.8
* Upgrade dependencies (e.g. netty-buffer 4.1.90)
* Add ability to stream search results asynchronously
* Miscellaneous performance improvements
* Miscellaneous code style improvements

## [1.0.960] - 2023-02-15

* Drop support for Lucene 8.x series and therefore Java 1.8 (latter out of support from 31 March 2022, and Lucene 9.x requires at least Java 11).
* Improve Java API
* Add ability to stream all concepts to top level API
* Use new Lucene 9.5 'storedFields' in favour of deprecated document field access
* Add new benchmark test suite
* Optimisations

## [1.0.946] - 2023-02-06

* Add thin wrapper API for use by Java and other JVM languages when used as a library
* Upgrade internal dependencies (Lucene 9.5, lmdbjava 0.8.3)

## [1.0.938] - 2023-01-31

* Add support to give multiple commands in one invocation via command-line interface
* Improve speed of import through tweaking memory map synchronisation
* Improve speed of indexing through more efficient calculation of transitive closure tables for relationships

## [1.0.914] - 2023-01-23

* Improve speed and efficiency of import. Use a single thread for LMDB writes.
* Improve error handling (e.g. for automated install of distributions when a national distribution site is offline) and messages (e.g. when a database is not found on filesystem).

## [1.0.895] - 2023-01-15

* Significant update to command-line operation, while maintaining backwards-compatibility
* Status reports now record count data in a nested map with a choice of formatting in the CLI.

## [1.0.875] - 2023-01-07

* Fix and speed-up `get-refset-members'
* More complete unit testing
* Add support for module dependency reference set items
* Flag any module dependency problems on indexing and serve
* Report size of search indices in status report
* Use language preferences for fully specified name

## [1.0.822] - 2022-12-24

* Enable native support for Apple Silicon, rather than needing to use an x86-64 JDK. (To add native aarm64 support, you will need to manually build lmdb binary - see README).
* Log detailed system information on server startup, including architecture.

## [1.0.815] - 2022-12-22

* Upgrade to netty-buffer 4.1.86
* Improve namespace stratification by factoring out common Lucene functions shared by the two indices (descriptions and refset members).
* Move ECL and CG implementations into `com.eldrix.hermes.impl` as they contain no public-facing API.
* Explicitly use an opaque handle for core API to represent encapsulated runtime state. The prior public but undocumented `Service` is now deprecated in favour of a private `Svc` with `hermes/open` returning `Closeable`.

## [1.0.804] - 2022-11-27

* Upgrade to Lucene 9.4.2 (and Lucene 8.11.2 when Java 8 compatibility required)
* Improve namespace layering structure by ensuring graph API only uses top-level APIs

## [1.0.792] - 2022-11-14

* Add `get-description` and `get-relationship` to top-level API
* Add polymorphic `get-component` via graph API
* Add additional reference set item resolution via graph API
* Address miscellaneous code linting (removal unused imports and requires, avoid shadowing vars, improved comments / docstrings)

## [1.0.772] - 2022-11-08

* Tweak indexing so that reference set items are indexed in a separate pass as
an interim step during import, for refset reification, and then re-indexed in
the formal 'index' step.
* Update documentation to recommend compaction should be run *after* indexing, now
that the core datastore is updated during indexing.

## [1.0.770] - 2022-11-07

* Fix [#42](https://github.com/wardle/hermes/issues/42) in which relationship indices could be incorrect if
more than one relationship in a distribution relates to the same source-target-type tuple.
* Add `intersect-ecl` to core library to intersect a set of concept identifiers with an ECL expression.

## [1.0.764] - 2022-10-23

* Add recognised installed locales into status report
* Harmonise parameter style for HTTP REST server endpoints

## [1.0.754] - 2022-10-22

* Upgrade dependencies (including netty-buffer,logback-classic and tools.cli)
* Add automated release to GitHub for uberjar, to supplement automation to clojars for library jar

## [1.0.734] - 2022-10-15

* Add support to automatically remove duplicates during search, when term and conceptId match.
* Add ability to explicitly include or exclude inactive concepts and descriptions from HTTP API

## [1.0.712] - 2022-08-14

* Tweak logging during import
* Refine handling of distribution metadata
* Remove unused code
* Fix graph resolution of a concept's membership of reference sets (via properties /refsetIds and /refsetItems).
* Upgrade dependencies (Lucene 9.3, netty buffers 4.1.79)

## [0.12.684] - 2022-06-12

* Add ability to download a specific release by date, for UK users.

## [0.12.681] - 2022-06-08

* Improve logging of metadata when importing distribution(s)
* For uberjar, fully ahead-of-time (AOT) compile, elide some metadata and use direct-linking
* Reduce logging during build process

## [0.12.664] - 2022-06-02

* More deterministic build for uberjars
* Reduce build product sizes by reducing dependencies
* Simplify usage when used as a library by Java clients, with an externally defined Java API.
* Avoid ahead-of-time compilation when used as a library
* Improve logging for distribution import
* Upgrade dependencies (Lucene v9.2, trud v1.0.80,

## [0.12.644] - 2022-05-17

* Improve download provider parameters so can optionally use explicit assignment e.g. api-key=../trud/api-key.txt

## [0.12.640] - 2022-05-10

* Switch to new lmdb storage backend, version 'lmdb/15'
* Speed improvements and optional compaction step to reduce database size

## [0.11.604] - 2022-05-06

* Bump file-based database to 0.11
* Improve refset extended attribute support
* Add new search index 'members.db' for search of reference set members
* Partial ECL v2.0 support including +HISTORY and member filters
* Add support for lucene v8 usage when required (e.g. for Java 8 compatibility)

## [0.10.533] - 2022-04-11

* New two-phase import permitting reification of refset items on import.
* Return refset items with extended attributes by default in graph and HTTP APIs.

## [0.10.519] - 2022-04-09

* Improve speed and error handling in import
* Revise approach to extended fields in reference set items
* Bump to version 0.7 of the file-based database given changes in schema.
This means this version will refuse to read databases created in prior versions.
* Add runtime reification of refset items for those not reified during import.

## [0.9.486] - 2022-04-03

* Add specifications for all supported SNOMED CT entities
* Add generative tests for parsing and unparsing SNOMED data files
* Add synth_test.clj to export and then re-import generated synthetic data
* Bump to Clojure 1.11.0
* Speed up import and indexing

## [0.9.458] - 2022-03-27

* Upgrade to Lucene 9.1
* Add and improve graph API resolvers
* Improve synthetic and live test suite
* Fix extended reference set import pattern matching

## [0.9.408] - 2022-03-21

* Add synthetic SNOMED data generation
* Much more complete automated testing using synthetic data
* Add greater instrumentation when in development or testing
* Add import of OWL reference set types
* Fix accept-language parsing and fallback in http server

## [0.9.369] - 2022-02-17

* Bump to Lucene 9.0 - hermes now requires JDK 11 or newer.
* Switch to using clojure.data.json for JSON export.
* Bump other minor outdated dependencies (logback, trud).

## [0.9.362] - 2022-02-15

* Support for mapping concepts into a defined subset of concepts.
* Add `get-synonyms` convenience function
* Expose `get-all-children` at top-level API

## [0.8.341] - 2022-01-22

* Bump to Apache Lucene 8.11.0 - no API or index changes, but simply bug fixes
* Add --allowed-origins option to server to enable configuration of CORS, if required
* Add build via [tools.build](https://github.com/clojure/tools.build)
* Add deployment to clojars.

## [0.8.3] - 2021-11-04

* More complete UK language refset priority list
* Fail fast if there are any issues caught during processing (e.g. broken data such as invalid dates)
* Optimise import, parsing and storage flow. Better handling of errors during import.
* Fix import of simple reference sets, including when 'Simple' not in summary field of filename
* Tidy status output when importing data if no metadata found.
* Add support for simple reference set extensions with flexible fields based on 's' 'c' or 'i' in filename for local customisation

## [0.8.2] - 2021-10-31

* Status command now prints installed reference sets, and optionally counts of SNOMED data
* Add `-v` `--verbose` flag to increase verbosity for commands, although they're pretty verbose already
* Better error reporting during import

## [0.8.1] - 2021-10-30

* Add explicit choice of locale at time of index creation for preferred concept cache. Hermes supports multiple languages but for convenience caches the preferred synonym for a given locale (or set of reference sets) in the search index.
* Fallback to en-US if chosen locale, or system default locale, does not have a known set of 'best' language reference sets

## [0.8.0] - 2021-10-24

* Add fuzzy and fallback-fuzzy search to graph API.
* Add `get-all-parents`, and `get-parent-relationships` to core API
* Permit configuration of with-historical to allow choice of association refset types
* Add ECL membership check
* Add reverse cross-map prefix search (useful for ICD-10 and Read)
* Optimisations

## [0.7.5] - 2021-09-13

* Fix handling of '<<' in expressions.
* Improve validation of HTTP parameters
* Backend paths-to-root and some-indexed for dimensionality reduction work

## [0.7.4] - 2021-07-27

* Make JSON default for HTTP server
* Add refsets HTTP endpoint

## [0.7.3] - 2021-07-27

* Add reverse index specifically for association reference set items
* Add expand API endpoint to HTTP server, including historical if requested

## [0.7.2] - 2021-07-20

* Bind address specified at command line now actually used.

## [0.7.1] - 2021-06-04

* Add support for new SNOMED filename naming system used by UK since May 21
* Force UTF-8 encoding to ensure works on platforms with different default character encoding.

## [0.7.0] - 2021-05-31

* New graph API using declarative approach permitting clients to ask for exactly what they need
* Expose fuzzy search in REST API.
* Restructuring - separate library code from cli commands / server
* Add rudimentary GitHub Actions tests, but not yet using live db
* Add historical associations reference set support
* Update database version to v0.6 given new indexes.
* Better query re-writing for when single must-not clauses used alone.

## [0.6.2] - 2021-04-20

* Permit prefix search to run with one character or more, rather than minimum of three, for better autocompletion functionality.

## [0.6.1] - 2021-04-19

* Upgrade dependencies
* Temporarily bind to 0.0.0.0 pending more complete server configuration options

## [0.6.0] - 2021-03-31

* Support for unlimited results when used as a library, and when processing expressions
* Harmonise web service key names to use camel case and not mix in kebab-case.
* Expose library API call to get installed reference sets
* Expose support for `Accept-Language` using BCP 47 language tags in REST server, with additional support for specific language reference set extension of form `en-gb-x-XXXX` where XXXX is preferred language refset identifier.  
* Release information included in log files

## [0.5.0] - 2021-03-09

* Minor fixes

## [0.4.0] - 2021-03-08

* Major change to backend store with new custom serialization resulting in enormous speed-up and size benefits.
* UK dictionary of medicines and devices (dm+d) custom code extracted to [another repository](https://github.com/wardle/dmd)
* Add support for transitive synonyms

## [0.3.0] - 2021-01-27

* Add special custom extension for UK dictionary of medicines and devices (dm+d) to bring in non-SNOMED BSA data
* SNOMED ECL (expression constraint language) support
* SNOMED CG (compositional grammar) support  
* Major improvements to server and backend. Unified terminology service abstracting underlying implementations.

## [0.2.0] - 2020-11-18

* Add search and autocompletion using Apache Lucene

## [0.1.0] - 2020-11-12

* Basic SNOMED service (store/retrieval/inference)
