# Domain documentation

Treat Sync compatibility patches as one domain across the patch bundle,
extension code, tests and build tooling.

## Before exploring a change

Read the root `GLOSSARY.md` and any relevant architecture decision records
under `docs/adr/` when they exist. If either is absent, proceed silently.
Create documentation as terms or decisions are settled.

## Terminology

Use the glossary's terms consistently in issue titles, proposals, tests and
documentation. When a term is missing, check existing repository usage before
introducing new vocabulary. Record agreed definitions in the root glossary.

## Architecture decisions

Keep decisions in numbered Markdown files under `docs/adr/`. If a proposed
change conflicts with a recorded decision, identify the record, explain the
conflict and state why the decision may need revisiting.
