# Native poll voting in Sync 23033 (#142)

**Keep option display and the Reddit voting link.** The public
[API vote operation](https://www.reddit.com/dev/api/#POST_api_vote)
uses the `vote` scope and a direction for a post or comment. It has no
poll option parameter. No supported poll submission operation, authorization
scope, idempotency guarantee or receipt was identified for this client.

A visible submission fetched with `read` can supply `poll_data`.
[PRAW's PollData model](https://praw.readthedocs.io/en/stable/code_overview/other/polldata.html)
describes options, total votes, closing time and the user's selection.
[PollCompat](../src/extension/app/revanced/extension/synccompat/PollCompat.java)
matches the raw string selection to an option ID. Individual vote counts
can be absent. A displayed poll or an upcoming deadline cannot establish
account eligibility, membership requirements or whether Reddit accepts a vote.

## Synthetic decision cases

Start with options `{"id":"1","text":"A"}` and `{"id":"2","text":"B"}`.
The first three rows correspond to display cases in
[PollCompatTest](../tests/PollCompatTest.java). The write outcomes are
hypothetical because no supported write route was found.

| State or response | Interpretation and action |
| --- | --- |
| Future deadline, no selection | Show options. Open Reddit to check eligibility and vote |
| Same account returns `user_selection: "2"` | Mark B selected. Avoid repeat submission |
| Deadline at or before now | Show closed status. Preserve available results and prior selection |
| Denial, including a closed or already-voted rejection | Do not claim success or retry. Let Reddit show restrictions |
| Timeout followed by a fresh matching selection | Report the observed selection only. It could predate the attempt |
| Timeout followed by absent, unknown or different selection, stale totals or a failed read | Outcome unresolved. Never resubmit to find out |

A fresh same-account read can show a selection when supplied. No consistency
or freshness guarantee ties it to a particular action. Reconsider native
voting only with a supported write contract and reliable reconciliation.
[PollPatchTest](../tests/PollPatchTest.java) covers routing to the browser.
No live votes were cast.
