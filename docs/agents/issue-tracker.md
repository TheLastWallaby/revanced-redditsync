# GitHub Issues

Track issues and specifications in [TheLastWallaby/revanced-redditsync](https://github.com/TheLastWallaby/revanced-redditsync/issues).
Use the GitHub CLI from this checkout. Before the first write in a session, run
`gh repo view --json nameWithOwner --jq .nameWithOwner`. If the default target
differs, pass `--repo TheLastWallaby/revanced-redditsync` explicitly. Keep all
issue operations in this repository.

## Working with issues

- To fetch a ticket, run `gh issue view <number> --json number,title,body,labels,comments`.
- Search existing work with `gh issue list --state all --search "<terms>"`
  and `gh pr list --state open`. Update an existing issue or PR when appropriate.
- To publish a new ticket, run `gh issue create --title "<title>" --body-file <file>`.
  Keep credentials, private APK locations and disassembly out of public issues.
- Add a comment with `gh issue comment <number> --body-file <file>`. Change labels
  with `gh issue edit <number> --add-label <label>` or `--remove-label <label>`.
- When closing a resolved issue, post the explanation and verification evidence
  before running `gh issue close <number>`.

## Sub-issues and blockers

Use GitHub's native relationships. Add `--parent <parent>` or
`--blocked-by <numbers>` to `gh issue create` for new tickets. For existing
tickets, use `gh issue edit <parent> --add-sub-issue <child>` and
`gh issue edit <child> --add-blocked-by <blocker>` as appropriate.

Check open blockers with
`gh api repos/TheLastWallaby/revanced-redditsync/issues/<number> --jq .issue_dependencies_summary.blocked_by`.
A ticket is unblocked when all blockers are closed. If native relationships
are unavailable, record the parent and blocking issue numbers at the top of
the child issue and check their states directly.

## Pull requests as a triage surface

**PRs as a request surface: no.**

Keep external pull requests outside the issue triage queue. Check whether a
bare number refers to a PR with `gh pr view <number>` before treating it as an issue.
