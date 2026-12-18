package io.github.aragamiz.sammihealthsync;

import org.json.JSONArray;
import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/**
 * Checks GitHub Releases (Aragamiz/SamMiHealthSync) for newer app versions.
 */
public final class GitHubUpdater {
    public static final String RELEASES_PAGE = "https://github.com/Aragamiz/SamMiHealthSync/releases";
    private static final String LATEST_API = "https://api.github.com/repos/Aragamiz/SamMiHealthSync/releases/latest";

    private GitHubUpdater() {}

    public static final class CheckResult {
        public final boolean ok;
        public final boolean hasUpdate;
        public final String currentVersion;
        public final String latestVersion;
        public final String releaseName;
        public final String notes;
        public final String htmlUrl;
        public final String downloadUrl;
        public final String error;

        private CheckResult(boolean ok, boolean hasUpdate, String currentVersion, String latestVersion,
                            String releaseName, String notes, String htmlUrl, String downloadUrl, String error) {
            this.ok = ok;
            this.hasUpdate = hasUpdate;
            this.currentVersion = currentVersion;
            this.latestVersion = latestVersion;
            this.releaseName = releaseName;
            this.notes = notes;
            this.htmlUrl = htmlUrl;
            this.downloadUrl = downloadUrl;
            this.error = error;
        }
    }

    /** Queries the latest GitHub Release synchronously; safe to call on a background thread. */
    public static CheckResult checkLatest(String currentVersion) {
        String cur = stripPrefix(currentVersion);
        HttpURLConnection conn = null;
        try {
            URL url = new URL(LATEST_API);
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(6000);
            conn.setReadTimeout(6000);
            conn.setRequestProperty("Accept", "application/vnd.github+json");
            conn.setRequestProperty("User-Agent", "SamMiHealthSync/" + (cur.isEmpty() ? "0.2.0" : cur));
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) {
                return new CheckResult(false, false, cur, "", "", "", RELEASES_PAGE, RELEASES_PAGE, "HTTP " + code);
            }
            String body;
            try (InputStream is = conn.getInputStream(); ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
                byte[] buf = new byte[4096];
                int n;
                while ((n = is.read(buf)) > 0) bos.write(buf, 0, n);
                body = bos.toString("UTF-8");
            }
            JSONObject obj = new JSONObject(body);
            String tag = stripPrefix(obj.optString("tag_name", ""));
            String name = obj.optString("name", tag.isEmpty() ? "" : ("v" + tag));
            String notes = obj.optString("body", "").trim();
            String htmlUrl = obj.optString("html_url", RELEASES_PAGE);
            String apkUrl = "";
            JSONArray assets = obj.optJSONArray("assets");
            if (assets != null) {
                for (int i = 0; i < assets.length(); i++) {
                    JSONObject a = assets.optJSONObject(i);
                    if (a == null) continue;
                    String dl = a.optString("browser_download_url", "");
                    if (dl.endsWith(".apk")) {
                        apkUrl = dl;
                        break;
                    }
                }
            }
            if (apkUrl.isEmpty()) apkUrl = htmlUrl;
            boolean hasUpdate = !tag.isEmpty() && compareVersions(tag, cur) > 0;
            return new CheckResult(true, hasUpdate, cur, tag, name, notes, htmlUrl, apkUrl, null);
        } catch (Throwable t) {
            return new CheckResult(false, false, cur, "", "", "", RELEASES_PAGE, RELEASES_PAGE,
                    t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName());
        } finally {
            if (conn != null) {
                try { conn.disconnect(); } catch (Throwable ignored) {}
            }
        }
    }

    /** Compares dotted numeric version strings (e.g. "0.2.1" > "0.2.0"). */
    public static int compareVersions(String a, String b) {
        String[] pa = stripPrefix(a).split("[.\\-_]");
        String[] pb = stripPrefix(b).split("[.\\-_]");
        int len = Math.max(pa.length, pb.length);
        for (int i = 0; i < len; i++) {
            int va = i < pa.length ? parseIntSafe(pa[i]) : 0;
            int vb = i < pb.length ? parseIntSafe(pb[i]) : 0;
            if (va != vb) return Integer.compare(va, vb);
        }
        return 0;
    }

    private static String stripPrefix(String v) {
        if (v == null) return "";
        String s = v.trim();
        if (s.startsWith("v") || s.startsWith("V")) s = s.substring(1);
        return s;
    }

    private static int parseIntSafe(String s) {
        try {
            String digits = s.replaceAll("[^0-9]", "");
            return digits.isEmpty() ? 0 : Integer.parseInt(digits);
        } catch (Throwable t) {
            return 0;
        }
    }
}
