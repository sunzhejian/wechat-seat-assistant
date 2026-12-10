package io.github.sunzhejian.wxseat;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** GitHub 仓库同时发布桌面和 Android 预览包，按 Android 版本号独立比较。 */
record AndroidRelease(String version, long size, String sha256) {
    static final String REPO = "sunzhejian/wechat-seat-assistant";
    static final String RELEASES = "https://github.com/" + REPO + "/releases";
    static final String FEED = "https://api.github.com/repos/" + REPO + "/releases?per_page=100";
    static final String ATOM_FEED = RELEASES + ".atom";
    private static final Pattern VERSION = Pattern.compile("[0-9]{1,8}\\.[0-9]{1,8}\\.[0-9]{1,8}");
    private static final Pattern HASH = Pattern.compile("[a-f0-9]{64}");
    private static final Pattern ATOM_TAG = Pattern.compile("/releases/tag/v([0-9]{1,8}\\.[0-9]{1,8}\\.[0-9]{1,8})");

    AndroidRelease {
        if (!VERSION.matcher(version).matches() || !HASH.matcher(sha256).matches()
                || size <= 0 || size > 128L * 1024 * 1024) {
            throw new IllegalArgumentException("无效的 Android 发布信息");
        }
    }

    String url() {
        return apkUrl(version);
    }

    static String apkName(String version) {
        return "WechatSeatAssistant-v" + version + "-android.apk";
    }

    static String apkUrl(String version) {
        return RELEASES + "/download/v" + version + "/" + apkName(version);
    }

    static String sumsUrl(String version) {
        return RELEASES + "/download/v" + version + "/SHA256SUMS-v" + version + ".txt";
    }

    static int compare(String a, String b) {
        String[] left = a.split("\\."), right = b.split("\\.");
        for (int i = 0; i < 3; i++) {
            int result = Integer.compare(Integer.parseInt(left[i]), Integer.parseInt(right[i]));
            if (result != 0) return result;
        }
        return 0;
    }

    /** 从 GitHub 网页 Atom 源提取按版本号从高到低排序的发布版本列表（不消耗 api.github.com 限额）。 */
    static List<String> versionsFromAtom(String atomXml) {
        if (atomXml == null || atomXml.isEmpty()) return List.of();
        Set<String> unique = new LinkedHashSet<>();
        Matcher matcher = ATOM_TAG.matcher(atomXml);
        while (matcher.find()) {
            String ver = matcher.group(1);
            if (VERSION.matcher(ver).matches()) unique.add(ver);
        }
        List<String> sorted = new ArrayList<>(unique);
        sorted.sort((a, b) -> compare(b, a));
        return sorted;
    }

    /** 从 SHA256SUMS-vX.Y.Z.txt 中提取对应 Android APK 的 64 位 SHA-256（兼容 UTF-8 BOM）。 */
    static String sha256FromSums(String sumsText, String version) {
        if (sumsText == null || !VERSION.matcher(version).matches()) return null;
        String target = apkName(version);
        for (String rawLine : sumsText.split("\\R")) {
            String line = rawLine.replace("\uFEFF", "").trim();
            if (line.isEmpty()) continue;
            String[] parts = line.split("\\s+");
            if (parts.length < 2) continue;
            String hash = parts[0].toLowerCase(Locale.ROOT);
            String file = parts[parts.length - 1];
            if (file.startsWith("*")) file = file.substring(1);
            if (target.equals(file) && HASH.matcher(hash).matches()) return hash;
        }
        return null;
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
                if (!apkName(version).equals(asset.optString("name"))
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
