package org.telegram.messenger.askan;

import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.ChatObject;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLRPC;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

public class AskanFilter {

    private static final String SERVER_URL = "https://teleglatt-api.askan.co.il";
    private static final String PREFS_NAME = "askan_filter";

    public static long lastPermissionsFetch = 0;

    private static volatile AskanFilter instance;

    private boolean showProfilePhotos = true;
    private boolean showStories = true;
    private int maxMegagroupSize = 250;
    private boolean contentFilterEnabled = false;
    // Filter levels (server: src/filterLevels.js). Effective value per option and
    // the request state per option ("ok" | "cooldown" | "admin_only", plus until).
    private final java.util.Map<String, String> filterOptions = new java.util.HashMap<>(AskanFilterLevels.BASIC);
    private final java.util.Map<String, String[]> filterLocks = new java.util.HashMap<>();
    private String filterLevel = "basic";
    // "ok" | "soft" | "hard" — null means no check received yet (fail-open)
    private volatile String updateCheckStatus = null;
    private volatile String updateCheckUrl = "";
    private volatile String updateCheckMinVersion = "";
    private final Set<String> globalAllow = new HashSet<>();
    private final Set<String> userAllow = new HashSet<>();
    private final Set<String> blockedWords = new HashSet<>();
    private final Set<String> blockedChats = new HashSet<>();
    // Persisted map: numericId → username, built opportunistically when TLRPC.Chat is available.
    // Used by isExplicitlyAllowedById in FCM cold-start to resolve username from numeric ID.
    private final HashMap<String, String> usernameById = new HashMap<>();
    // Persisted map: managed bot id → id of the bot that manages it (userFull.bot_manager_id,
    // set by Telegram, so it cannot be faked by naming a bot after a trusted one).
    private final HashMap<String, String> managerByBotId = new HashMap<>();
    // Bots whose full profile was already requested this session, to learn their manager.
    private final Set<Long> managerLookupRequested = new HashSet<>();

    // Device token — persisted across sessions. Issued via POST /api/auth/device.
    // Stored per-phone in SharedPreferences under tokenKey(phone); deviceToken is
    // just the in-memory copy for tokenPhone.
    private volatile String deviceToken = null;
    private volatile String tokenPhone = null;

    // Phone number the cached permission sets above belong to. The sets are a
    // single global cache, so on a device with two accounts they must be dropped
    // and refetched the moment the active account changes — otherwise account B
    // runs on account A's grants until the 5-minute throttle expires, which would
    // open a personally-approved channel to the wrong number.
    private volatile String cachedPhone = null;

    private AskanFilter() {}

    public static AskanFilter getInstance() {
        if (instance == null) {
            synchronized (AskanFilter.class) {
                if (instance == null) {
                    instance = new AskanFilter();
                }
            }
        }
        return instance;
    }

    // ─── HTTP result container (avoids shared mutable fields) ─────────────────

    private static class HttpResult {
        final int code;
        final String body;
        HttpResult(int code, String body) { this.code = code; this.body = body != null ? body : ""; }
    }

    // ─── Token management ─────────────────────────────────────────────────────

    /**
     * SharedPreferences key holding the device token for one phone number.
     * Tokens are per-phone: the server issues them per user, so a device with two
     * accounts must not reuse one account's token for the other (the server-side
     * phone cross-check in deviceAuth rejects that with 401).
     */
    private static String tokenKey(String phone) {
        return "device_token_" + (phone != null ? phone : "");
    }

    /** Returns the token for {@code phone} without issuing one. Never blocks. */
    private String peekToken(String phone) {
        if (phone == null) return null;
        if (phone.equals(tokenPhone) && deviceToken != null) return deviceToken;
        try {
            String stored = ApplicationLoader.applicationContext
                    .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .getString(tokenKey(phone), null);
            if (stored != null) {
                deviceToken = stored;
                tokenPhone = phone;
            }
            return stored;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Returns the stored token for this phone if present, or issues a new one via
     * POST /api/auth/device. Blocks — call only from background threads.
     */
    private String acquireToken(String phone, long telegramId) {
        String existing = peekToken(phone);
        if (existing != null) return existing;
        return issueNewToken(phone, telegramId);
    }

    /** Clears this phone's cached token (call on 401 to force re-issuance). */
    private void clearToken(String phone) {
        if (phone != null && phone.equals(tokenPhone)) {
            deviceToken = null;
            tokenPhone = null;
        }
        try {
            ApplicationLoader.applicationContext
                    .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .edit().remove(tokenKey(phone)).apply();
        } catch (Exception ignored) {}
    }

    /**
     * Issues a new device token via POST /api/auth/device.
     * Blocks — call only from background threads.
     */
    private String issueNewToken(String phone, long telegramId) {
        try {
            JSONObject body = new JSONObject();
            body.put("phone", phone);
            body.put("telegram_id", telegramId);
            HttpResult result = postJson(SERVER_URL + "/api/auth/device", body, null);

            if (result.code == 401 && result.body != null && result.body.contains("telegram_id_mismatch")) {
                setIdentityMismatch(phone, true);
            }
            if (result.code != 200) {
                FileLog.e("AskanFilter: issueNewToken returned " + result.code);
                return null;
            }
            String tok = new JSONObject(result.body).optString("device_token", null);
            if (tok == null || tok.isEmpty()) {
                FileLog.e("AskanFilter: issueNewToken — empty token in response");
                return null;
            }
            deviceToken = tok;
            tokenPhone = phone;
            ApplicationLoader.applicationContext
                    .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .edit().putString(tokenKey(phone), tok).apply();
            setIdentityMismatch(phone, false);
            Log.d("AskanFilter", "device_token acquired");
            return tok;
        } catch (Exception e) {
            FileLog.e("AskanFilter: issueNewToken failed", e);
            return null;
        }
    }

    // ─── Telegram account changed on the same number ──────────────────────────
    //
    // The server locks each phone to the Telegram account that first registered it.
    // A customer who opens a NEW Telegram account on the same number is then refused
    // a token (it looks like a hijack), and used to be silently stuck: no requests,
    // no permission updates. The server now says so ("telegram_id_mismatch") and the
    // user can prove ownership: the app sends their own contact to the official bot;
    // Telegram itself vouches that the number belongs to the sending account.

    private static final String VERIFY_BOT = "TeleGlatt_bot";
    private static final String KEY_ID_MISMATCH = "id_mismatch_";

    private void setIdentityMismatch(String phone, boolean mismatch) {
        try {
            SharedPreferences.Editor e = ApplicationLoader.applicationContext
                    .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit();
            if (mismatch) e.putBoolean(KEY_ID_MISMATCH + phone, true);
            else e.remove(KEY_ID_MISMATCH + phone);
            e.apply();
        } catch (Exception ignored) {}
    }

    /** True when the server refused this phone because its Telegram account changed. */
    public boolean hasIdentityMismatch(String phone) {
        if (phone == null) return false;
        try {
            return ApplicationLoader.applicationContext
                    .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .getBoolean(KEY_ID_MISMATCH + phone, false);
        } catch (Exception e) {
            return false;
        }
    }

    /** Sends the user's own contact to the official bot, then reconnects. */
    public void verifyIdentity(int account, ResultCallback callback) {
        TLRPC.User me = UserConfig.getInstance(account).getCurrentUser();
        if (me == null || me.phone == null || me.phone.isEmpty()) {
            if (callback != null) callback.onResult(false);
            return;
        }
        final String phone = me.phone;
        final long myId = me.id;
        Runnable fail = () -> AndroidUtilities.runOnUIThread(() -> { if (callback != null) callback.onResult(false); });

        TLRPC.TL_contacts_resolveUsername resolve = new TLRPC.TL_contacts_resolveUsername();
        resolve.username = VERIFY_BOT;
        ConnectionsManager.getInstance(account).sendRequest(resolve, (res, err) -> {
            if (!(res instanceof TLRPC.TL_contacts_resolvedPeer)) { fail.run(); return; }
            TLRPC.TL_contacts_resolvedPeer resolved = (TLRPC.TL_contacts_resolvedPeer) res;
            TLRPC.User botUser = null;
            for (TLRPC.User u : resolved.users) {
                if (u != null && u.bot && u.username != null && u.username.equalsIgnoreCase(VERIFY_BOT)) {
                    botUser = u;
                    break;
                }
            }
            if (botUser == null) { fail.run(); return; }

            TLRPC.TL_inputPeerUser peer = new TLRPC.TL_inputPeerUser();
            peer.user_id = botUser.id;
            peer.access_hash = botUser.access_hash;
            TLRPC.TL_inputMediaContact contact = new TLRPC.TL_inputMediaContact();
            contact.phone_number = phone;
            contact.first_name = me.first_name != null ? me.first_name : "";
            contact.last_name = me.last_name != null ? me.last_name : "";
            contact.vcard = "";
            TLRPC.TL_messages_sendMedia send = new TLRPC.TL_messages_sendMedia();
            send.peer = peer;
            send.media = contact;
            send.message = "";
            send.random_id = org.telegram.messenger.Utilities.random.nextLong();
            ConnectionsManager.getInstance(account).sendRequest(send, (res2, err2) -> {
                if (err2 != null) { fail.run(); return; }
                // Give the bot a moment to update the server, then ask for a token again.
                AndroidUtilities.runOnUIThread(() -> resetConnection(phone, myId, callback), 3000);
            });
        });
    }

    /**
     * Finds telegram_id for a phone across all active UserConfig accounts.
     * Used for token re-issuance in methods that don't receive telegramId explicitly.
     */
    private long getCachedTelegramId(String phone) {
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            if (UserConfig.getInstance(a).isClientActivated()) {
                TLRPC.User user = UserConfig.getInstance(a).getCurrentUser();
                if (user != null && phone != null && phone.equals(user.phone)) {
                    return user.id;
                }
            }
        }
        return -1;
    }

    // ─── HTTP helpers ─────────────────────────────────────────────────────────

    /** POSTs JSON; token may be null for public endpoints. */
    private HttpResult postJson(String urlStr, JSONObject body, String token) {
        try {
            URL url = new URL(urlStr);
            HttpURLConnection conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("POST");
            conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
            if (token != null) conn.setRequestProperty("X-Device-Token", token);
            conn.setConnectTimeout(8000);
            conn.setReadTimeout(8000);
            conn.setDoOutput(true);
            conn.getOutputStream().write(body.toString().getBytes("UTF-8"));

            int code = conn.getResponseCode();
            java.io.InputStream stream = (code >= 200 && code < 300)
                    ? conn.getInputStream() : conn.getErrorStream();
            String responseBody = "";
            if (stream != null) {
                BufferedReader reader = new BufferedReader(new InputStreamReader(stream));
                StringBuilder sb = new StringBuilder();
                String line;
                while ((line = reader.readLine()) != null) sb.append(line);
                reader.close();
                responseBody = sb.toString();
            }
            return new HttpResult(code, responseBody);
        } catch (Exception e) {
            FileLog.e("AskanFilter: postJson failed to " + urlStr, e);
            return new HttpResult(-1, "");
        }
    }

    /** GETs a URL with the device token. */
    private HttpResult getWithToken(String urlStr, String token) {
        try {
            URL url = new URL(urlStr);
            HttpURLConnection conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("GET");
            if (token != null) conn.setRequestProperty("X-Device-Token", token);
            conn.setConnectTimeout(8000);
            conn.setReadTimeout(8000);

            int code = conn.getResponseCode();
            if (code != 200) return new HttpResult(code, "");

            BufferedReader reader = new BufferedReader(new InputStreamReader(conn.getInputStream()));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null) sb.append(line);
            reader.close();
            return new HttpResult(code, sb.toString());
        } catch (Exception e) {
            FileLog.e("AskanFilter: getWithToken failed: " + urlStr, e);
            return new HttpResult(-1, "");
        }
    }

    // ─── Fetch from server ────────────────────────────────────────────────────

    /** True when the cached permission sets were fetched for {@code phone}. */
    public boolean isCacheForPhone(String phone) {
        return phone != null && phone.equals(cachedPhone);
    }

    /**
     * Drops grants belonging to a different account. Called when the active phone
     * differs from the one the cache was built for: the allow lists are cleared
     * immediately (fail closed — nothing extra stays reachable during the refetch)
     * while the block lists are kept, so neither direction of an account switch
     * leaks access. Fresh lists land a moment later via parseAndSave.
     */
    private void dropForeignGrants() {
        synchronized (this) {
            globalAllow.clear();
            userAllow.clear();
        }
    }

    public void fetchPermissions(String phone, long telegramId) {
        new Thread(() -> {
            try {
                if (phone != null && !phone.equals(cachedPhone)) {
                    dropForeignGrants();
                }
                // Step 1: GET /api/permissions — send the cached device token when
                // available. Also report the user's own Telegram username + display
                // name, resolved from the account matching telegramId.
                String tgUser = "", tgName = "";
                try {
                    for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
                        if (UserConfig.getInstance(a).isClientActivated()) {
                            TLRPC.User u = UserConfig.getInstance(a).getCurrentUser();
                            if (u != null && u.id == telegramId) {
                                if (u.username != null) tgUser = u.username;
                                String fn = u.first_name != null ? u.first_name : "";
                                String ln = u.last_name != null ? u.last_name : "";
                                tgName = (fn + " " + ln).trim();
                                break;
                            }
                        }
                    }
                } catch (Exception ignore) {}
                String idExtra = "";
                if (!tgUser.isEmpty()) idExtra += "&username=" + java.net.URLEncoder.encode(tgUser, "UTF-8");
                if (!tgName.isEmpty())  idExtra += "&name=" + java.net.URLEncoder.encode(tgName, "UTF-8");
                // Device token (2.4.3): the server is moving to require it on this call
                // (it used to answer anyone who knew the phone number). Send it from the
                // very first sync: when none is cached, try to get one first — a brand-new
                // user has no server row yet (404 from /auth/device), so the first call
                // goes without one and the token is issued after it, as before.
                String cachedToken = peekToken(phone);
                if (cachedToken == null) cachedToken = issueNewToken(phone, telegramId);
                HttpURLConnection conn = null;
                int status = -1;
                for (int attempt = 0; attempt < 2; attempt++) {
                URL url = new URL(SERVER_URL + "/api/permissions/" + phone + "?telegram_id=" + telegramId + idExtra);
                conn = (HttpURLConnection) url.openConnection();
                conn.setRequestMethod("GET");
                conn.setConnectTimeout(8000);
                conn.setReadTimeout(8000);
                // Send the cached device token if present so the server can validate identity.
                if (cachedToken != null) {
                    conn.setRequestProperty("X-Device-Token", cachedToken);
                }
                // Send app version so server can enforce min_version
                try {
                    android.content.pm.PackageInfo pi = ApplicationLoader.applicationContext
                            .getPackageManager()
                            .getPackageInfo(ApplicationLoader.applicationContext.getPackageName(), 0);
                    conn.setRequestProperty("X-App-Version-Code", String.valueOf(pi.versionCode));
                    conn.setRequestProperty("X-App-Version-Name", pi.versionName != null ? pi.versionName : "");
                } catch (Exception ignored) {}
                // Lets the server spare devices a newer version cannot install on
                // (a forced update to a version with a higher minSdk would lock them out).
                conn.setRequestProperty("X-Android-SDK", String.valueOf(Build.VERSION.SDK_INT));
                // Play-installed or file-installed: tells us who still needs the direct APK.
                try {
                    String installer = ApplicationLoader.applicationContext.getPackageManager()
                            .getInstallerPackageName(ApplicationLoader.applicationContext.getPackageName());
                    conn.setRequestProperty("X-Installer", installer != null ? installer : "none");
                } catch (Exception ignored) {}

                status = conn.getResponseCode();
                // 401 = the server requires a valid device token and ours is missing or
                // not recognised: drop it, get a fresh one and try once more. The cached
                // lists are kept untouched meanwhile (we return below without parsing).
                if (status == 401 && attempt == 0) {
                    FileLog.e("AskanFilter: permissions 401 — re-issuing device token");
                    conn.disconnect();
                    clearToken(phone);
                    cachedToken = issueNewToken(phone, telegramId);
                    if (cachedToken == null) break;
                    continue;
                }
                break;
                }
                if (status != 200) {
                    FileLog.e("AskanFilter: permissions returned " + status);
                    return;
                }
                BufferedReader reader = new BufferedReader(new InputStreamReader(conn.getInputStream()));
                StringBuilder sb = new StringBuilder();
                String line;
                while ((line = reader.readLine()) != null) sb.append(line);
                reader.close();
                String permissionsJson = sb.toString();
                parseAndSave(permissionsJson, phone);
                // The server reports whether it recognised our token. While it still
                // serves the lists without one, use that to heal a lost/foreign token now,
                // so the device already holds a valid one when the requirement is switched on.
                try {
                    String ts = new JSONObject(permissionsJson).optString("token_status", "");
                    if ("missing".equals(ts) || "invalid".equals(ts)) {
                        FileLog.e("AskanFilter: server token_status=" + ts + " — re-issuing device token");
                        if ("invalid".equals(ts)) clearToken(phone);
                        issueNewToken(phone, telegramId);
                    }
                } catch (Exception ignored) {}
                // Arm the onResume throttle ONLY now that a fetch has actually succeeded
                // and the cache holds fresh lists. Arming it before the request (as the
                // caller used to) let a failed/empty fetch suppress retries for 5 minutes,
                // stranding users on stale permissions until a manual force-close.
                lastPermissionsFetch = System.currentTimeMillis();

                // Step 2: Ensure device token before authenticated calls
                String tok = acquireToken(phone, telegramId);
                if (tok == null) {
                    FileLog.e("AskanFilter: token unavailable — skipping authenticated piggyback calls");
                    return;
                }

                // Step 3: Authenticated calls (only after token confirmed)
                flushQueue(phone, telegramId, tok);
                checkRequestStatusChanges(phone, telegramId);
                reportVpnApps(phone, telegramId);
                AskanAdsManager.getInstance().fetchNow();

            } catch (Exception e) {
                FileLog.e("AskanFilter: fetchPermissions failed", e);
                try {
                    com.google.firebase.crashlytics.FirebaseCrashlytics.getInstance().recordException(e);
                } catch (Exception ignored) {}
            }
        }).start();
    }

    // ─── Send access request ─────────────────────────────────────────────────

    public interface AccessRequestCallback {
        /**
         * @param status  server status, or "queued" (saved locally, will retry),
         *                "rate_limited" (HTTP 429) or "error"
         * @param message the server's own explanation, when it sent one ("" otherwise)
         */
        void onResult(String status, String message);
    }

    public void sendAccessRequest(String phone, String chatUsername,
                                   String chatName, String note,
                                   Runnable onSuccess, Runnable onRejected) {
        sendAccessRequest(phone, chatUsername, chatName, note, (status, message) -> {
            if ("pending".equals(status) || "already_pending".equals(status) || "queued".equals(status)) {
                if (onSuccess != null) onSuccess.run();
            } else {
                if (onRejected != null) onRejected.run();
            }
        });
    }

    public void sendAccessRequest(String phone, String chatUsername,
                                   String chatName, String note,
                                   AccessRequestCallback callback) {
        new Thread(() -> {
            try {
                long telegramId = getCachedTelegramId(phone);
                // POST /api/requests is token-optional server-side (the user is looked
                // up by phone). Do NOT hard-fail if a token can't be acquired — e.g.
                // when the device_token isn't loaded yet or telegram_id resolves to -1
                // transiently, acquireToken would 401 and strand the user with an
                // immediate "error" even though the request would otherwise succeed.
                // Send with whatever token we have (may be null); the server accepts it.
                String token = acquireToken(phone, telegramId);
                if (token == null) {
                    FileLog.e("AskanFilter: sendAccessRequest — no token, sending unauthenticated");
                }

                JSONObject body = new JSONObject();
                body.put("phone", phone);
                body.put("chat_username", chatUsername);
                body.put("chat_name", chatName != null ? chatName : "");
                body.put("note", note != null ? note : "");

                HttpResult r = postJson(SERVER_URL + "/api/requests", body, token);
                if (r.code == 401) {
                    clearToken(phone);
                    token = issueNewToken(phone, telegramId);
                    r = (token != null)
                            ? postJson(SERVER_URL + "/api/requests", body, token)
                            : new HttpResult(401, "");
                }

                if (isTransient(r)) {
                    // No network or the server is down: keep the request and send it
                    // on the next successful permissions sync instead of losing it.
                    enqueue(phone, "/api/requests", body, "access:" + chatUsername,
                            "access", chatUsername, chatName, null);
                    AndroidUtilities.runOnUIThread(() -> { if (callback != null) callback.onResult("queued", ""); });
                    return;
                }

                final HttpResult result = r;
                AndroidUtilities.runOnUIThread(() -> {
                    try {
                        if (result.code == 429) {
                            if (callback != null) callback.onResult("rate_limited", "");
                        } else if (result.code >= 200 && result.code < 300) {
                            JSONObject json = new JSONObject(result.body);
                            if (callback != null) callback.onResult(json.optString("status", "error"), json.optString("message", ""));
                        } else {
                            if (callback != null) callback.onResult("error", "");
                        }
                    } catch (Exception e) {
                        if (callback != null) callback.onResult("error", "");
                    }
                });
            } catch (Exception e) {
                FileLog.e("AskanFilter: sendAccessRequest failed", e);
                AndroidUtilities.runOnUIThread(() -> { if (callback != null) callback.onResult("error", ""); });
            }
        }).start();
    }

    // ─── Offline request queue ────────────────────────────────────────────────
    // A request that fails for lack of network (or a server outage) is kept here
    // and re-sent on the next successful permissions sync, instead of the user
    // getting an error and the request being lost. Only transient failures are
    // queued: a real answer from the server (rejected, rate-limited, bad input)
    // is shown to the user as before.

    private static final String PREFS_REQ_QUEUE = "askan_request_queue";
    private static final int QUEUE_MAX = 50;
    private static final long QUEUE_TTL_MS = 7L * 24 * 60 * 60 * 1000;
    private static final Object QUEUE_LOCK = new Object();

    private static boolean isTransient(HttpResult r) {
        return r.code == -1 || r.code == 408 || r.code >= 500;
    }

    private static SharedPreferences queuePrefs() {
        return ApplicationLoader.applicationContext.getSharedPreferences(PREFS_REQ_QUEUE, Context.MODE_PRIVATE);
    }

    private static JSONArray readQueue() {
        try {
            return new JSONArray(queuePrefs().getString("items", "[]"));
        } catch (Exception e) {
            return new JSONArray();
        }
    }

    private static void writeQueue(JSONArray items) {
        queuePrefs().edit().putString("items", items.toString()).apply();
    }

    private void enqueue(String phone, String path, JSONObject body, String key,
                         String kind, String chatUsername, String chatName, String privacyTarget) {
        synchronized (QUEUE_LOCK) {
            try {
                long now = System.currentTimeMillis();
                JSONArray old = readQueue();
                JSONArray kept = new JSONArray();
                for (int i = 0; i < old.length(); i++) {
                    JSONObject it = old.getJSONObject(i);
                    boolean same = phone.equals(it.optString("phone")) && key.equals(it.optString("key"));
                    boolean expired = now - it.optLong("ts") > QUEUE_TTL_MS;
                    if (!same && !expired) kept.put(it);
                }
                JSONObject item = new JSONObject();
                item.put("phone", phone);
                item.put("path", path);
                item.put("body", body.toString());
                item.put("key", key);
                item.put("kind", kind);
                if (chatUsername != null) item.put("chat_username", chatUsername);
                if (chatName != null) item.put("chat_name", chatName);
                if (privacyTarget != null) item.put("privacy_target", privacyTarget);
                item.put("ts", now);
                kept.put(item);
                while (kept.length() > QUEUE_MAX) kept.remove(0);
                writeQueue(kept);
            } catch (Exception e) {
                FileLog.e("AskanFilter: enqueue failed", e);
            }
        }
    }

    /** Requests for {@code phone} still waiting to be sent, oldest first. */
    public List<JSONObject> getQueuedRequests(String phone) {
        List<JSONObject> out = new ArrayList<>();
        if (phone == null) return out;
        synchronized (QUEUE_LOCK) {
            JSONArray items = readQueue();
            long now = System.currentTimeMillis();
            for (int i = 0; i < items.length(); i++) {
                JSONObject it = items.optJSONObject(i);
                if (it != null && phone.equals(it.optString("phone")) && now - it.optLong("ts") <= QUEUE_TTL_MS) {
                    out.add(it);
                }
            }
        }
        return out;
    }

    /**
     * Sends whatever is queued for {@code phone}. Blocks — background threads only.
     * Stops at the first transient failure (the server is still unreachable) and
     * keeps the rest; any other answer, success or refusal, removes the item.
     */
    private void flushQueue(String phone, long telegramId, String token) {
        List<JSONObject> pending = getQueuedRequests(phone);
        if (pending.isEmpty()) return;
        List<String> done = new ArrayList<>();
        for (JSONObject it : pending) {
            try {
                JSONObject body = new JSONObject(it.optString("body", "{}"));
                String url = SERVER_URL + it.optString("path");
                HttpResult r = postJson(url, body, token);
                if (r.code == 401) {
                    clearToken(phone);
                    token = issueNewToken(phone, telegramId);
                    if (token == null) break;
                    r = postJson(url, body, token);
                }
                if (isTransient(r)) break;
                done.add(it.optString("key"));
            } catch (Exception e) {
                FileLog.e("AskanFilter: flushQueue item failed", e);
                done.add(it.optString("key"));
            }
        }
        if (done.isEmpty()) return;
        synchronized (QUEUE_LOCK) {
            try {
                JSONArray old = readQueue();
                JSONArray kept = new JSONArray();
                for (int i = 0; i < old.length(); i++) {
                    JSONObject it = old.getJSONObject(i);
                    if (!(phone.equals(it.optString("phone")) && done.contains(it.optString("key")))) kept.put(it);
                }
                writeQueue(kept);
            } catch (Exception e) {
                FileLog.e("AskanFilter: flushQueue cleanup failed", e);
            }
        }
        final int sent = done.size();
        AndroidUtilities.runOnUIThread(() -> toast(sent == 1
                ? "בקשה שנשמרה במכשיר נשלחה עכשיו לשרת"
                : sent + " בקשות שנשמרו במכשיר נשלחו עכשיו לשרת"));
    }

    private static void toast(String text) {
        try {
            android.widget.Toast.makeText(ApplicationLoader.applicationContext, text, android.widget.Toast.LENGTH_LONG).show();
        } catch (Exception ignored) {}
    }

    // ─────────────────────────────────────────────────────────────────────────

    // ─── Support tools ────────────────────────────────────────────────────────

    /**
     * One plain-text block describing this device's connection to our server, for
     * the user to copy or share with support. Holds identifiers and counts only —
     * never chat contents or list entries.
     */
    public String buildStatusReport(int account) {
        StringBuilder sb = new StringBuilder();
        sb.append("TeleGlatt — דוח מצב\n");
        sb.append("נוצר: ").append(new java.text.SimpleDateFormat("dd.MM.yyyy HH:mm", java.util.Locale.US)
                .format(new java.util.Date())).append('\n');
        try {
            android.content.pm.PackageInfo pi = ApplicationLoader.applicationContext.getPackageManager()
                    .getPackageInfo(ApplicationLoader.applicationContext.getPackageName(), 0);
            sb.append("גרסה: ").append(pi.versionName).append(" (").append(pi.versionCode).append(")\n");
        } catch (Exception ignored) {}
        sb.append("אנדרואיד: ").append(Build.VERSION.RELEASE).append(" (SDK ").append(Build.VERSION.SDK_INT)
                .append(") · ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL).append('\n');

        TLRPC.User me = UserConfig.getInstance(account).getCurrentUser();
        String phone = me != null ? me.phone : null;
        sb.append("חשבון: ").append(phone != null ? "+" + phone : "—")
                .append(" · Telegram ID ").append(me != null ? me.id : 0).append('\n');
        int accounts = 0;
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            if (UserConfig.getInstance(a).isClientActivated()) accounts++;
        }
        sb.append("חשבונות במכשיר: ").append(accounts).append('\n');

        sb.append("אסימון מכשיר: ").append(peekToken(phone) != null ? "קיים" : "חסר").append('\n');
        sb.append("ההרשאות השמורות שייכות לחשבון הזה: ").append(isCacheForPhone(phone) ? "כן" : "לא").append('\n');
        if (lastPermissionsFetch > 0) {
            long mins = (System.currentTimeMillis() - lastPermissionsFetch) / 60000;
            sb.append("סנכרון הרשאות אחרון: לפני ").append(mins).append(" דקות\n");
        } else {
            sb.append("סנכרון הרשאות אחרון: לא הצליח מאז שהאפליקציה נפתחה\n");
        }
        synchronized (this) {
            int patterns = 0;
            for (String e : globalAllow) if (e.indexOf('*') >= 0) patterns++;
            sb.append("רשימות: גלובלית ").append(globalAllow.size())
                    .append(" (מתוכן תבניות ").append(patterns).append(")")
                    .append(" · אישית ").append(userAllow.size())
                    .append(" · חסומים ").append(blockedChats.size())
                    .append(" · מילים ").append(blockedWords.size()).append('\n');
            sb.append("תמונות פרופיל: ").append(showProfilePhotos ? "מוצגות" : "מוסתרות")
                    .append(" · סטוריז: ").append(showStories ? "מוצגים" : "מוסתרים").append('\n');
        }
        sb.append("בקשות שממתינות לשליחה: ").append(getQueuedRequests(phone).size()).append('\n');
        sb.append("בדיקת גרסה: ").append(updateCheckStatus != null ? updateCheckStatus : "לא התקבלה").append('\n');
        if (hasIdentityMismatch(phone)) {
            sb.append("חשבון טלגרם: השתנה ולא אומת (השרת דוחה את החיבור)").append('\n');
        }

        Context ctx = ApplicationLoader.applicationContext;
        try {
            boolean notif = androidx.core.app.NotificationManagerCompat.from(ctx).areNotificationsEnabled();
            sb.append("התראות: ").append(notif ? "מורשות" : "חסומות").append('\n');
        } catch (Exception ignored) {}
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            try {
                android.os.PowerManager pm = (android.os.PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
                sb.append("חיסכון בסוללה: ").append(pm != null && pm.isIgnoringBatteryOptimizations(ctx.getPackageName())
                        ? "פטור" : "לא פטור (הודעות ברקע עלולות להתעכב)").append('\n');
            } catch (Exception ignored) {}
        }
        try {
            boolean keepAlive = org.telegram.messenger.MessagesController.getMainSettings(account)
                    .getBoolean("askanKeepAlive", true);
            sb.append("חיבור ברקע: ").append(keepAlive ? "מותר" : "כבוי");
            if (keepAlive && ApplicationLoader.isFcmDeliveryWorking()) sb.append(" (לא נדרש, Firebase עובד)");
            sb.append("\n");
        } catch (Exception ignored) {}
        try {
            boolean hasToken = !android.text.TextUtils.isEmpty(org.telegram.messenger.SharedConfig.pushString);
            boolean registered = UserConfig.getInstance(account).registeredForPush;
            long last = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getLong("last_fcm_push", 0);
            sb.append("Firebase: אסימון ").append(hasToken ? "קיים" : "חסר")
                    .append(" · רשום בטלגרם: ").append(registered ? "כן" : "לא").append("\n");
            sb.append("התראה אחרונה דרך Firebase: ");
            if (last == 0) sb.append("עוד לא התקבלה");
            else sb.append("לפני ").append((System.currentTimeMillis() - last) / 60000).append(" דקות");
            sb.append("\n");
        } catch (Exception ignored) {}
        String canopy = detectCanopyDistributor();
        if (canopy != null) sb.append("סינון נוסף במכשיר: ").append(canopy).append('\n');
        return sb.toString().trim();
    }

    public interface ResultCallback {
        void onResult(boolean ok);
    }

    /**
     * Drops this phone's device token, issues a fresh one and resyncs permissions.
     * The cure for a stale or foreign token (401s, someone else's request list)
     * without the user having to reinstall. Telegram itself is not touched.
     */
    public void resetConnection(String phone, long telegramId, ResultCallback callback) {
        new Thread(() -> {
            clearToken(phone);
            String tok = issueNewToken(phone, telegramId);
            if (tok != null) {
                lastPermissionsFetch = 0;
                fetchPermissions(phone, telegramId);
            }
            AndroidUtilities.runOnUIThread(() -> { if (callback != null) callback.onResult(tok != null); });
        }).start();
    }

    // ─────────────────────────────────────────────────────────────────────────

    private void parseAndSave(String json, String phone) {
        try {
            JSONObject root = new JSONObject(json);

            boolean photosFlag = root.optBoolean("show_profile_photos", true);
            boolean storiesFlag = root.optBoolean("show_stories", true);
            int megagroupSize = root.optInt("max_megagroup_size", 250);
            boolean filterEnabled = root.optBoolean("content_filter_enabled", false);
            JSONObject filterObj = root.optJSONObject("filter");
            String filterJson = filterObj != null ? filterObj.toString() : "";

            Set<String> newGlobal = new HashSet<>();
            JSONArray allowedArr = root.optJSONArray("allowed_chats");
            if (allowedArr != null) {
                for (int i = 0; i < allowedArr.length(); i++) {
                    String chatId = allowedArr.getJSONObject(i).optString("chat_id", "");
                    if (!chatId.isEmpty()) newGlobal.add(norm(chatId));
                }
            }

            Set<String> newUser = new HashSet<>();

            Set<String> newBlocked = new HashSet<>();
            JSONArray wordsArr = root.optJSONArray("blocked_words");
            if (wordsArr != null) {
                for (int i = 0; i < wordsArr.length(); i++) {
                    newBlocked.add(wordsArr.getString(i).toLowerCase());
                }
            }

            Set<String> newBlockedChats = new HashSet<>();
            JSONArray blockedArr = root.optJSONArray("blocked_chats");
            if (blockedArr != null) {
                for (int i = 0; i < blockedArr.length(); i++) {
                    String chatId = blockedArr.optString(i, "");
                    if (!chatId.isEmpty()) newBlockedChats.add(norm(chatId));
                }
            }

            // ── version_check (fail-open: absent field = no enforcement) ─────────
            String newUpdateStatus = null;
            String newUpdateUrl = "";
            String newUpdateMinVersion = "";
            JSONObject vc = root.optJSONObject("version_check");
            if (vc != null) {
                newUpdateStatus     = vc.optString("status", "ok");
                newUpdateUrl        = vc.optString("update_url", "");
                newUpdateMinVersion = vc.optString("min_version", "");
            }

            synchronized (this) {
                showProfilePhotos = photosFlag;
                showStories = storiesFlag;
                maxMegagroupSize = megagroupSize;
                contentFilterEnabled = filterEnabled;
                applyFilterJson(filterJson);
                globalAllow.clear(); globalAllow.addAll(newGlobal);
                userAllow.clear();   userAllow.addAll(newUser);
                blockedWords.clear(); blockedWords.addAll(newBlocked);
                blockedChats.clear(); blockedChats.addAll(newBlockedChats);
                updateCheckStatus     = newUpdateStatus;
                updateCheckUrl        = newUpdateUrl;
                updateCheckMinVersion = newUpdateMinVersion;
                cachedPhone = phone;
            }

            ApplicationLoader.applicationContext
                    .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .putBoolean("show_profile_photos", photosFlag)
                    .putBoolean("show_stories", storiesFlag)
                    .putInt("max_megagroup_size", megagroupSize)
                    .putBoolean("content_filter_enabled", filterEnabled)
                    .putString("filter_json", filterJson)
                    .putStringSet("global_allow", newGlobal)
                    .putStringSet("user_allow", newUser)
                    .putStringSet("blocked_words", newBlocked)
                    .putStringSet("blocked_chats", newBlockedChats)
                    .putString("update_status",      newUpdateStatus != null ? newUpdateStatus : "")
                    .putString("update_url",          newUpdateUrl)
                    .putString("update_min_version",  newUpdateMinVersion)
                    .putString("cached_phone", phone != null ? phone : "")
                    .apply();

            FileLog.d("AskanFilter: permissions loaded — global=" + newGlobal.size()
                    + " words=" + newBlocked.size());

            AndroidUtilities.runOnUIThread(() -> {
                for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
                    if (UserConfig.getInstance(a).isClientActivated()) {
                        NotificationCenter.getInstance(a)
                                .postNotificationName(NotificationCenter.dialogsNeedReload);
                    }
                }
            });

        } catch (Exception e) {
            FileLog.e("AskanFilter: parseAndSave failed", e);
        }
    }

    // ─── Load from cache ──────────────────────────────────────────────────────

    public void loadFromCache() {
        try {
            SharedPreferences prefs = ApplicationLoader.applicationContext
                    .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);

            synchronized (this) {
                showProfilePhotos = prefs.getBoolean("show_profile_photos", true);
                showStories = prefs.getBoolean("show_stories", true);
                maxMegagroupSize = prefs.getInt("max_megagroup_size", 250);
                contentFilterEnabled = prefs.getBoolean("content_filter_enabled", false);
                applyFilterJson(prefs.getString("filter_json", ""));

                // Normalize on load so case-insensitive matching holds even for
                // pre-fix cached data (before the first fresh fetchPermissions).
                Set<String> g = prefs.getStringSet("global_allow", null);
                globalAllow.clear(); if (g != null) for (String e : g) globalAllow.add(norm(e));

                Set<String> u = prefs.getStringSet("user_allow", null);
                userAllow.clear(); if (u != null) for (String e : u) userAllow.add(norm(e));

                Set<String> w = prefs.getStringSet("blocked_words", null);
                blockedWords.clear(); if (w != null) blockedWords.addAll(w);

                Set<String> bc = prefs.getStringSet("blocked_chats", null);
                blockedChats.clear(); if (bc != null) for (String e : bc) blockedChats.add(norm(e));

                Set<String> mgrSet = prefs.getStringSet("bot_manager_map", null);
                managerByBotId.clear();
                if (mgrSet != null) {
                    for (String entry : mgrSet) {
                        int sep = entry.indexOf('|');
                        if (sep > 0) managerByBotId.put(entry.substring(0, sep), entry.substring(sep + 1));
                    }
                }

                Set<String> idMapSet = prefs.getStringSet("id_username_map", null);
                usernameById.clear();
                if (idMapSet != null) {
                    for (String entry : idMapSet) {
                        int sep = entry.indexOf('|');
                        if (sep > 0) usernameById.put(entry.substring(0, sep), norm(entry.substring(sep + 1)));
                    }
                }
            }

            // Restore the phone the cached lists belong to, then that phone's token —
            // avoids re-issuance on every app start. If the active account turns out to
            // be a different number, fetchPermissions drops the foreign grants and
            // peekToken swaps in the right token.
            String cp = prefs.getString("cached_phone", "");
            cachedPhone = cp.isEmpty() ? null : cp;
            tokenPhone = cachedPhone;
            deviceToken = cachedPhone != null ? prefs.getString(tokenKey(cachedPhone), null) : null;

            // Restore cached version check status (from last successful fetch)
            String cachedStatus = prefs.getString("update_status", "");
            if (!cachedStatus.isEmpty()) {
                updateCheckStatus     = cachedStatus;
                updateCheckUrl        = prefs.getString("update_url", "");
                updateCheckMinVersion = prefs.getString("update_min_version", "");
            }

            FileLog.d("AskanFilter: loaded from cache — global=" + globalAllow.size()
                    + " token=" + (deviceToken != null ? "present" : "none"));

        } catch (Exception e) {
            FileLog.e("AskanFilter: loadFromCache failed", e);
        }
    }

    // ─── Query methods ────────────────────────────────────────────────────────

    /** Returns the device token for use by other Askan components (e.g. AskanAdsManager). */
    public String getDeviceToken() { return deviceToken; }

    /** Returns "ok", "soft", "hard", or null if no check received yet (fail-open). */
    public String getUpdateCheckStatus()     { return updateCheckStatus; }
    public String getUpdateCheckUrl()        { return updateCheckUrl; }
    public String getUpdateCheckMinVersion() { return updateCheckMinVersion; }

    public synchronized boolean isChannelAllowed(String chatId) {
        if (chatId == null) return false;
        String c = norm(chatId);
        return globalAllow.contains(c) || userAllow.contains(c);
    }

    /**
     * Checks the allow-list by both numeric ID and username.
     * Use this instead of isExplicitlyAllowedById when the username is available,
     * since the server stores allows by username (not numeric ID).
     */
    public synchronized boolean isExplicitlyAllowed(String id, String username) {
        if (globalAllow.contains(id) || userAllow.contains(id)) return true;
        String u = norm(username);
        return u != null && (globalAllow.contains(u) || userAllow.contains(u));
    }

    /**
     * Inline bots (@pic, @vid, @gif and friends) serve arbitrary images and video
     * straight into the chat UI, bypassing the channel allow/block lists entirely.
     * They are therefore denied by default; only a bot the admin has explicitly
     * allowed may answer. Called from ConnectionsManager for every
     * TL_messages_getInlineBotResults, so it covers the typed "@bot" path, the GIF
     * panel and the attach-menu image search alike.
     *
     * Fail-CLOSED on an unidentifiable bot: unlike the permission lists — where an
     * empty response looks to the user like their account was wiped — the safe answer
     * here is simply "no results", so an unresolvable bot must not become a hole.
     */
    public synchronized boolean isInlineBotAllowed(TLRPC.InputUser bot) {
        if (bot == null) return false;
        long id = 0;
        if (bot instanceof TLRPC.TL_inputUser) {
            id = ((TLRPC.TL_inputUser) bot).user_id;
        } else if (bot instanceof TLRPC.TL_inputUserFromMessage) {
            id = ((TLRPC.TL_inputUserFromMessage) bot).user_id;
        } else {
            return false; // inputUserSelf / inputUserEmpty / unknown — not a usable bot
        }
        if (id == 0) return false;
        String idStr = String.valueOf(id);
        String username = usernameById.get(idStr);
        if (username == null) {
            // Approvals are stored by username, but these requests carry only the bot's
            // numeric id, and the persisted map is filled from chats, not bots. Without
            // this an approved bot (e.g. a personal @drivebot_xxxxxx_bot) still failed.
            try {
                TLRPC.User user = org.telegram.messenger.MessagesController
                        .getInstance(UserConfig.selectedAccount).getUser(id);
                if (user != null) {
                    username = norm(user.username);
                    recordIdMapping(idStr, username);
                }
            } catch (Throwable ignore) {
                // no MessagesController (unit tests) — stay fail-closed
            }
        }
        return isExplicitlyAllowed(idStr, username) || matchesGlobalBotPattern(norm(username))
                || isManagedByTrustedBot(id, null);
    }

    // requestAppWebView names the app by id only, so ConnectionsManager cannot tell which
    // bot it belongs to. The sheet that builds it knows the bot: it checks here first and
    // the approval is attached to that exact request object, used once.
    private final java.util.Set<Object> approvedAppWebViews =
            java.util.Collections.newSetFromMap(new java.util.WeakHashMap<>());

    public boolean approveAppWebView(Object request, TLRPC.User bot) {
        if (request == null || bot == null) return false;
        TLRPC.TL_inputUser input = new TLRPC.TL_inputUser();
        input.user_id = bot.id;
        input.access_hash = bot.access_hash;
        if (!isInlineBotAllowed(input)) return false;
        synchronized (approvedAppWebViews) {
            approvedAppWebViews.add(request);
        }
        return true;
    }

    public boolean consumeAppWebViewApproval(Object request) {
        synchronized (approvedAppWebViews) {
            return approvedAppWebViews.remove(request);
        }
    }

    /**
     * An allowed bot's mini app stays on the site it was opened on. Once a bot is
     * approved its web view used to be a free browser: any link inside the page could
     * take the user anywhere. Navigation is now limited to the opening site's domain
     * (subdomains included); other sites need a global allow entry "web:<domain>".
     */
    public synchronized boolean isMiniAppNavigationAllowed(String homeDomain, String targetHost) {
        String target = baseDomain(targetHost);
        if (target == null) return true; // not a web address — handled elsewhere
        if (target.equals(homeDomain)) return true;
        return globalAllow.contains("web:" + target);
    }

    /** "flows.drivebot.co.il" → "drivebot.co.il", "a.b.example.com" → "example.com". */
    public static String baseDomain(String host) {
        if (host == null) return null;
        host = host.trim().toLowerCase();
        if (host.endsWith(".")) host = host.substring(0, host.length() - 1);
        if (host.isEmpty()) return null;
        if (host.matches("[0-9.]+") || host.contains(":")) return host; // IP address
        String[] l = host.split("\\.");
        if (l.length <= 2) return host;
        String sld = l[l.length - 2];
        boolean twoPartSuffix = l[l.length - 1].length() == 2
                && (sld.equals("co") || sld.equals("org") || sld.equals("net") || sld.equals("ac")
                || sld.equals("gov") || sld.equals("com") || sld.equals("edu") || sld.equals("muni")
                || sld.equals("k12") || sld.equals("idf"));
        int keep = twoPartSuffix ? 3 : 2;
        StringBuilder sb = new StringBuilder();
        for (int i = l.length - keep; i < l.length; i++) {
            if (sb.length() > 0) sb.append('.');
            sb.append(l[i]);
        }
        return sb.toString();
    }

    /** Opens an approved chat right away, without waiting for the next permissions sync. */
    public synchronized void allowLocally(String username) {
        String u = norm(username);
        if (u != null && !u.isEmpty()) userAllow.add(u);
    }

    public synchronized boolean shouldShowProfilePhotos() { return showProfilePhotos; }
    public synchronized boolean shouldShowStories() { return showStories; }
    public synchronized boolean isContentFilterEnabled() { return contentFilterEnabled; }
    public synchronized boolean isSearchBlocked() { return !blockedWords.isEmpty(); }
    public synchronized int getMaxMegagroupSize() { return maxMegagroupSize; }

    // ─── Filter levels ───────────────────────────────────────────────────────

    /** Caller holds the lock. Empty/invalid JSON = today's behaviour (basic). */
    private void applyFilterJson(String json) {
        filterOptions.clear();
        filterOptions.putAll(AskanFilterLevels.BASIC);
        filterLocks.clear();
        filterLevel = "basic";
        if (json == null || json.isEmpty()) return;
        try {
            JSONObject f = new JSONObject(json);
            filterLevel = f.optString("level", "basic");
            JSONObject o = f.optJSONObject("options");
            if (o != null) {
                for (String k : AskanFilterLevels.OPTIONS.keySet()) {
                    String v = o.optString(k, null);
                    if (AskanFilterLevels.isValid(k, v)) filterOptions.put(k, v);
                }
            }
            JSONObject l = f.optJSONObject("locks");
            if (l != null) {
                java.util.Iterator<String> it = l.keys();
                while (it.hasNext()) {
                    String k = it.next();
                    JSONObject g = l.optJSONObject(k);
                    if (g != null) filterLocks.put(k, new String[]{ g.optString("state", "ok"), g.optString("until", "") });
                }
            }
        } catch (Exception e) {
            FileLog.e("AskanFilter: bad filter json", e);
        }
    }

    public synchronized String getFilterOption(String option) {
        String v = filterOptions.get(option);
        return v != null ? v : AskanFilterLevels.BASIC.get(option);
    }

    public synchronized String getFilterLevel() { return filterLevel; }

    /**
     * Filter option "stickers" = hide: the keyboard shows plain emoji only — no
     * stickers tab, no animated (custom) emoji packs, no sticker suggestions while
     * typing. Stickers others send in chats are untouched.
     */
    public static boolean areKeyboardStickersHidden() {
        return "hide".equals(getInstance().getFilterOption(AskanFilterLevels.STICKERS));
    }

    public static final String HIDDEN_MEDIA_TEXT = "🚫 מדיה מוסתרת לפי הגדרות הסינון";

    /**
     * Filter levels: should this message's media be hidden? Covers photos, videos,
     * round videos and GIFs (stickers, voice, files and polls are untouched). The
     * user's own outgoing media is never hidden.
     */
    public boolean shouldHideMedia(int account, TLRPC.Message m) {
        if (m == null || m.action != null || m.out || m.media == null) return false;
        boolean photo = m.media instanceof TLRPC.TL_messageMediaPhoto && m.media.photo != null;
        boolean video = false;
        if (!photo) {
            TLRPC.Document d = m.media.document;
            if (!(m.media instanceof TLRPC.TL_messageMediaDocument) || d == null) return false;
            if (MessageObject.isStickerDocument(d) || MessageObject.isAnimatedStickerDocument(d, true)) return false;
            String mime = d.mime_type != null ? d.mime_type : "";
            if (MessageObject.isVideoDocument(d) || MessageObject.isRoundVideoDocument(d)
                    || MessageObject.isGifDocument(d) || mime.startsWith("video/")) {
                video = true;
            } else if (mime.startsWith("image/")) {
                photo = true;
            } else {
                return false;
            }
        }
        String forwarded, privateMedia, groupMedia, videos;
        synchronized (this) {
            forwarded    = filterOptions.get(AskanFilterLevels.FORWARDED_MEDIA);
            privateMedia = filterOptions.get(AskanFilterLevels.PRIVATE_MEDIA);
            groupMedia   = filterOptions.get(AskanFilterLevels.GROUP_MEDIA);
            videos       = filterOptions.get(AskanFilterLevels.VIDEOS);
        }
        if (video && "hide".equals(videos)) return true;

        // forwarded from a channel that is not on the user's allow lists
        if ("hide".equals(forwarded) && m.fwd_from != null && m.fwd_from.from_id instanceof TLRPC.TL_peerChannel) {
            String cid = String.valueOf(m.fwd_from.from_id.channel_id);
            synchronized (this) {
                if (!globalAllow.contains(cid) && !userAllow.contains(cid)) return true;
            }
        }

        if (m.peer_id instanceof TLRPC.TL_peerUser) {
            if (privateMedia == null || "all".equals(privateMedia)) return false;
            if ("none".equals(privateMedia)) return true;
            boolean needContact = privateMedia.contains("contacts");
            boolean photosOnly = privateMedia.contains("photos");
            if (photosOnly && !photo) return true;
            if (needContact) {
                long fromId = m.from_id != null ? m.from_id.user_id : m.peer_id.user_id;
                TLRPC.User u = MessagesController.getInstance(account).getUser(fromId);
                if (u == null || !u.contact) return true;
            }
            return false;
        }
        if (m.peer_id instanceof TLRPC.TL_peerChat
                || (m.peer_id instanceof TLRPC.TL_peerChannel && isGroupPeer(account, m.peer_id.channel_id))) {
            if (groupMedia == null || "all".equals(groupMedia)) return false;
            if ("none".equals(groupMedia)) return true;
            return "photos".equals(groupMedia) && !photo;
        }
        return false;
    }

    /**
     * Filter level "blur": photos and videos that are shown at all appear blurred
     * until tapped (Telegram's own spoiler cover). Own outgoing media is never blurred.
     */
    public boolean shouldBlurMedia(TLRPC.Message m) {
        if (m == null || m.action != null || m.out || m.media == null || m.media.spoiler) return false;
        if (!"blur".equals(getFilterOption(AskanFilterLevels.MEDIA_BLUR))) return false;
        if (m.media instanceof TLRPC.TL_messageMediaPhoto) return m.media.photo != null;
        if (!(m.media instanceof TLRPC.TL_messageMediaDocument) || m.media.document == null) return false;
        TLRPC.Document d = m.media.document;
        if (MessageObject.isStickerDocument(d) || MessageObject.isAnimatedStickerDocument(d, true)) return false;
        String mime = d.mime_type != null ? d.mime_type : "";
        return MessageObject.isVideoDocument(d) || MessageObject.isRoundVideoDocument(d)
                || MessageObject.isGifDocument(d) || mime.startsWith("video/") || mime.startsWith("image/");
    }

    /** A display copy whose media carries the spoiler flag; the original is untouched. */
    public static TLRPC.Message copyWithSpoiler(TLRPC.Message m) {
        try {
            TLRPC.Message c = shallowCopy(m);
            c.media = shallowCopy(m.media);
            c.media.spoiler = true;
            return c;
        } catch (Throwable e) {
            FileLog.e("AskanFilter: copyWithSpoiler failed", e);
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    private static <T> T shallowCopy(T o) throws Exception {
        T c = (T) o.getClass().newInstance();
        for (Class<?> k = o.getClass(); k != null && k != Object.class; k = k.getSuperclass()) {
            for (java.lang.reflect.Field f : k.getDeclaredFields()) {
                if (java.lang.reflect.Modifier.isStatic(f.getModifiers())) continue;
                f.setAccessible(true);
                f.set(c, f.get(o));
            }
        }
        return c;
    }

    private static boolean isGroupPeer(int account, long channelId) {
        TLRPC.Chat c = MessagesController.getInstance(account).getChat(channelId);
        return c != null && ChatObject.isMegagroup(c);
    }

    /**
     * A display copy of the message with the media removed and a note appended.
     * The original object is left untouched, so nothing hidden is ever written
     * back to the local database and loosening the level brings the media back.
     */
    public static TLRPC.Message copyWithoutMedia(TLRPC.Message m) {
        try {
            TLRPC.Message c = m.getClass().newInstance();
            for (Class<?> k = m.getClass(); k != null && k != Object.class; k = k.getSuperclass()) {
                for (java.lang.reflect.Field f : k.getDeclaredFields()) {
                    if (java.lang.reflect.Modifier.isStatic(f.getModifiers())) continue;
                    f.setAccessible(true);
                    f.set(c, f.get(m));
                }
            }
            c.media = new TLRPC.TL_messageMediaEmpty();
            String caption = m.message != null ? m.message : "";
            c.message = caption.isEmpty() ? HIDDEN_MEDIA_TEXT : caption + "\n\n" + HIDDEN_MEDIA_TEXT;
            return c;
        } catch (Throwable e) {
            FileLog.e("AskanFilter: copyWithoutMedia failed", e);
            return null;
        }
    }

    /** Filter level: small (basic) groups also need approval. Caller may or may not hold the lock. */
    private synchronized boolean basicGroupsNeedRequest() {
        return "request".equals(filterOptions.get(AskanFilterLevels.BASIC_GROUPS));
    }

    /** {state, until} — state is "ok", "cooldown" or "admin_only". */
    public synchronized String[] getFilterLock(String option) {
        String[] l = filterLocks.get(option);
        return l != null ? l : new String[]{ "ok", "" };
    }

    public interface FilterRequestCallback { void onResult(String status, String until); }

    /** The customer makes an option stricter for themselves (immediate). */
    public void sendFilterTighten(String phone, long telegramId, String option, String value,
                                  Runnable onSuccess, Runnable onError) {
        new Thread(() -> {
            try {
                String token = acquireToken(phone, telegramId);
                if (token == null) { AndroidUtilities.runOnUIThread(() -> { if (onError != null) onError.run(); }); return; }
                JSONObject body = new JSONObject();
                body.put("option", option);
                body.put("value", value);
                HttpResult r = postJson(SERVER_URL + "/api/filter/tighten", body, token);
                if (r.code == 401) {
                    clearToken(phone);
                    token = issueNewToken(phone, telegramId);
                    r = token != null ? postJson(SERVER_URL + "/api/filter/tighten", body, token) : new HttpResult(401, "");
                }
                if (r.code == 200) {
                    final String state = r.body;
                    synchronized (this) {
                        applyFilterJson(state);
                        if (AskanFilterLevels.STORIES.equals(option)) showStories = false;
                        if (AskanFilterLevels.PROFILE_PHOTOS.equals(option)) showProfilePhotos = false;
                    }
                    ApplicationLoader.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                            .edit().putString("filter_json", state).apply();
                    AndroidUtilities.runOnUIThread(() -> {
                        if (onSuccess != null) onSuccess.run();
                        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
                            if (UserConfig.getInstance(a).isClientActivated()) {
                                NotificationCenter.getInstance(a).postNotificationName(NotificationCenter.dialogsNeedReload);
                            }
                        }
                    });
                } else {
                    AndroidUtilities.runOnUIThread(() -> { if (onError != null) onError.run(); });
                }
            } catch (Exception e) {
                FileLog.e("AskanFilter: sendFilterTighten failed", e);
                AndroidUtilities.runOnUIThread(() -> { if (onError != null) onError.run(); });
            }
        }).start();
    }

    /**
     * Ask an admin to loosen an option. status: pending | already_pending | already_open |
     * cooldown (until = ISO date) | admin_only | error.
     */
    public void sendFilterRequest(String phone, long telegramId, String option, String value,
                                  FilterRequestCallback callback) {
        new Thread(() -> {
            String status = "error", until = "";
            try {
                String token = acquireToken(phone, telegramId);
                if (token != null) {
                    JSONObject body = new JSONObject();
                    body.put("option", option);
                    body.put("value", value);
                    HttpResult r = postJson(SERVER_URL + "/api/filter/request", body, token);
                    if (r.code == 401) {
                        clearToken(phone);
                        token = issueNewToken(phone, telegramId);
                        r = token != null ? postJson(SERVER_URL + "/api/filter/request", body, token) : new HttpResult(401, "");
                    }
                    if (r.code == 200) {
                        JSONObject o = new JSONObject(r.body);
                        status = o.optString("status", "error");
                        until = o.optString("until", "");
                    }
                }
            } catch (Exception e) {
                FileLog.e("AskanFilter: sendFilterRequest failed", e);
            }
            final String fs = status, fu = until;
            AndroidUtilities.runOnUIThread(() -> { if (callback != null) callback.onResult(fs, fu); });
        }).start();
    }

    /** "15.11" from an ISO timestamp, for "you can ask from …" messages. */
    public static String shortDate(String iso) {
        try {
            java.text.SimpleDateFormat in = new java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", java.util.Locale.US);
            in.setTimeZone(java.util.TimeZone.getTimeZone("UTC"));
            java.util.Date d = in.parse(iso.length() >= 19 ? iso.substring(0, 19) : iso);
            return new java.text.SimpleDateFormat("d.M", java.util.Locale.US).format(d);
        } catch (Exception e) {
            return "";
        }
    }

    /**
     * Returns true if text contains a blocked word at a word boundary.
     * A chat an admin approved (globally or for this user) is exempt: the words exist to
     * catch chats nobody reviewed, and opening the chat (ChatActivity) already honours
     * the approval - search, notifications and "next channel" must agree with it.
     * Uses character-level boundary check (works for Hebrew and Latin).
     */
    public synchronized boolean containsBlockedWordForChat(String text, String chatId, String username) {
        if (!contentFilterEnabled) return false;
        if (text == null || text.isEmpty()) return false;
        if (isExplicitlyAllowed(chatId, username)) return false;
        String lower = text.toLowerCase();
        for (String word : blockedWords) {
            if (matchesWordBoundary(lower, word.toLowerCase())) return true;
        }
        return false;
    }

    /** Same word-boundary check without a chat context (e.g. message text). */
    public synchronized boolean containsBlockedWord(String text) {
        if (!contentFilterEnabled) return false;
        if (text == null || text.isEmpty()) return false;
        String lower = text.toLowerCase();
        for (String word : blockedWords) {
            if (matchesWordBoundary(lower, word.toLowerCase())) return true;
        }
        return false;
    }

    /**
     * Word-boundary match that works for Hebrew and Latin text.
     * Java's \b only handles ASCII; this checks that the characters
     * immediately before and after the match are not letters.
     */
    private boolean matchesWordBoundary(String text, String word) {
        int idx = text.indexOf(word);
        while (idx >= 0) {
            boolean startOk = idx == 0 || !Character.isLetter(text.charAt(idx - 1));
            boolean endOk   = idx + word.length() >= text.length()
                              || !Character.isLetter(text.charAt(idx + word.length()));
            if (startOk && endOk) return true;
            idx = text.indexOf(word, idx + 1);
        }
        return false;
    }

    // ─── Self-block ───────────────────────────────────────────────────────────

    public void sendBlock(String phone, long telegramId, String chatUsername) {
        new Thread(() -> {
            try {
                String token = acquireToken(phone, telegramId);
                if (token == null) { FileLog.e("AskanFilter: sendBlock — no token"); return; }

                JSONObject body = new JSONObject();
                body.put("chat_username", chatUsername);
                body.put("action", "block");

                HttpResult r = postJson(SERVER_URL + "/api/block", body, token);
                if (r.code == 401) {
                    clearToken(phone);
                    token = issueNewToken(phone, telegramId);
                    if (token != null) r = postJson(SERVER_URL + "/api/block", body, token);
                }

                Log.d("AskanFilter", "sendBlock → " + r.code);
                if (r.code == 200) fetchPermissions(phone, telegramId);

            } catch (Exception e) {
                FileLog.e("AskanFilter: sendBlock failed", e);
            }
        }).start();
    }

    // ─── My requests ─────────────────────────────────────────────────────────────

    /** Customer-facing text for a rejection reason (null when there is none). */
    public static String rejectReasonText(String reason) {
        if (reason == null || reason.trim().isEmpty()) return null;
        if ("blocked_word".equals(reason)) return "השם או התיאור כוללים מילה שאסורה בסינון, ולכן הבקשה נדחתה אוטומטית.";
        return reason.trim();
    }

    public static class RequestInfo {
        public final int id;
        public final String chatUsername;
        public final String chatName;
        public final String status;
        public final String kind;
        public final String privacyTarget;
        /** Why it was turned down: admin's free text, "blocked_word", or null. */
        public String rejectReason;
        /** When it was sent / decided, epoch ms; 0 when the server did not say. */
        public long createdAt, reviewedAt;

        public RequestInfo(int id, String chatUsername, String chatName, String status,
                           String kind, String privacyTarget) {
            this.id = id;
            this.chatUsername = chatUsername;
            this.chatName = chatName;
            this.status = status;
            this.kind = kind;
            this.privacyTarget = privacyTarget;
        }
    }

    /** "2026-11-08T15:55:02Z" (optionally with millis) → epoch ms, 0 if absent/unparseable. */
    public static long parseServerTime(String iso) {
        if (iso == null || iso.isEmpty() || "null".equals(iso)) return 0;
        try {
            String t = iso.replaceAll("\\.\\d+", "").replace("Z", "");
            java.text.SimpleDateFormat f = new java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", java.util.Locale.US);
            f.setTimeZone(java.util.TimeZone.getTimeZone("UTC"));
            java.util.Date d = f.parse(t);
            return d != null ? d.getTime() : 0;
        } catch (Exception e) {
            return 0;
        }
    }

    public interface RequestsCallback {
        void onResult(List<RequestInfo> requests);
    }

    /** True only when the last /mine call returned a real list (not a failure). */
    private volatile boolean lastMineOk;

    public void fetchMyRequests(String phone, long telegramId, RequestsCallback callback) {
        new Thread(() -> {
            lastMineOk = false;
            try {
                String token = acquireToken(phone, telegramId);
                if (token == null) {
                    FileLog.e("AskanFilter: fetchMyRequests — no token");
                    AndroidUtilities.runOnUIThread(() -> { if (callback != null) callback.onResult(new ArrayList<>()); });
                    return;
                }

                // Route requires phone (and telegram_id) as query params — without them it returns 400.
                String mineUrl = SERVER_URL + "/api/requests/mine?phone="
                        + java.net.URLEncoder.encode(phone, "UTF-8")
                        + "&telegram_id=" + telegramId;
                HttpResult r = getWithToken(mineUrl, token);
                if (r.code == 401) {
                    clearToken(phone);
                    token = issueNewToken(phone, telegramId);
                    r = (token != null)
                            ? getWithToken(mineUrl, token)
                            : new HttpResult(401, "");
                }

                if (r.code != 200) {
                    AndroidUtilities.runOnUIThread(() -> { if (callback != null) callback.onResult(new ArrayList<>()); });
                    return;
                }

                JSONArray arr = new JSONArray(r.body);
                lastMineOk = true;
                List<RequestInfo> list = new ArrayList<>();
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject obj = arr.getJSONObject(i);
                    String privTarget = obj.isNull("privacy_target") ? null : obj.optString("privacy_target", null);
                    RequestInfo ri = new RequestInfo(
                            obj.optInt("id", 0),
                            obj.optString("chat_username", ""),
                            obj.optString("chat_name", ""),
                            obj.optString("status", ""),
                            obj.optString("kind", "access"),
                            privTarget);
                    ri.rejectReason = obj.isNull("reject_reason") ? null : obj.optString("reject_reason", null);
                    ri.createdAt = parseServerTime(obj.optString("created_at", null));
                    ri.reviewedAt = parseServerTime(obj.optString("reviewed_at", null));
                    list.add(ri);
                }
                AndroidUtilities.runOnUIThread(() -> { if (callback != null) callback.onResult(list); });

            } catch (Exception e) {
                FileLog.e("AskanFilter: fetchMyRequests failed", e);
                AndroidUtilities.runOnUIThread(() -> { if (callback != null) callback.onResult(new ArrayList<>()); });
            }
        }).start();
    }

    // ─── Self-serve privacy hide ──────────────────────────────────────────────

    public void selfHidePrivacy(String phone, long telegramId,
                                 boolean hideProfilePhotos, boolean hideStories,
                                 Runnable onSuccess, Runnable onError) {
        new Thread(() -> {
            try {
                String token = acquireToken(phone, telegramId);
                if (token == null) {
                    FileLog.e("AskanFilter: selfHidePrivacy — no token");
                    AndroidUtilities.runOnUIThread(() -> { if (onError != null) onError.run(); });
                    return;
                }

                JSONObject body = new JSONObject();
                if (hideProfilePhotos) body.put("hide_profile_photos", true);
                if (hideStories)       body.put("hide_stories", true);

                HttpResult r = postJson(SERVER_URL + "/api/privacy/hide", body, token);
                if (r.code == 401) {
                    clearToken(phone);
                    token = issueNewToken(phone, telegramId);
                    r = (token != null)
                            ? postJson(SERVER_URL + "/api/privacy/hide", body, token)
                            : new HttpResult(401, "");
                }

                final HttpResult result = r;
                if (result.code == 200) {
                    try {
                        JSONObject resp = new JSONObject(result.body);
                        boolean photos  = resp.optBoolean("show_profile_photos", true);
                        boolean stories = resp.optBoolean("show_stories", true);
                        synchronized (AskanFilter.this) {
                            showProfilePhotos = photos;
                            showStories = stories;
                        }
                        ApplicationLoader.applicationContext
                                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                                .edit()
                                .putBoolean("show_profile_photos", photos)
                                .putBoolean("show_stories", stories)
                                .apply();
                        AndroidUtilities.runOnUIThread(() -> { if (onSuccess != null) onSuccess.run(); });
                    } catch (Exception e) {
                        AndroidUtilities.runOnUIThread(() -> { if (onError != null) onError.run(); });
                    }
                } else {
                    AndroidUtilities.runOnUIThread(() -> { if (onError != null) onError.run(); });
                }
            } catch (Exception e) {
                FileLog.e("AskanFilter: selfHidePrivacy failed", e);
                AndroidUtilities.runOnUIThread(() -> { if (onError != null) onError.run(); });
            }
        }).start();
    }

    // ─── Privacy restore request ──────────────────────────────────────────────

    public void sendPrivacyRestoreRequest(String phone, long telegramId, String target,
                                           Runnable onSuccess, Runnable onError) {
        new Thread(() -> {
            try {
                String token = acquireToken(phone, telegramId);
                if (token == null) {
                    FileLog.e("AskanFilter: sendPrivacyRestoreRequest — no token");
                    AndroidUtilities.runOnUIThread(() -> { if (onError != null) onError.run(); });
                    return;
                }

                JSONObject body = new JSONObject();
                body.put("target", target);

                HttpResult r = postJson(SERVER_URL + "/api/requests/privacy", body, token);
                if (r.code == 401) {
                    clearToken(phone);
                    token = issueNewToken(phone, telegramId);
                    r = (token != null)
                            ? postJson(SERVER_URL + "/api/requests/privacy", body, token)
                            : new HttpResult(401, "");
                }

                if (isTransient(r)) {
                    enqueue(phone, "/api/requests/privacy", body, "privacy:" + target,
                            "privacy", null, null, target);
                    AndroidUtilities.runOnUIThread(() -> {
                        toast("אין חיבור לשרת כרגע. הבקשה נשמרה ותישלח אוטומטית");
                        if (onSuccess != null) onSuccess.run();
                    });
                    return;
                }

                final boolean ok = r.code >= 200 && r.code < 300;
                AndroidUtilities.runOnUIThread(() -> {
                    if (ok) { if (onSuccess != null) onSuccess.run(); }
                    else    { if (onError != null)   onError.run();   }
                });
            } catch (Exception e) {
                FileLog.e("AskanFilter: sendPrivacyRestoreRequest failed", e);
                AndroidUtilities.runOnUIThread(() -> { if (onError != null) onError.run(); });
            }
        }).start();
    }

    // ─── Request status polling — in-app notifications ────────────────────────

    private static final String PREFS_REQ_STATUSES = "askan_req_statuses";

    /**
     * Request-status store for one phone number.
     *
     * This used to be a single store keyed only by chat username, shared by every
     * account on the device. On a two-number device that meant account A's
     * "pending_<chat>" flag was read by account B, which then showed "your request
     * is under review" for a request it had never sent — and the flag could never
     * clear, because checkRequestStatusChanges only clears flags for requests that
     * appear in the *active* account's /mine list. One customer sat on a permanent
     * false "under review" for a bot that was already approved for both accounts.
     *
     * There is deliberately no migration off the old store: leaving it behind drops
     * the stale flags, which is exactly what the affected devices need. A request
     * that really is pending re-marks itself the next time the user taps through,
     * since the server answers already_pending.
     */
    public static String reqStatusPrefsName(String phone) {
        return PREFS_REQ_STATUSES + "_" + (phone != null ? phone : "");
    }

    /** Phone of the account currently selected in the UI, or null. */
    public static String activePhone() {
        try {
            TLRPC.User me = UserConfig.getInstance(UserConfig.selectedAccount).getCurrentUser();
            if (me != null && me.phone != null && !me.phone.isEmpty()) return me.phone;
        } catch (Exception ignored) {}
        return null;
    }

    /** Request-status store for the account currently selected in the UI. */
    public static SharedPreferences reqStatusPrefs(Context ctx) {
        return ctx.getSharedPreferences(reqStatusPrefsName(activePhone()), Context.MODE_PRIVATE);
    }
    private static final String NOTIF_CHANNEL_ASKAN = "askan_requests";

    /**
     * Joins an approved public channel/group for the account that asked, so the customer
     * finds it in the chat list instead of searching for it again. Bots and users are left
     * alone (nothing to join); a numeric id is joined when the app knows that chat.
     * Best effort: a failure leaves the notification's link.
     */
    private void autoJoinApproved(String phone, String chatUsername) {
        final String username = chatUsername.startsWith("@") ? chatUsername.substring(1) : chatUsername;
        if (username.isEmpty()) return;
        final boolean byId = username.matches("-?\\d+");
        org.telegram.messenger.AndroidUtilities.runOnUIThread(() -> {
            try {
                int account = -1;
                for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
                    UserConfig uc = UserConfig.getInstance(a);
                    if (!uc.isClientActivated()) continue;
                    TLRPC.User me = uc.getCurrentUser();
                    if (me != null && phone != null && phone.equals(me.phone)) { account = a; break; }
                }
                if (account < 0) return;
                final int acc = account;
                final org.telegram.messenger.MessagesController mc = org.telegram.messenger.MessagesController.getInstance(acc);
                if (byId) {
                    // Requests made from a channel the app opened carry its numeric id (as
                    // stored by the block sheet): join it if the app knows that chat.
                    long id = Long.parseLong(username);
                    if (id > 0 && mc.getUser(id) != null) return; // a bot or user
                    long chatId = Math.abs(id);
                    if (chatId > 1000000000000L) chatId -= 1000000000000L; // -100... form
                    joinIfNotIn(mc, acc, mc.getChat(chatId), username);
                    return;
                }
                mc.getUserNameResolver().resolve(username, peerId -> {
                    if (peerId == null || peerId >= 0) return; // bot or user: nothing to join
                    joinIfNotIn(mc, acc, mc.getChat(-peerId), username);
                });
            } catch (Throwable e) {
                FileLog.e("AskanFilter: auto-join failed", e);
            }
        });
    }

    private static void joinIfNotIn(org.telegram.messenger.MessagesController mc, int acc, TLRPC.Chat chat, String label) {
        if (chat == null || chat.kicked || !org.telegram.messenger.ChatObject.isNotInChat(chat)) return;
        mc.addUserToChat(chat.id, UserConfig.getInstance(acc).getCurrentUser(), 0, null, null, null);
        FileLog.d("AskanFilter: auto-joined approved chat " + label);
    }

    public void checkRequestStatusChanges(String phone, long telegramId) {
        fetchMyRequests(phone, telegramId, requests -> {
            // Scoped to the phone this poll is for, not to whichever account happens
            // to be selected — fetchMyRequests returned that phone's requests.
            SharedPreferences prefs = ApplicationLoader.applicationContext
                    .getSharedPreferences(reqStatusPrefsName(phone), Context.MODE_PRIVATE);
            SharedPreferences.Editor editor = prefs.edit();

            for (RequestInfo req : requests) {
                String key = "req_" + req.id;
                String savedStatus = prefs.getString(key, "pending");
                if ("pending".equals(savedStatus) && !"pending".equals(req.status)) {
                    String title;
                    String text;
                    String tapUrl = null;
                    if ("privacy".equals(req.kind)) {
                        String target = "profile_photos".equals(req.privacyTarget) ? "תמונות פרופיל" : "סטוריז";
                        if ("approved".equals(req.status)) {
                            title = "בקשת " + target + " אושרה";
                            text = "בקשתך לשחרור " + target + " אושרה בהצלחה.";
                        } else {
                            title = "בקשת " + target + " לא אושרה";
                            text = "לאחר בדיקה, הבקשה לשחרור " + target + " לא אושרה.";
                        }
                    } else {
                        String subject = prefs.getString("subj_" + req.chatUsername, "ערוץ");
                        if ("approved".equals(req.status)) {
                            title = "גישה ל" + subject + " אושרה";
                            text = "בקשתך נבדקה ואושרה בהצלחה. כעת ניתן להיכנס ולצפות בתוכן ה" + subject + ".";
                            if (req.chatUsername != null && !req.chatUsername.isEmpty()) {
                                tapUrl = "https://t.me/" + req.chatUsername;
                                // Unblock immediately in local cache so the channel opens without waiting for next fetchPermissions
                                synchronized (AskanFilter.this) {
                                    userAllow.add(req.chatUsername);
                                }
                                autoJoinApproved(phone, req.chatUsername);
                            }
                        } else {
                            title = "הגישה ל" + subject + " לא אושרה";
                            text = "לאחר בדיקה, נמצא כי תוכן ה" + subject + " אינו תואם את מדיניות הסינון של TeleGlatt.";
                        }
                    }
                    postLocalNotification(req.id, title, text, tapUrl);
                }
                // Clear local "pending" flag once the request is no longer pending
                if (!"pending".equals(req.status) && req.chatUsername != null && !req.chatUsername.isEmpty()) {
                    editor.remove("pending_" + req.chatUsername);
                    editor.remove("pending_at_" + req.chatUsername);
                    editor.remove("pending_note_" + req.chatUsername);
                }
                editor.putString(key, req.status);
            }
            // A "pending" flag with no pending request behind it is stale: the request
            // was answered in a way /mine stopped reporting (e.g. old server versions
            // never returned "blocked"), and the chat kept showing "request pending"
            // forever. Only trust an empty list when the call really succeeded.
            if (lastMineOk) {
                java.util.Set<String> stillPending = new HashSet<>();
                for (RequestInfo req : requests) {
                    if ("pending".equals(req.status) && req.chatUsername != null) stillPending.add(req.chatUsername.toLowerCase());
                }
                for (String k : prefs.getAll().keySet()) {
                    if (k.startsWith("pending_") && !stillPending.contains(k.substring("pending_".length()).toLowerCase())) {
                        editor.remove(k);
                    }
                }
            }
            editor.apply();
        });
    }

    private void postLocalNotification(int id, String title, String text, String tapUrl) {
        Context ctx = ApplicationLoader.applicationContext;
        NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel ch = new NotificationChannel(
                    NOTIF_CHANNEL_ASKAN, "TeleGlatt — עדכונים", NotificationManager.IMPORTANCE_DEFAULT);
            nm.createNotificationChannel(ch);
        }

        android.app.Notification.Builder builder;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            builder = new android.app.Notification.Builder(ctx, NOTIF_CHANNEL_ASKAN);
        } else {
            builder = new android.app.Notification.Builder(ctx);
        }
        builder.setSmallIcon(org.telegram.messenger.R.drawable.notification)
               .setContentTitle(title)
               .setContentText(text)
               .setStyle(new android.app.Notification.BigTextStyle().bigText(text))
               .setAutoCancel(true);

        if (tapUrl != null) {
            Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(tapUrl));
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                flags |= PendingIntent.FLAG_IMMUTABLE;
            }
            PendingIntent pi = PendingIntent.getActivity(ctx, 10000 + id, intent, flags);
            builder.setContentIntent(pi);
        }

        nm.notify(10000 + id, builder.build());
    }

    // ─── VPN detection & reporting ────────────────────────────────────────────

    private static final String[] VPN_PACKAGES = {
            "com.askan.vpn",           // NetSpark (Askan-branded)
            "com.netspark.mobile",     // NetSpark standard
            "com.canopy.vpn.filter",   // Canopy
    };

    // Canopy uses activity-alias icons per distributor; only the active one is ENABLED at runtime.
    // Package is com.canopy.vpn.filter; class names are in com.netspark.android.netsvpn namespace.
    private static final String[][] CANOPY_DISTRIBUTOR_ALIASES = {
            {"com.netspark.android.netsvpn.Iconaskan",    "askan"},
            {"com.netspark.android.netsvpn.Iconnativ",    "nativ"},
            {"com.netspark.android.netsvpn.Iconsafetec",  "safetec"},
            {"com.netspark.android.netsvpn.Iconnetsmart", "netsmart"},
            {"com.netspark.android.netsvpn.Iconnetspark", "netspark"},
            {"com.netspark.android.netsvpn.Iconcanopy",   "canopy"},
    };

    /** Returns the active Canopy distributor name, or null if Canopy is not installed or distributor unknown. */
    public static String detectCanopyDistributor() {
        PackageManager pm = ApplicationLoader.applicationContext.getPackageManager();
        for (String[] alias : CANOPY_DISTRIBUTOR_ALIASES) {
            ComponentName cn = new ComponentName("com.canopy.vpn.filter", alias[0]);
            try {
                int state = pm.getComponentEnabledSetting(cn);
                if (state == PackageManager.COMPONENT_ENABLED_STATE_ENABLED) {
                    return alias[1];
                }
            } catch (Exception ignored) {}
        }
        return null;
    }

    public JSONArray detectVpnApps() {
        JSONArray result = new JSONArray();
        PackageManager pm = ApplicationLoader.applicationContext.getPackageManager();
        for (String pkg : VPN_PACKAGES) {
            try {
                ApplicationInfo info = pm.getApplicationInfo(pkg, PackageManager.GET_META_DATA);
                JSONObject entry = new JSONObject();
                entry.put("package", pkg);
                entry.put("version_name", pm.getPackageInfo(pkg, 0).versionName);
                entry.put("version_code", pm.getPackageInfo(pkg, 0).versionCode);
                if (info.metaData != null) {
                    JSONObject meta = new JSONObject();
                    for (String key : info.metaData.keySet()) {
                        Object val = info.metaData.get(key);
                        meta.put(key, val != null ? val.toString() : JSONObject.NULL);
                    }
                    entry.put("meta", meta);
                }
                if ("com.canopy.vpn.filter".equals(pkg)) {
                    String distributor = detectCanopyDistributor();
                    if (distributor != null) entry.put("canopy_distributor", distributor);
                }
                result.put(entry);
            } catch (PackageManager.NameNotFoundException ignored) {
            } catch (Exception e) {
                FileLog.e("AskanFilter: detectVpnApps " + pkg, e);
            }
        }
        return result;
    }

    /**
     * Reports detected VPN apps. Must be called AFTER token is confirmed (via fetchPermissions).
     * Fire-and-forget with one 401 retry.
     */
    public void reportVpnApps(String phone, long telegramId) {
        JSONArray apps = detectVpnApps();
        if (apps.length() == 0) return;

        new Thread(() -> {
            try {
                String token = acquireToken(phone, telegramId);
                if (token == null) { FileLog.e("AskanFilter: reportVpnApps — no token"); return; }

                JSONObject body = new JSONObject();
                body.put("vpn_apps", apps);

                HttpResult r = postJson(SERVER_URL + "/api/report", body, token);
                if (r.code == 401) {
                    clearToken(phone);
                    token = issueNewToken(phone, telegramId);
                    if (token != null) r = postJson(SERVER_URL + "/api/report", body, token);
                }
                Log.d("AskanFilter", "reportVpnApps → " + r.code);
            } catch (Exception e) {
                FileLog.e("AskanFilter: reportVpnApps failed", e);
            }
        }).start();
    }

    // ─── Username/id normalization ────────────────────────────────────────────
    // Telegram usernames are case-insensitive (@MyChannel == @mychannel). The server
    // stores allow/block usernames lowercased (+ @-stripped); the app must match the
    // same way or approved channels stay blocked. Numeric ids are unaffected by this.
    private static String norm(String s) {
        if (s == null) return null;
        s = s.trim();
        if (s.startsWith("@")) s = s.substring(1);
        return s.toLowerCase();
    }

    /**
     * Bot username patterns on the GLOBAL allow list, e.g. "drivebot_*_bot": services
     * like DriveBot give every user a personal bot with a random middle part, so they
     * cannot be listed one by one. Bots only — channels and groups never match a
     * pattern. '*' matches any run of characters; an entry without '*' is not a pattern.
     */
    private boolean matchesGlobalBotPattern(String uname) {
        if (uname == null) return false;
        for (String entry : globalAllow) {
            if (entry.indexOf('*') >= 0 && globMatches(entry, uname)) return true;
        }
        return false;
    }

    static boolean globMatches(String pattern, String text) {
        String[] parts = pattern.split("\\*", -1);
        if (!text.startsWith(parts[0])) return false;
        int pos = parts[0].length();
        for (int i = 1; i < parts.length - 1; i++) {
            int at = text.indexOf(parts[i], pos);
            if (at < 0) return false;
            pos = at + parts[i].length();
        }
        String last = parts[parts.length - 1];
        return text.length() - pos >= last.length() && text.endsWith(last);
    }

    // ─── Central block checks ─────────────────────────────────────────────────

    /**
     * Returns true if the chat should be blocked.
     *
     * Check order (explicit before type-based defaults):
     *   0. Explicit user-block (blockedChats) — overrides everything, ALL chat types including basic groups.
     *   1. Basic groups — not filtered by Askan beyond explicit blocks.
     *   2. Megagroups — blocked unless on allow list or linked to an approved channel.
     *   3. Channels/bots — blocked unless on allow list.
     */
    public synchronized boolean isChatBlocked(TLRPC.Chat chat, TLRPC.ChatFull chatFull) {
        if (chat == null) return false;

        // Rule 0: explicit user-block — checked FIRST for ALL types, including basic groups
        String idStr = String.valueOf(chat.id);
        String uname = norm(chat.username); // case-insensitive match (server stores lowercased)
        // Opportunistic: record id→username so FCM cold-start can resolve the allow-list by username
        recordIdMapping(idStr, uname);
        if (blockedChats.contains(idStr) || (uname != null && blockedChats.contains(uname)))
            return true;

        // Rule 1: basic groups — not filtered by Askan (explicit block above is the only check),
        // unless the filter level says small groups also need a request.
        if (!ChatObject.isMegagroup(chat) && !ChatObject.isChannelAndNotMegaGroup(chat)) {
            if (!basicGroupsNeedRequest()) return false;
            return !(globalAllow.contains(idStr) || userAllow.contains(idStr)
                    || (uname != null && (globalAllow.contains(uname) || userAllow.contains(uname))));
        }

        // Rule 2: megagroup
        if (ChatObject.isMegagroup(chat)) {
            if (globalAllow.contains(idStr) || userAllow.contains(idStr)
                    || (uname != null && (globalAllow.contains(uname) || userAllow.contains(uname)))) {
                return false;
            }
            // Discussion group of an approved channel
            if (chatFull != null && chatFull.linked_chat_id != 0) {
                String linkedId = String.valueOf(chatFull.linked_chat_id);
                if (globalAllow.contains(linkedId) || userAllow.contains(linkedId)) {
                    return false;
                }
            }
            return true;
        }

        // Rule 3: channel
        boolean allowed = globalAllow.contains(idStr) || userAllow.contains(idStr)
                || (uname != null && (globalAllow.contains(uname) || userAllow.contains(uname)));
        return !allowed;
    }

    /**
     * Records numericId→username in the persisted map so FCM cold-start can resolve allow-list
     * lookups. Called within synchronized context; .apply() is non-blocking.
     * Only writes to SharedPreferences when the mapping is new or changed.
     */
    private void recordIdMapping(String idStr, String username) {
        if (username == null || username.isEmpty()) return;
        if (username.equals(usernameById.get(idStr))) return;
        usernameById.put(idStr, username);
        // Persistence is opportunistic and orthogonal to the block decision. Skip it when
        // there is no Android context (unit tests / cold env) — the decision is unaffected.
        if (ApplicationLoader.applicationContext == null) return;
        Set<String> snapshot = new HashSet<>(usernameById.size());
        for (Map.Entry<String, String> e : usernameById.entrySet()) {
            snapshot.add(e.getKey() + "|" + e.getValue());
        }
        ApplicationLoader.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit().putStringSet("id_username_map", snapshot).apply();
    }

    // ─── Cold-start helpers ───────────────────────────────────────────────────
    // Used when TLRPC.Chat is not yet in MessagesController cache (FCM push, app killed).
    // usernameById is populated opportunistically by isChatBlocked whenever a TLRPC.Chat is seen.
    // Channels seen at least once resolve correctly; never-seen channels remain fail-CLOSED (safe).

    public synchronized boolean isExplicitlyBlockedById(String id) {
        return blockedChats.contains(id);
    }

    /** Used by swipe-between-channels to skip blocked channels without opening them. */
    public synchronized boolean isChannelBlockedForNav(String chatId, String username) {
        if (chatId != null && blockedChats.contains(chatId)) return true;
        String u = norm(username);
        return u != null && blockedChats.contains(u);
    }

    public synchronized boolean isExplicitlyAllowedById(String id) {
        if (globalAllow.contains(id) || userAllow.contains(id)) return true;
        // Resolve numeric ID → username via the persisted mapping built by isChatBlocked
        String username = norm(usernameById.get(id));
        if (username != null) {
            return globalAllow.contains(username) || userAllow.contains(username);
        }
        return false; // channel never seen → remain fail-CLOSED
    }

    /**
     * Saved files (storage usage screen, downloads list) from a chat the filter blocks must not
     * open from there. dialogId 0 means the file's chat is unknown: hide it (fail-closed).
     * Private chats and secret chats are allowed unless the user is explicitly blocked.
     */
    public boolean isSavedMediaBlocked(int account, long dialogId) {
        if (dialogId == 0) return true;
        if (org.telegram.messenger.DialogObject.isEncryptedDialog(dialogId)) return false;
        MessagesController mc = MessagesController.getInstance(account);
        if (dialogId > 0) {
            return isUserBlocked(mc.getUser(dialogId));
        }
        long chatId = -dialogId;
        TLRPC.Chat chat = mc.getChat(chatId);
        if (chat == null) return !isExplicitlyAllowedById(String.valueOf(chatId));
        return isChatBlocked(chat, mc.getChatFull(chatId));
    }

    /** Same, for a message in the downloads list: also honours the filter-level media rules. */
    public boolean isSavedMediaBlocked(int account, org.telegram.messenger.MessageObject m) {
        if (m == null) return true;
        return isSavedMediaBlocked(account, m.getDialogId()) || shouldHideMedia(account, m.messageOwner);
    }

    public synchronized boolean isUserBlocked(TLRPC.User user) {
        if (user == null) return false;

        String idStr = String.valueOf(user.id);
        String uname = norm(user.username); // case-insensitive match (server stores lowercased)
        if (blockedChats.contains(idStr) || (uname != null && blockedChats.contains(uname)))
            return true;

        if (!user.bot) return false;
        recordIdMapping(idStr, uname); // lets id-only requests (inline, web views) resolve it
        boolean allowed = globalAllow.contains(idStr) || userAllow.contains(idStr)
                || (uname != null && (globalAllow.contains(uname) || userAllow.contains(uname)))
                || matchesGlobalBotPattern(uname)
                || isManagedByTrustedBot(user.id, user);
        return !allowed;
    }

    /**
     * Managed bots: Telegram lets a bot have per-user copies created under it
     * (DriveBot gives every driver one), and records the parent in
     * userFull.bot_manager_id. A global allow entry "managed_by:<id>" opens every
     * bot that Telegram says is managed by that bot. Unlike a username pattern this
     * cannot be spoofed — anyone can register drivebot_xyz_bot, nobody can make
     * Telegram report a false manager.
     */
    private boolean isManagedByTrustedBot(long botId, TLRPC.User user) {
        String idStr = String.valueOf(botId);
        String manager = managerByBotId.get(idStr);
        if (manager == null) {
            try {
                int account = UserConfig.selectedAccount;
                TLRPC.UserFull full = org.telegram.messenger.MessagesController.getInstance(account).getUserFull(botId);
                if (full != null && full.bot_manager_id != 0) {
                    recordBotManager(botId, full.bot_manager_id);
                    manager = String.valueOf(full.bot_manager_id);
                } else if (full == null && user != null && managerLookupRequested.add(botId)) {
                    // Not loaded yet: fetch the profile once so the next check knows.
                    AndroidUtilities.runOnUIThread(() -> {
                        try {
                            org.telegram.messenger.MessagesController.getInstance(account).loadFullUser(user, 0, false);
                        } catch (Exception ignored) {}
                    });
                }
            } catch (Throwable ignored) {
                // no MessagesController (unit tests) — stay fail-closed
            }
        }
        return manager != null && globalAllow.contains("managed_by:" + manager);
    }

    /** Remembers which bot manages {@code botId}; persisted so cold checks need no network. */
    public synchronized void recordBotManager(long botId, long managerId) {
        if (botId == 0 || managerId == 0) return;
        String key = String.valueOf(botId), val = String.valueOf(managerId);
        if (val.equals(managerByBotId.get(key))) return;
        managerByBotId.put(key, val);
        if (ApplicationLoader.applicationContext == null) return;
        Set<String> snapshot = new HashSet<>(managerByBotId.size());
        for (Map.Entry<String, String> e : managerByBotId.entrySet()) snapshot.add(e.getKey() + "|" + e.getValue());
        ApplicationLoader.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit().putStringSet("bot_manager_map", snapshot).apply();
    }

    // ─── Block-reason explanation (shown to the user) ─────────────────────────
    // Mirrors the isChatBlocked / isUserBlocked rules exactly so the reason we
    // show always matches the actual decision.
    public enum BlockReason { NOT_BLOCKED, EXPLICIT, NOT_APPROVED }

    public synchronized BlockReason getChatBlockReason(TLRPC.Chat chat, TLRPC.ChatFull chatFull) {
        if (chat == null) return BlockReason.NOT_BLOCKED;
        String idStr = String.valueOf(chat.id);
        String uname = norm(chat.username);
        if (blockedChats.contains(idStr) || (uname != null && blockedChats.contains(uname)))
            return BlockReason.EXPLICIT;
        // basic groups are not filtered (only an explicit block, handled above)
        if (!ChatObject.isMegagroup(chat) && !ChatObject.isChannelAndNotMegaGroup(chat)) {
            if (!basicGroupsNeedRequest()) return BlockReason.NOT_BLOCKED;
            boolean basicAllowed = globalAllow.contains(idStr) || userAllow.contains(idStr)
                    || (uname != null && (globalAllow.contains(uname) || userAllow.contains(uname)));
            return basicAllowed ? BlockReason.NOT_BLOCKED : BlockReason.NOT_APPROVED;
        }
        boolean allowed = globalAllow.contains(idStr) || userAllow.contains(idStr)
                || (uname != null && (globalAllow.contains(uname) || userAllow.contains(uname)));
        if (!allowed && ChatObject.isMegagroup(chat) && chatFull != null && chatFull.linked_chat_id != 0) {
            String linkedId = String.valueOf(chatFull.linked_chat_id);
            if (globalAllow.contains(linkedId) || userAllow.contains(linkedId)) allowed = true;
        }
        return allowed ? BlockReason.NOT_BLOCKED : BlockReason.NOT_APPROVED;
    }

    public synchronized BlockReason getUserBlockReason(TLRPC.User user) {
        if (user == null) return BlockReason.NOT_BLOCKED;
        String idStr = String.valueOf(user.id);
        String uname = norm(user.username);
        if (blockedChats.contains(idStr) || (uname != null && blockedChats.contains(uname)))
            return BlockReason.EXPLICIT;
        if (!user.bot) return BlockReason.NOT_BLOCKED;
        boolean allowed = globalAllow.contains(idStr) || userAllow.contains(idStr)
                || (uname != null && (globalAllow.contains(uname) || userAllow.contains(uname)))
                || matchesGlobalBotPattern(uname)
                || isManagedByTrustedBot(user.id, user);
        return allowed ? BlockReason.NOT_BLOCKED : BlockReason.NOT_APPROVED;
    }
}
