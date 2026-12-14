# 0001. Record architecture decisions

- Status: Accepted
- Date: 2026-12-14

## Context

The README must justify every tool choice ("pourquoi celui-ci plutôt qu'un autre") and the choices
are discussed during the demonstration. `docs/ARCHITECTURE.md` describes the target system but not
the reasoning history, and several of its assumptions were invalidated by the real cluster.

## Decision

We keep Architecture Decision Records in `docs/adr/`, one file per key decision, numbered
`NNNN-kebab-title.md`, using `template.md` (Context / Decision / Consequences / Alternatives).

- An ADR is never rewritten once Accepted: a new ADR supersedes it and both statuses are updated.
- `docs/ARCHITECTURE.md` remains the description of the current target; when an ADR changes it,
  the affected section is updated in the same commit and the decision log (section 17) links the ADR.
- The README "Choices" table links to the ADRs instead of repeating them.

## Consequences

Decisions and their rationale are reviewable in merge requests and reusable for the README and the
oral defence. Writing an ADR becomes part of the definition of done of any structural change.
