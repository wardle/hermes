# ECL Implementation Status

This document tracks which [Expression Constraint Language](http://snomed.org/ecl) 
features Hermes supports. For usage examples with the HTTP API, see 
[search-and-ecl.md](search-and-ecl.md).

Hermes parses the full ECL v2.3 grammar. The parser accepts all valid ECL 
expressions; limitations are in the evaluator, which throws an exception for 
unsupported clauses. This means adding support for a feature never requires 
changing the grammar — only adding evaluation logic. For string values in 
attribute refinements, the parser also accepts the v2.2 `match:` and `wild:` 
search terms, which v2.3 replaced with exact strings.

## ECL Core and Extended profiles

ECL v2.3 (March 2026) introduced two conformance profiles, defined by 
separate ABNF grammars in the 
[IHTSDO ECL repository](https://github.com/IHTSDO/snomed-expression-constraint-language):

- **ECL Core** — a minimal subset for terminology servers. Covers hierarchy 
  operators, refinements (expression, numeric, string and boolean comparison), 
  compound expressions, attribute groups (without cardinality), dot notation, 
  memberOf, concept active filter, history supplements, and comments. No 
  cardinality, no reverse flag, no description or member filters.
- **ECL Extended** — everything in Core plus cardinality, reverse flag, 
  description/concept/member filters, dialect filters, alternate identifiers, 
  and reference set field selection.

Hermes implements ECL Core, except for some uses of a wildcard attribute 
name: `* = *`, `* != X`, and a numeric, string or boolean comparison with 
`*`. Hermes also implements most of ECL Extended. See the summary table below 
for complete status.

## Summary

| Feature | Profile | Status |
|---|---|---|
| Descendant of (`<`) | Core | Yes |
| Descendant or self of (`<<`) | Core | Yes |
| Child of (`<!`) | Core | Yes |
| Child or self of (`<<!`) | Core | Yes |
| Ancestor of (`>`) | Core | Yes |
| Ancestor or self of (`>>`) | Core | Yes |
| Parent of (`>!`) | Core | Yes |
| Parent or self of (`>>!`) | Core | Yes |
| Top of set (`!!>`) | Core | Yes |
| Bottom of set (`!!<`) | Core | Yes |
| Wildcard (`*`) | Core | Yes |
| Wildcard `> *`, `>! *` | Core | Yes |
| Top and bottom of a single concept (`!!> 24700007`) | Core | Yes |
| Concept references with pipe terms | Core | Yes |
| Conjunction (`AND`, `,`) | Core | Yes |
| Disjunction (`OR`) | Core | Yes |
| Exclusion (`MINUS`) | Core | Yes |
| Nested expressions `( )` | Core | Yes |
| Attribute refinement (`:`) | Core | Yes |
| Expression comparison (`=`, `!=`) | Core | Yes |
| Numeric concrete (`#value`) | Core | Yes |
| String concrete (`"value"`) | Core | Yes |
| Boolean concrete (`true`/`false`) | Core | Yes |
| Attribute groups `{ }` | Core | Yes |
| Disjunction and brackets within attribute groups | Core | Yes |
| Dot notation (`.`) | Core | Yes |
| MemberOf (`^`) | Core | Yes |
| MemberOf with wildcard (`^ *`) | Core | Yes |
| RefsetContainingAny (`^R`) | Core | Yes |
| Concept active filter | Core | Yes |
| Active filter wildcard (`active = *`) | Core | Yes |
| History supplements | Core | Yes |
| Comments (`/* */`) | Core | Yes |
| Attribute cardinality (`[min..max]`) | Extended | Yes |
| Attribute cardinality within a group | Extended | Yes |
| Attribute group cardinality | Extended | Yes |
| Cardinality + reverse flag | Extended | Planned |
| `[0..0]` with `!=` outside a group | Extended | Planned |
| Reverse flag (`R`) | Extended | Yes |
| Reverse flag within a group, or with a wildcard attribute name | Extended | Planned |
| Refset field selection (`^ [field]`) | Extended | No |
| Description term filter | Extended | Yes |
| Description type filter | Extended | Yes |
| Description dialect filter (`=` only) | Extended | Yes |
| Description active filter | Extended | Yes |
| Description module filter | Extended | Planned |
| Description effectiveTime filter | Extended | No |
| Description ID filter | Extended | Planned |
| Description language filter | Extended | No |
| Concept definition status filter | Extended | No |
| Concept module filter | Extended | No |
| Concept effectiveTime filter | Extended | No |
| Member active filter | Extended | Yes |
| Member module filter | Extended | Yes |
| Member effectiveTime filter | Extended | Yes |
| Member field filters (no time) | Extended | Yes |
| Alternate identifiers | Extended | No |

## Supported features

### Hierarchy operators

All ten hierarchy operators are supported: `<`, `<<`, `<!`, `<<!`, `>`, `>>`, 
`>!`, `>>!`, `!!>`, and `!!<`, including with the wildcard (`> *` and `>! *` 
give every concept that has a subtype). Top and bottom of set on a single 
concept (`!!> 24700007`) give that concept.

### Compound expressions

Conjunction (`AND` and `,`), disjunction (`OR`), and exclusion (`MINUS`) are 
all supported, including nested parenthesized expressions.

### Refinements

Attribute refinements with expression comparison operators (`=`, `!=`) and 
numeric concrete values (`#250`, `#62.5`) with all comparison operators 
(`=`, `!=`, `<`, `<=`, `>`, `>=`) are supported.

String concrete values (e.g., `3460481009 = "PANADOL"`) and boolean concrete 
values (e.g., `859999999102 = true`) are supported with `=` and `!=`. A 
string must match exactly and is case sensitive. The v2.2 wildcard search 
term is also supported (`= wild:"PANA*"`), and ignores case. A value of one 
type never equals a value of another, so `1142135004 = "250"` matches 
nothing when the attribute holds numbers.

A set of strings matches a value equal to any of them 
(`= ("PANADOL" "NUROFEN")`), and may mix exact strings and wildcard search 
terms. With `!=`, a value matches when it equals none of them.

A string or boolean comparison with a wildcard attribute name is not 
supported.

Attributes can be combined with conjunction (`AND`, `,`) or disjunction 
(`OR`). As the specification requires, the two cannot be mixed without 
brackets: `a = b AND c = d OR e = f` is rejected as a syntax error.

### Attribute groups

Attribute groups with same-group semantics are supported. Attributes within 
`{ }` can be combined with conjunction (`AND`, `,`) or disjunction (`OR`), 
and bracketed to nest one within the other, e.g. 
`{ (a = b, c = d) OR e = f }`.

Within a group, the reverse flag is not yet supported. A wildcard attribute name within a group is supported only 
with `=` and a value other than the wildcard, e.g. `{ * = << 372687004 }`.

### Cardinality

Cardinality constraints are supported on individual attributes (`[0..0]`, 
`[1..1]`, `[0..1]`, `[2..*]`, etc.), on attribute groups 
(`[1..3] { ... }`), and on attributes within a group 
(`{ [0..1] 363698007 = < 91723000 }`). The count is of the attributes that 
match the value, not of every value of the attribute. Outside a group, 
matching attributes are counted in every relationship group, so the same 
value in two groups counts twice. Within a group, the count is of the 
matching values in a single relationship group. Group cardinality counts 
relationship groups only: ungrouped attributes are not counted as a group.

Combined cardinality with reverse flag (`[3..3] R 127489000 = *`) and, 
outside a group, `[0..0]` with `!=` (universal quantification) are not yet 
supported.

### Dot notation

Single and chained dot notation for attribute value navigation is supported:
`. 363698007` and `. 363698007 . 116680003`.

### MemberOf

MemberOf (`^`) is supported with concept IDs (`^ 723264001`), wildcards 
(`^ *` for all installed reference sets), and nested expressions 
(`^ (<< 723264001)`). Member filter constraints can be applied to refine 
results, including with a wildcard (`^ * {{ M active = false }}`). A member 
filter is rejected unless it follows memberOf.

MemberOf is not supported on a language reference set, as its members are 
descriptions rather than concepts.

RefsetContainingAny (`^R`) gives the reference sets with an active member 
whose referenced component is one of the given concepts: `^R 24700007`, 
`^R (<< 24700007)`, or `^R *` for every reference set with a concept as a 
member.

Reference set field selection (`^ [targetComponentId] ...`) is not supported.

### Reverse flag

The reverse flag (`R`) is supported on simple attributes. It is not yet 
supported in combination with cardinality constraints, within an attribute 
group, or with a wildcard attribute name (`R * = ...`). It is rejected with 
a concrete value (`R 1142135004 = #250`), as a value is not a concept.

### Description filters

Supported description filters:

- **Term filter**: match (`term = "heart attack"`) and wildcard 
  (`term = wild:"*sclero*"`) with locale-aware case folding
- **Type filter**: by token (`type = syn`, `type = fsn`, `type = def`) and 
  by ID (`typeId = 900000000000013009`)
- **Dialect filter**: by alias (`dialect = en-gb`) and by ID 
  (`dialectId = 999001261000000100`), including dialect sets 
  (`dialect = (en-gb en-us)`). Only the `=` operator is supported; `!=` is 
  not yet implemented, nor are per-dialect acceptability annotations 
  (e.g. `dialect = (en-gb preferred)`)
- **Active filter**: `active = true` / `active = 1`, or `active = *` for 
  active and inactive descriptions

A concept matches a filter constraint (`{{ ... }}`) when one of its 
descriptions satisfies every filter in that constraint. When there are several 
constraints, each may be satisfied by a different description, so 
`< 64572001 {{ term = "eye" }} {{ term = wild:"*itis" }}` matches 
Conjunctivitis through "Pink eye disease" and "Conjunctivitis". Only active 
descriptions match unless the constraint includes an active filter.

### Concept filters

Only the active filter is supported (`{{ C active = true }}`, or 
`{{ C active = * }}` for either). Definition 
status, module, and effectiveTime filters are not planned — see below.

### Member filters

All member filter types are supported:

- **Active filter**: `{{ M active = true }}`, or `{{ M active = * }}` for 
  active and inactive members
- **Module filter**: `{{ M moduleId = ... }}` with `=` and `!=`
- **EffectiveTime filter**: with all comparison operators
- **Field filters**: numeric, boolean, string (typed search), and expression 
  comparison on arbitrary reference set member fields (e.g., 
  `{{ M mapTarget = "J45.9" }}`). Time comparison on arbitrary fields is not 
  yet supported (only the dedicated `effectiveTime` filter handles dates)

### History supplements

All history profiles are supported: `{{ +HISTORY }}`, `{{ +HISTORY-MIN }}`, 
`{{ +HISTORY-MOD }}`, `{{ +HISTORY-MAX }}`, and custom history subsets 
(`{{ +HISTORY (subexpression) }}`).

### Comments

Block comments (`/* ... */`) are supported.

## Planned

Features that will be implemented:

| Feature | Notes |
|---|---|
| Per-dialect acceptability annotations | `dialect = (en-gb preferred)` syntax parses but the evaluator does not yet treat the acceptability token as distinct from a dialect alias. |
| Cardinality + reverse flag | `[3..3] R 127489000 = *`. Combined constraint. |
| `[0..0]` with `!=` outside a group | Universal quantification. Requires care to implement correctly. Supported within a group. |
| Reverse flag within a group | `{ R 127489000 = < 27658006 }`. |
| Reverse flag with a wildcard attribute name | `R * = 776168003`. |
| Dialect filter `!=` | Dialect filters currently only support the `=` operator. |
| Description module filter | The index already stores `module-id`; only evaluator wiring is needed. |
| Description ID filter | The index already stores `description-id` with query helpers in place. |

## Not currently supported

These features are parsed by the grammar but aren't currently implemented. 
Most would require expanding the search index — increasing database size for 
all users — to serve use cases that are primarily relevant to authoring tools 
rather than clinical or analytic use. Others, such as the language filter, are 
omitted because they are deprecated in the ECL specification and superseded by 
better-supported constructs. If you have a use case for one of these features, 
please open an issue and explain the clinical, analytic, or interoperability 
need — none of these are closed doors.

| Feature | Rationale |
|---|---|
| Concept definition status filter | Requires indexing definition status. Primarily useful in authoring (distinguishing primitive from fully defined concepts). |
| Concept module filter | Requires indexing module ID on concepts. Authoring and release management use case. |
| Concept effectiveTime filter | Requires indexing effective time on concepts. Authoring and release management use case. |
| Description effectiveTime filter | Requires indexing effective time on descriptions. Authoring and release management use case. |
| Alternate identifiers | Requires external identifier mapping infrastructure (e.g., LOINC scheme aliases). Cross-terminology mapping is handled via reference set member filters instead. |
| Refset field selection | `^ [targetComponentId] ...` — returns specific fields from reference set members rather than concepts. Complex to implement and a niche use case. |
| Language filter | Deprecated in the ECL specification and semantically weaker than dialect filters. `language = en` only matches the coarse two-letter description language code; it cannot express language reference set membership or acceptability (for example en-GB preferred vs acceptable). Hermes intentionally supports dialect filters instead, because they match how SNOMED CT language selection is performed in practice. |
