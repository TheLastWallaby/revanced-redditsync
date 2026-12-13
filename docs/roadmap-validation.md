# Pending service and phone checks for #132

On 12 December 2026 the local investigation used checksum-verified stock
Sync 23033 and the cumulative patch sources at `c302e6f`. Windows had Java 17
and Python 3.11. No Android device session or authenticated Reddit observations
were available. The device model, Android and WebView versions, theme, region
and navigation mode are unknown. The steps below are pending, not phone results.

## Popular Everywhere ([#117](https://github.com/TheLastWallaby/revanced-redditsync/issues/117))

**Withhold the control.** Stock Sync recognizes Popular as a listing and
builds pages using an after cursor. Inspection found no `geo_filter` in
stock code. A [November developer report](https://www.reddit.com/r/redditdev/comments/1y20qb0/geo_filter_works_with_old_reddit_but_not_json_api/)
describes regional JSON results despite an effective website filter. This
does not establish how an authenticated request from Sync behaves.

1. With one signed-in account, fixed sort and page size, compare the default,
   `geo_filter=GLOBAL` and a country filter. Fetch at least two pages per
   setting, starting each with no cursor and continuing with its own cursor.
2. Compare ordered post overlap and country-specific differences. Repeat
   the default to estimate normal feed churn. A 200, a changed ranking or
   one coincidentally identical page is inconclusive. Record aggregate
   counts, rejection status and whether the effect persisted on page two.
3. Only after a reproducible effect, add a remembered choice and include it
   in cache and cursor identity. Verify restart, switching back with sort
   preserved, an unrelated subreddit and rejection without a global label.

## Other discussions ([#103](https://github.com/TheLastWallaby/revanced-redditsync/issues/103))

**Do not switch the endpoint yet.** Both entry points use a URL listing.
Stock `d7.d.i` already form-encodes the article in `seen###`. The posts
request appends that value to `submit.json?url=` and removes authorization
for the submit route. [Spoof client](../src/patches/OfficialSyncPatches.kt)
changes both host strings. Changing the destination alone cannot supply the
original submission ID for exclusion.

[Reddit documents URL lookup with read access](https://www.reddit.com/dev/api/#GET_api_info).
[Issue #48](https://github.com/TheLastWallaby/revanced-redditsync/issues/48)
retired ID-based lookups. Neither that history nor a synthetic listing proves
that URL lookup works for this client. Duplicates by post ID cannot cover a
pasted article without a post ID.

1. Compare a known multi-submission article with a single-submission control
   on the authorized OAuth origin. Check status, content type, listing shape,
   article identity and next-page behavior separately. Never forward a token
   on a redirect. Distinguish HTML, denial and malformed data from no matches.
2. Exercise the comments sheet and pasted-URL chip. Include an article query
   with a literal plus and an escaped ampersand. One form decode of the URL
   parameter must recover the exact input. Exclude only the known original.
3. Before adoption, cover the parser and both actions in fixtures, including
   repeated cursors, an original-plus-duplicates array and unrelated feeds.

## Gallery item identity ([#133](https://github.com/TheLastWallaby/revanced-redditsync/issues/133))

**Keep ordinary opening behavior.** [LinkNormalizer](../src/extension/app/revanced/extension/synccompat/LinkNormalizer.java)
recognizes a gallery post ID. [GalleryCompat](../src/extension/app/revanced/extension/synccompat/GalleryCompat.java)
uses ordered media IDs and a saved position. Neither establishes that an
opaque share token, a URL index or an image filename identifies a particular
item in the shared post. No verified Reddit share with both identities was
available. A direct image URL alone cannot identify a unique parent gallery.

1. Compare ordinary and item-specific shares for two images of one public
   gallery, including the final Reddit destination. Preserve the URL shape
   and consistent placeholder IDs. Omit share tokens and signed values.
2. Once a mapping is confirmed, match it against the ordered items once.
   Test a missing predecessor, an unknown ID, crosspost fallback, a swipe
   followed by refresh and opening a second gallery. Keep signed URLs intact.

## Login ([#134](https://github.com/TheLastWallaby/revanced-redditsync/issues/134))

[The earlier phone report](https://github.com/TheLastWallaby/revanced-redditsync/issues/50)
described successful sign-in on v0.6.10. The current bundled OAuth port
changes login hosts and redirect configuration. The fixture suite can check
those edits but cannot display a region-specific consent prompt. No remaining
failure was reproduced locally. Keep redirect validation and sessions intact.

1. With an existing session, start adding an account on the cumulative build.
   Check keyboard input, cookies and consent. Cancel, deny, retry and approve.
2. Check that the existing session survives cancellation, a failure offers
   retry and successful consent returns once. Record only the step and screen
   where progress stops. Exclude credentials, cookies, redirect URLs and codes.

## Swipe back ([#138](https://github.com/TheLastWallaby/revanced-redditsync/issues/138))

The stock activity and fragment code contains multiple navigation paths.
Without a failing screen pair, an activity-wide background override would
affect unverified transitions. No gesture was executed in this environment.

1. Record the device, Android version, navigation mode and theme. Scroll a
   feed, open comments, scroll again and slowly drag back halfway. Identify
   the visible background, then cancel and check the current scroll position.
2. Complete the gesture and check the prior feed position. Repeat with a
   second screen pair and normal Back in both themes. Record the first
   failing transition before selecting a callback to change.
