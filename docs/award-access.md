# Award details in Sync 23033 (#141)

**Retain the award sheet and Reddit handoff.** There is no reliable basis for
claiming a complete inventory of current awards. The [Data API reference](https://www.reddit.com/dev/api/#GET_comments_%7Barticle%7D)
documents reading threads with OAuth `read`. Access also depends on visibility
of the community and item. No additional public permission or documented
current award inventory was identified. In the [award rollout discussion](https://www.reddit.com/r/modnews/comments/1css2xx/),
developers reported empty legacy arrays and zero totals on visibly awarded
content. That is evidence against interpreting those fields as complete.

## Reading a thread

These cases apply once the sheet opens. Sync first checks the listing's
`total_awards_received` and hides the entry point unless it is positive.
That [prevented phone testers](../README.md#awards-sheet-and-gallery-fallback-without-apiinfo-issue-48)
from reaching the sheet. A missing or zero listing count therefore says
nothing about what a subsequent thread lookup would return.

For a post, match the requested `t3_` fullname in the first listing. For a
comment, require its parent post and match the requested `t1_` in the second
listing. Never substitute the parent's awards for a missing comment. Both
types can supply the same legacy `all_awardings` entries. The following
synthetic cases summarize [AwardCompatTest](../tests/AwardCompatTest.java)
and [the sheet parser](../src/extension/app/revanced/extension/synccompat/AwardCompat.java).

| Response for the matched item | Sheet behavior | What a reader can infer |
| --- | --- | --- |
| Named entry with count 2, description and icon | Shows the name, two awards and available details | Two reported for this legacy entry |
| Named entry without count or icon, plus an unnamed entry | Keeps the name, defaults its count to one, skips the unnamed entry | Count is a display fallback. Completeness is unknown |
| Empty array, even alongside `total_awards_received: 0` | No awards listed, with Reddit link when available | No legacy entries returned |
| Absent, null, malformed or entirely unusable entries | Details unavailable, with Reddit link when available | Unknown |
| HTTP 403, missing item or malformed thread | Load, lookup or parsing error | No award conclusion |

A genuine zero would require an authoritative, complete response for that
item and award generation. None of these examples establishes that. A zero
count on a named entry is also clamped to one by the existing renderer.
Defer changes until documented coverage and consented, sanitized examples
for both item types establish which counts are authoritative.
