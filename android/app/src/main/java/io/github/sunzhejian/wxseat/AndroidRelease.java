package io.github.sunzhejian.wxseat;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.util.Locale;
import java.util.regex.Pattern;

/** GitHub 仓库同时发布桌面和 Android 预览包，按 Android 版本号独立比较。 */
record AndroidRelease(String version, long size, String sha256) {
    static final String REPO = "sunzhejian/wechat-seat-assistant";
    static final String RELEASES = "https://github.com/" + REPO + "/releases";
    static final String FEED = "https://api.github.com/repos/" + REPO + "/releases?per_page=100";
    private static final Pattern VERSION = Pattern.compile("[0-9]{1,8}\\.[0-9]{1,8}\\.[0-9]{1,8}");
    private static final Pattern HASH = Pattern.compile("[a-f0-9]{64}");

    AndroidRelease {
        if (!VERSION.matcher(version).matches() || !HASH.matcher(sha256).matches()
                || size <= 0 || size > 128L * 1024 * 1024) {
            throw new IllegalArgumentException("无效的 Android 发布信息");
        }
    }

    String url() {
        return RELEASES + "/download/v" + version + "/WechatSeatAssistant-v" + version + "-android.apk";
    }

    static int compare(String a, String b) {
        String[] left = a.split("\\."), right = b.split("\\.");
        for (int i = 0; i < 3; i++) {
            int result = Integer.compare(Integer.parseInt(left[i]), Integer.parseInt(right[i]));
            if (result != 0) return result;
        }
        return 0;
    }

    static AndroidRelease latest(String json) throws JSONException, IOException {
        JSONArray releases = new JSONArray(json);
        AndroidRelease best = null;
        for (int i = 0; i < releases.length(); i++) {
            JSONObject release = releases.getJSONObject(i);
            if (release.optBoolean("draft")) continue;
            String tag = release.optString("tag_name");
            if (!tag.startsWith("v") || !VERSION.matcher(tag.substring(1)).matches()) continue;
            String version = tag.substring(1);
            if (best != null && compare(version, best.version) <= 0) continue;
            JSONArray assets = release.optJSONArray("assets");
            if (assets == null) continue;
            for (int j = 0; j < assets.length(); j++) {
                JSONObject asset = assets.getJSONObject(j);
                if (!("WechatSeatAssistant-" + tag + "-android.apk").equals(asset.optString("name"))
                        || !"uploaded".equals(asset.optString("state"))) continue;
                String digest = asset.optString("digest").toLowerCase(Locale.ROOT);
                if (!digest.startsWith("sha256:")) continue;
                AndroidRelease candidate = new AndroidRelease(version, asset.optLong("size"), digest.substring(7));
                if (candidate.url().equals(asset.optString("browser_download_url"))) best = candidate;
            }
        }
        if (best == null) throw new IOException("没有找到带校验信息的 Android 发布包");
        return best;
    }
}
