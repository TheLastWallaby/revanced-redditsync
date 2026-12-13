# Native Reddit Chat in Sync 23033 (#143)

**Retain compose, the Reddit Chat handoff and the read-only PM archive.**
The [public API reference](https://www.reddit.com/dev/api/#section_messages)
documents messages under `privatemessages`. Reddit's
[August 2025 transition notice](https://support.reddithelp.com/hc/en-us/articles/40018943136660-Changelog-August-7-2025)
describes website compose delivery to Chat and the PM archive. It does
not specify a third-party Chat protocol. [Developer reports](https://www.reddit.com/r/redditdev/comments/1mi5ewj/)
also describe recipient-dependent failures. No public native Chat scope was
identified for any of the three operations below.

| Operation | Supported adjacent behavior | Missing evidence and safe response |
| --- | --- | --- |
| Read | The messages inbox can return listing children with author, body and identifiers, paged with listing cursors where supplied. Account visibility applies. | No completeness guarantee for conversations, requests, participants, history cursors or read receipts. An empty inbox or 403 says nothing about Chat history |
| Start | Existing `api/compose` accepts a recipient, subject and text for eligible destinations. Some user messages reach Chat. Subreddit recipients follow the modmail path | No documented Chat request ID, recipient eligibility check or acceptance signal. Recipient settings and account restrictions may prevent contact. Preserve the draft on restrictions |
| Send in an existing conversation | Sync can reply to supported message items. A message parent ID identifies that item | No supported Chat thread address, membership check, delivery receipt or deduplication key found. A timeout leaves delivery unknown. Avoid automatic resend |

## Synthetic checks against Sync

- A new direct message to a user with an empty subject uses U+200B. A
  subreddit message keeps its subject requirement. A successful compose
  response alone cannot confirm Chat delivery. See [ChatComposePatchTest](../tests/ChatComposePatchTest.java)
  and the [v0.7.8 observations](../README.md#v078-chats-without-a-subject-and-restoring-deleted-posts).
- A compose error containing `RESTRICTED_TO_PM` offers the Reddit handoff.
  An unrelated rejection stays on the ordinary error path. Opening Chat
  must not put a draft or recipient into the URL. See
  [MessagingHandoffTest](../tests/MessagingHandoffTest.java) and
  [MessagingHandoffPatchTest](../tests/MessagingHandoffPatchTest.java).
- An inbox page with one reply and no next cursor ends that listing.
  It cannot establish whether another conversation exists. Use Reddit for
  Chat history and the archive for historical PMs.

No messages were sent or private conversations collected. Revisit each
operation independently if Reddit publishes a supported interface and
permission model for installed third-party clients.
