package app.revanced.extension.synccompat;

import app.revanced.extension.shared.Utils;
import com.android.volley.NetworkResponse;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Profile listings that Reddit answers with nothing, filled from the Arctic Shift archive.
 *
 * <p>Reddit lets users hide their posts and comments from their profile. Their Overview, Comments
 * and Submitted listings then come back empty, although the content is still public in the
 * communities where it was posted. Sync loads these listings with OAuthPostsRequest ({@code y8.k0})
 * from {@code user/<name>/<Section>.json}; the patch hands that request's URL and Reddit's answer to
 * {@link #response} before Sync parses it. When the answer is a listing with no children, the
 * archive's author search ({@code /api/posts/search}, {@code /api/comments/search}) supplies the
 * page instead, as an ordinary Reddit listing that Sync's own parser reads. Every other answer is
 * returned unchanged.
 *
 * <p>A profile can also hide only some of its posts and comments (those in chosen communities), so its
 * listings are not empty. The profile section sheet ({@code t9.l1}) then offers {@link #SHOW_ARCHIVE}:
 * {@link #archiveRow} names the row and {@link #section} turns the archive on or off for that user and
 * reloads the section shown. While it is on, every Overview, Comments and Submitted answer for that user
 * is replaced by the archive's, whatever Reddit sent. Switching accounts or profiles ends the selection.
 *
 * <p>Pages hold {@link #PAGE} items, newest first (Overview merges posts and comments). Their
 * {@code after} is the last item's fullname, so Sync pages as usual; the item's {@code created_utc}
 * is remembered, or looked up by ID, and becomes the archive's exclusive {@code before}.
 *
 * <p>Only the validated username, and when paging a timestamp or one item ID, is sent, over HTTPS to
 * one fixed host, by a client of its own: no Sync interceptors, cookies, Reddit authorization or
 * redirects. Time and size are bounded. Nothing is logged. The archived copies are as Arctic Shift
 * saved them, not live Reddit data.
 */
public final class ArchivedProfile {
    // Android 12+ shows at most two lines of a text toast and cuts the rest, so these stay short
    // (at most MAX_MESSAGE characters) and name no user: the profile on screen already does.
    public static final String SHOWING = "Showing archived history from Arctic Shift.";
    public static final String UNAVAILABLE = "Couldn't reach the Arctic Shift archive.";
    public static final String NO_MORE = "Couldn't load more from Arctic Shift.";
    public static final String NOTHING = "Arctic Shift has nothing for this profile.";
    public static final String SHOWING_REDDIT = "Showing this profile from Reddit.";
    /** The profile sheet's row: the archive is off for the user, or on. */
    public static final String SHOW_ARCHIVE = "Show Arctic Shift archive";
    public static final String SHOW_REDDIT = "Show Reddit's profile";
    static final int MAX_MESSAGE = 45;

    static final String HOST = "arctic-shift.photon-reddit.com";
    static final String POSTS = "/api/posts/search";
    static final String COMMENTS = "/api/comments/search";
    static final String POST_IDS = "/api/posts/ids";
    static final String COMMENT_IDS = "/api/comments/ids";
    static final int PAGE = 25;
    static final int REMEMBERED = 2000;

    // Limits are non-final so tests can shorten them.
    static int MAX_RESPONSE_BYTES = 8 * 1024 * 1024;
    static long CONNECT_TIMEOUT_MS = 10_000;
    static long READ_TIMEOUT_MS = 10_000;
    static long CALL_TIMEOUT_MS = 15_000;

    enum Section { OVERVIEW, COMMENTS, SUBMITTED }

    private static final Pattern PROFILE = Pattern.compile("/user/([A-Za-z0-9_-]{1,20})/(overview|comments|submitted)(?:\\.json)?/?",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern ANY_SECTION = Pattern.compile("/user/([A-Za-z0-9_-]{1,20})/([A-Za-z]+)(?:\\.json)?/?",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern USER = Pattern.compile("[A-Za-z0-9_-]{1,20}");
    private static final Pattern FULLNAME = Pattern.compile("(t[13])_([0-9a-z]{1,13})");
    private static final Pattern ID = Pattern.compile("[0-9a-z]{1,13}");

    interface Platform {
        /** Shows a short message on Sync's main thread. */
        void toast(String message);

        /** Sync's drawable for the archive row, or 0. */
        default int icon() { return 0; }
    }

    static Platform platform = new AndroidPlatform();
    private static volatile OkHttpClient client;

    // Replace the whole view on a switch. A late response can only populate its old caches.
    private static volatile View active;
    private static String account;
    private static final Map<Object, View> requests = new java.util.WeakHashMap<>();

    /** Capture the view at construction, before Volley queues the request. */
    public static synchronized void begin(Object request, String url) {
        View owner = remember(url);
        if (owner != null) requests.put(request, owner);
    }

    private static synchronized View owner(Object request, String url) {
        View captured = requests.get(request);
        return captured == null ? remember(url) : captured;
    }


    private static final class View {
        final String user;
        final boolean requested;
        final Section section;
        final Map<String, Long> created = cache();
        final Map<String, Set<String>> served = cache();

        View(String user, boolean requested, Section section) {
            this.user = user;
            this.requested = requested;
            this.section = section;
        }

        private static <T> Map<String, T> cache() {
            return Collections.synchronizedMap(new LinkedHashMap<String, T>(64, 0.75f, true) {
                @Override protected boolean removeEldestEntry(Map.Entry<String, T> eldest) {
                    return size() > REMEMBERED;
                }
            });
        }
    }

    /** Sync calls this when it assigns the username, including logout. Never pass a token. */
    public static synchronized void accountChanged(String username) {
        if (username == null || !username.equalsIgnoreCase(account)) active = null;
        account = username;
    }

    private static synchronized View view(String user) {
        if (active == null || !active.user.equalsIgnoreCase(user))
            active = new View(user, false, Section.OVERVIEW);
        return active;
    }

    private ArchivedProfile() {}

    /** One profile listing request, parsed from Sync's URL. */
    static final class Listing {
        final String user;
        final Section section;
        final String after;
        Listing(String user, Section section, String after) {
            this.user = user;
            this.section = section;
            this.after = after;
        }
    }

    /**
     * Called at the start of OAuthPostsRequest.parseNetworkResponse on Volley's network thread, with
     * the request's URL and Reddit's answer. Returns the answer Sync parses: Reddit's own, or an
     * archived page when Reddit's profile listing is empty or the archive was asked for. Never throws.
     */
    public static NetworkResponse response(String url, NetworkResponse reddit) {
        return response(null, url, reddit);
    }

    private static boolean obsolete(View current, Object request) {
        return current != active || (request instanceof com.android.volley.Request
                && ((com.android.volley.Request<?>) request).isCanceled());
    }

    private static synchronized void announce(View owner, String message) {
        // The platform captures active while we hold the account/selection lock.
        if (owner == active) platform.toast(message);
    }

    public static NetworkResponse manualResponse(Object request, String url, NetworkResponse reddit) {
        return response(request, url, reddit, false);
    }

    public static NetworkResponse response(Object request, String url, NetworkResponse reddit) {
        return response(request, url, reddit, true);
    }

    /** Null tells the injected parser to cancel delivery before touching Sync's cursor. */
    private static NetworkResponse response(Object request, String url, NetworkResponse reddit, boolean automatic) {
        try {
            View current = owner(request, url);
            Listing listing = listing(url);
            if (listing == null || reddit == null || reddit.statusCode != 200) return reddit;
            if (current == null || obsolete(current, request)) return null;
            boolean requested = current.requested;
            if (!requested && (!automatic || !empty(reddit.data))) return reddit;
            byte[] page;
            try {
                page = page(listing, current, request);
                if (obsolete(current, request)) return null;
            } catch (IOException | RuntimeException unreachable) {
                if (obsolete(current, request)) return null;
                announce(current, listing.after == null ? UNAVAILABLE : NO_MORE);
                // A later page of a requested archive ends the list rather than go on with Reddit's items.
                return requested && listing.after != null ? nothing(reddit) : reddit;
            }
            if (page == null) {
                if (!requested) return reddit;
                if (listing.after == null) announce(current, NOTHING);
                return nothing(reddit);
            }
            announce(current, SHOWING);
            return new NetworkResponse(200, page, false, reddit.networkTimeMs, reddit.allHeaders);
        } catch (Exception | LinkageError failed) {
            return reddit;
        }
    }

    /** An empty listing, which Sync reads like Reddit's own last page. */
    private static NetworkResponse nothing(NetworkResponse reddit) {
        byte[] empty = "{\"kind\":\"Listing\",\"data\":{\"after\":null,\"before\":null,\"dist\":0,\"children\":[]}}"
                .getBytes(StandardCharsets.UTF_8);
        return new NetworkResponse(200, empty, false, reddit.networkTimeMs, reddit.allHeaders);
    }

    /** Remembers which profile section Sync loads for a user, from any Reddit profile listing URL. */
    private static synchronized View remember(String url) {
        if (url == null) return null;
        try {
            URI parsed = new URI(url);
            String host = parsed.getHost(), path = parsed.getRawPath();
            if (host == null || path == null) return null;
            host = host.toLowerCase(Locale.ROOT);
            if (!host.equals("reddit.com") && !host.endsWith(".reddit.com")) return null;
            Matcher profile = ANY_SECTION.matcher(path);
            if (!profile.matches()) return null;
            Section section = Section.OVERVIEW;
            // Other sections (Upvoted, Saved...) have no archive; Overview is reloaded instead.
            for (Section known : Section.values()) if (known.name().equalsIgnoreCase(profile.group(2))) section = known;
            View current = view(profile.group(1));
            if (current.section != section) active = new View(current.user, current.requested, section);
            return active;
        } catch (URISyntaxException invalid) {
            return null;
        }
    }

    /**
     * Called at the end of the profile section sheet's items (ProfileSectionSelectionDialogBottomSheet
     * A4) with the profile's username: the archive row's title, or null to add no row.
     */
    public static String archiveRow(String user) {
        try {
            if (user == null || !USER.matcher(user.trim()).matches()) return null;
            return view(user.trim()).requested ? SHOW_REDDIT : SHOW_ARCHIVE;
        } catch (Exception | LinkageError failed) {
            return null;
        }
    }

    /** Whether the archive row is highlighted, as Sync highlights a chosen item: the archive is on. */
    public static boolean archiveShown(String title) {
        return SHOW_REDDIT.equals(title);
    }

    /** Sync's restore icon for the archive row, or 0 for none. */
    public static int archiveIcon() {
        try {
            return platform.icon();
        } catch (Exception | LinkageError failed) {
            return 0;
        }
    }

    /**
     * Called when an item of the profile section sheet is chosen (ProfileSectionSelectionDialogBottomSheet
     * r0) with the profile's username and the item's title, before Sync opens that section. A section
     * comes back unchanged. The archive row turns the archive on or off for the user and returns the
     * section Sync last loaded for them, so Sync loads it again. Never throws.
     */
    public static synchronized String section(String user, String title) {
        boolean row = SHOW_ARCHIVE.equals(title) || SHOW_REDDIT.equals(title);
        if (!row) return title;
        try {
            if (user == null || !USER.matcher(user.trim()).matches()) return "Overview";
            View current = view(user.trim());
            boolean requested = SHOW_ARCHIVE.equals(title);
            active = new View(current.user, requested, current.section);
            if (current.requested && !requested) platform.toast(SHOWING_REDDIT);
            String name = current.section.name();
            return name.charAt(0) + name.substring(1).toLowerCase(Locale.ROOT);
        } catch (Exception | LinkageError failed) {
            return "Overview";
        }
    }

    /** The profile listing a Reddit URL asks for, or null for any other URL. */
    static Listing listing(String url) {
        if (url == null) return null;
        URI parsed;
        try {
            parsed = new URI(url);
        } catch (URISyntaxException invalid) {
            return null;
        }
        String scheme = parsed.getScheme(), host = parsed.getHost(), rawPath = parsed.getRawPath();
        if (scheme == null || !scheme.equalsIgnoreCase("https") || host == null || rawPath == null) return null;
        host = host.toLowerCase(Locale.ROOT);
        if (!host.equals("reddit.com") && !host.endsWith(".reddit.com")) return null;
        Matcher path = PROFILE.matcher(rawPath);
        if (!path.matches()) return null;
        String after = null;
        String query = parsed.getRawQuery();
        if (query != null) for (String pair : query.split("&")) {
            if (!pair.startsWith("after=")) continue;
            String value = pair.substring(6);
            if (value.isEmpty()) continue;
            if (after != null || !FULLNAME.matcher(value).matches()) return null;
            after = value;
        }
        return new Listing(path.group(1), Section.valueOf(path.group(2).toUpperCase(Locale.ROOT)), after);
    }

    /** Whether Reddit's answer is a listing with no children. */
    static boolean empty(byte[] body) {
        if (body == null) return false;
        try {
            JSONObject data = new JSONObject(new String(body, StandardCharsets.UTF_8)).optJSONObject("data");
            JSONArray children = data == null ? null : data.optJSONArray("children");
            return children != null && children.length() == 0;
        } catch (JSONException notListing) {
            return false;
        }
    }

    /** One archived item of the page. */
    private static final class Item {
        final String kind, fullname;
        final long created;
        final JSONObject data;
        Item(String kind, String id, long created, JSONObject data) {
            this.kind = kind;
            this.fullname = kind + "_" + id;
            this.created = created;
            this.data = data;
        }
    }

    /**
     * The archived page as Reddit listing JSON, or null when the archive has nothing for it (no
     * items, or a paging item it cannot date). Unreachable archives and bad answers throw.
     */
    private static byte[] page(Listing listing, View current, Object request) throws IOException {
        Long boundary = null;
        if (listing.after != null) {
            boundary = created(listing.after, current, request);
            if (boundary == null) return null;
        }
        Set<String> served = new HashSet<>();
        if (listing.after != null) {
            served.add(listing.after);
            Set<String> earlier = current.served.get(listing.after);
            if (earlier != null) served.addAll(earlier);
        }
        List<Item> items = new ArrayList<>();
        boolean more = false;
        if (obsolete(current, request)) return null;
        if (listing.section != Section.COMMENTS) more |= search(POSTS, "t3", listing, boundary, served, items, current, request);
        if (obsolete(current, request)) return null;
        if (listing.section != Section.SUBMITTED) more |= search(COMMENTS, "t1", listing, boundary, served, items, current, request);
        Collections.sort(items, (a, b) -> Long.compare(b.created, a.created));
        List<Item> page = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (Item item : items) {
            if (page.size() == PAGE) { more = true; break; }
            if (seen.add(item.fullname)) page.add(item);
        }
        if (page.isEmpty()) return null;
        Item last = page.get(page.size() - 1);
        Set<String> tied = new HashSet<>();
        if (boundary != null && last.created == boundary) tied.addAll(served);
        for (Item item : page) if (item.created == last.created) tied.add(item.fullname);
        current.served.put(last.fullname, tied);
        try {
            JSONArray children = new JSONArray();
            for (Item item : page) {
                children.put(new JSONObject().put("kind", item.kind).put("data", item.data));
                current.created.put(item.fullname, item.created);
            }
            JSONObject data = new JSONObject().put("after", more ? page.get(page.size() - 1).fullname : JSONObject.NULL)
                    .put("before", JSONObject.NULL).put("dist", page.size()).put("children", children);
            return new JSONObject().put("kind", "Listing").put("data", data).toString().getBytes(StandardCharsets.UTF_8);
        } catch (JSONException impossible) {
            throw new IOException(impossible);
        }
    }

    /**
     * Adds the author's archived items older than the previous page's last item; true when the archive
     * returned a full page. Items from the same second as that item are asked for too, and kept unless
     * an earlier page of this scroll served them.
     */
    private static boolean search(String path, String kind, Listing listing, Long boundary, Set<String> served, List<Item> items,
                                  View current, Object request)
            throws IOException {
        String user = listing.user;
        String url = "https://" + HOST + path + "?author=" + user + "&limit=" + PAGE + "&sort=desc"
                + (boundary == null ? "" : "&before=" + (boundary + 1));
        JSONArray data = data(fetch(url, path, current, request));
        for (int n = 0; n < data.length(); n++) {
            JSONObject item = data.optJSONObject(n);
            if (item == null) continue;
            Object id = item.opt("id"), author = item.opt("author");
            long created = item.optLong("created_utc", -1);
            if (!(id instanceof String) || !ID.matcher((String) id).matches() || created <= 0
                    || !(author instanceof String) || !user.equalsIgnoreCase((String) author)) continue;
            if (boundary != null) {
                String fullname = kind + "_" + id;
                if (created > boundary || created == boundary && served.contains(fullname)) continue;
            }
            if (kind.equals("t3") ? !(item.opt("title") instanceof String)
                    : !(item.opt("body") instanceof String) || !(item.opt("link_id") instanceof String)) continue;
            item.remove("_meta");
            items.add(new Item(kind, (String) id, created, item));
        }
        return data.length() >= PAGE;
    }

    /** created_utc of an item an earlier archived page ended with, or null when it is unknown. */
    private static Long created(String fullname, View current, Object request) throws IOException {
        Long known = current.created.get(fullname);
        if (known != null) return known;
        Matcher name = FULLNAME.matcher(fullname);
        if (!name.matches()) return null;
        String path = name.group(1).equals("t3") ? POST_IDS : COMMENT_IDS;
        JSONArray data = data(fetch("https://" + HOST + path + "?ids=" + name.group(2) + "&fields=id,created_utc", path, current, request));
        for (int n = 0; n < data.length(); n++) {
            JSONObject item = data.optJSONObject(n);
            long created = item == null ? -1 : item.optLong("created_utc", -1);
            if (item != null && name.group(2).equals(item.opt("id")) && created > 0) {
                current.created.put(fullname, created);
                return created;
            }
        }
        return null;
    }

    private static JSONArray data(String text) throws IOException {
        try {
            JSONArray data = new JSONObject(text).optJSONArray("data");
            if (data == null) throw new IOException("Archive answered without data");
            return data;
        } catch (JSONException malformed) {
            throw new IOException("Malformed archive answer");
        }
    }

    // Retry only the failed lookup. Keep all attempts within the original call budget.
    private static String fetch(String url, String path, View current, Object owner) throws IOException {
        Request request = new Request.Builder().url(url).get()
                .header("Accept", "application/json").header("User-Agent", "sync_for_reddit").build();
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(CALL_TIMEOUT_MS);
        long delay = 0;
        for (int attempt = 0; attempt < 3; attempt++) {
            if (obsolete(current, owner) || delay >= remainingMillis(deadline)) break;
            if (delay > 0) {
                try {
                    Thread.sleep(delay);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Interrupted archive retry", interrupted);
                }
            }
            long remaining = remainingMillis(deadline);
            if (remaining <= 0 || obsolete(current, owner) || Thread.currentThread().isInterrupted()) break;
            delay = 500L << attempt;
            OkHttpClient bounded = client().newBuilder().callTimeout(remaining, TimeUnit.MILLISECONDS).build();
            try (Response response = bounded.newCall(request).execute()) {
                HttpUrl seen = response.request().url();
                if (!seen.isHttps() || !HOST.equals(seen.host()) || !path.equals(seen.encodedPath()))
                    throw new IOException("Unexpected archive URL");
                int code = response.code();
                if (code == 408 || code == 429 || code == 500 || code == 502 || code == 503 || code == 504) {
                    String retryAfter = response.header("Retry-After");
                    if (retryAfter != null) {
                        // A date or a longer wait is outside this short interactive retry policy.
                        if (!retryAfter.matches("[0-9]{1,2}")) break;
                        delay = Math.max(delay, Long.parseLong(retryAfter) * 1000);
                    }
                    continue;
                }
                if (code != 200) throw new IOException("Archive answered HTTP " + code);
                ResponseBody body = response.body();
                if (body == null) throw new IOException("Empty archive answer");
                return read(body);
            } catch (java.net.SocketException | java.net.SocketTimeoutException | java.net.UnknownHostException
                    | java.io.EOFException transientFailure) {
                // A dropped connection or read timeout may recover while there is still time.
            }
        }
        throw new IOException("Archive lookup stopped");
    }

    private static long remainingMillis(long deadline) {
        return TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
    }

    private static String read(ResponseBody body) throws IOException {
        if (body.contentLength() > MAX_RESPONSE_BYTES) throw new IOException("Archive answer too large");
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        try (InputStream in = body.byteStream()) {
            for (int n; (n = in.read(buffer)) != -1; ) {
                if (out.size() + n > MAX_RESPONSE_BYTES) throw new IOException("Archive answer too large");
                out.write(buffer, 0, n);
            }
        }
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    /** A client of its own: none of Sync's interceptors, no cookie jar, no redirects. */
    private static OkHttpClient client() {
        OkHttpClient current = client;
        if (current == null) {
            synchronized (ArchivedProfile.class) {
                if (client == null) client = newClient();
                current = client;
            }
        }
        return current;
    }

    static OkHttpClient newClient() {
        return new OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
                .connectTimeout(CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                .readTimeout(READ_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                .writeTimeout(READ_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                .callTimeout(CALL_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                .build();
    }

    /** Test hook: forget remembered items and shown messages, and build the client again. */
    static void reset() {
        client = null;
        active = null;
        account = null;
    }

    static final class AndroidPlatform implements Platform {
        private android.os.Handler main;

        @Override public synchronized void toast(String message) {
            android.content.Context context = Utils.getContext();
            if (context == null) return;
            if (main == null) main = new android.os.Handler(android.os.Looper.getMainLooper());
            View owner = active;
            main.post(() -> {
                if (owner == active) android.widget.Toast.makeText(context, message, android.widget.Toast.LENGTH_LONG).show();
            });
        }

        @Override public int icon() {
            android.content.Context context = Utils.getContext();
            if (context == null) return 0;
            return context.getResources().getIdentifier("outline_restore_24", "drawable", context.getPackageName());
        }
    }
}
