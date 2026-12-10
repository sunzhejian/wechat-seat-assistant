package io.github.sunzhejian.wxseat;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;

import org.json.JSONException;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.List;
import java.util.Set;

final class UpdateStore {
    private static final Set<String> HOSTS = Set.of("api.github.com", "github.com",
            "release-assets.githubusercontent.com", "objects.githubusercontent.com");
    private final Context app;
    private final File directory;
    private final SharedPreferences saved;
    private final PackageInfo installed;

    UpdateStore(Context context) {
        app = context.getApplicationContext();
        directory = new File(app.getCacheDir(), "updates");
        saved = app.getSharedPreferences("updates", Context.MODE_PRIVATE);
        try {
            installed = app.getPackageManager().getPackageInfo(app.getPackageName(), PackageManager.GET_SIGNING_CERTIFICATES);
        } catch (PackageManager.NameNotFoundException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    String version() { return installed.versionName; }
    File file(AndroidRelease release) { return new File(directory, release.sha256() + ".apk"); }

    boolean automatic() { return saved.getBoolean("automatic", true); }
    void automatic(boolean on) { saved.edit().putBoolean("automatic", on).apply(); }

    AndroidRelease cached() {
        try {
            AndroidRelease release = new AndroidRelease(saved.getString("version", ""),
                    saved.getLong("size", 0), saved.getString("sha", ""));
            verify(file(release), release);
            return release;
        } catch (IllegalArgumentException | IOException | SecurityException ignored) {
            return null;
        }
    }

    void clean(AndroidRelease keep) {
        File[] files = directory.listFiles();
        if (files == null) return;
        for (File item : files) {
            if (keep == null || !item.equals(file(keep))) item.delete();
        }
    }

    AndroidRelease latest() throws IOException, JSONException {
        try {
            return latestFromApi();
        } catch (IOException apiError) {
            String msg = apiError.getMessage();
            // 共享代理或校园网出口容易触发 api.github.com 匿名 60次/小时 403/429 限频，自动回退到 github.com 网页源。
            if (msg != null && (msg.equals("GitHub HTTP 403") || msg.equals("GitHub HTTP 429"))) {
                return latestFromAtomFallback();
            }
            throw apiError;
        }
    }

    private AndroidRelease latestFromApi() throws IOException, JSONException {
        String etag = saved.getString("feed_etag", "");
        String cachedJson = saved.getString("feed_json", "");
        HttpURLConnection connection = open(AndroidRelease.FEED, "GET",
                cachedJson.isEmpty() ? null : etag);
        try {
            int status = connection.getResponseCode();
            if (status == 304 && !cachedJson.isEmpty()) {
                return AndroidRelease.latest(cachedJson);
            }
            String body = readText(connection, 4 * 1024 * 1024);
            AndroidRelease latest = AndroidRelease.latest(body);
            String nextEtag = connection.getHeaderField("ETag");
            if (nextEtag != null && !nextEtag.isEmpty()) {
                saved.edit().putString("feed_etag", nextEtag).putString("feed_json", body).apply();
            }
            return latest;
        } finally {
            connection.disconnect();
        }
    }

    private AndroidRelease latestFromAtomFallback() throws IOException {
        String atom = fetchText(AndroidRelease.ATOM_FEED, 1024 * 1024);
        List<String> versions = AndroidRelease.versionsFromAtom(atom);
        int checked = 0;
        for (String version : versions) {
            if (checked++ >= 6) break;
            try {
                String sums = fetchText(AndroidRelease.sumsUrl(version), 64 * 1024);
                String sha256 = AndroidRelease.sha256FromSums(sums, version);
                if (sha256 == null) continue;
                long size = fetchContentLength(AndroidRelease.apkUrl(version));
                if (size > 0) {
                    return new AndroidRelease(version, size, sha256);
                }
            } catch (IOException | IllegalArgumentException ignored) {
                // 跳过仅含桌面包的发布，继续检查前一个带 Android APK 的版本。
            }
        }
        throw new IOException("没有找到带校验信息的 Android 发布包");
    }

    private static String fetchText(String url, int maxBytes) throws IOException {
        HttpURLConnection connection = open(url, "GET", null);
        try {
            return readText(connection, maxBytes);
        } finally {
            connection.disconnect();
        }
    }

    private static long fetchContentLength(String url) throws IOException {
        HttpURLConnection connection = open(url, "HEAD", null);
        try {
            long len = connection.getContentLengthLong();
            if (len <= 0) {
                String header = connection.getHeaderField("Content-Length");
                if (header != null) len = Long.parseLong(header.trim());
            }
            return len;
        } catch (NumberFormatException bad) {
            return -1;
        } finally {
            connection.disconnect();
        }
    }

    private static String readText(HttpURLConnection connection, int maxBytes) throws IOException {
        try (InputStream in = connection.getInputStream(); ByteArrayOutputStream bytes = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192];
            int n;
            while ((n = in.read(buffer)) != -1) {
                if (bytes.size() + n > maxBytes) throw new IOException("发布列表太大");
                bytes.write(buffer, 0, n);
            }
            return bytes.toString(StandardCharsets.UTF_8.name());
        }
    }

    void download(AndroidRelease release) throws IOException {
        if (!directory.isDirectory() && !directory.mkdirs()) throw new IOException("无法写入更新目录");
        File part = new File(directory, "incoming.apk");
        HttpURLConnection connection = open(release.url(), "GET", null);
        try {
            try (InputStream in = connection.getInputStream(); FileOutputStream out = new FileOutputStream(part)) {
                byte[] buffer = new byte[32768];
                long total = 0;
                int n;
                while ((n = in.read(buffer)) != -1) {
                    total += n;
                    if (total > release.size()) throw new SecurityException("安装包大小不匹配");
                    out.write(buffer, 0, n);
                }
                out.getFD().sync();
            }
            verify(part, release);
            Files.move(part.toPath(), file(release).toPath(), StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
            saved.edit().putString("version", release.version()).putString("sha", release.sha256())
                    .putLong("size", release.size()).apply();
            clean(release);
        } finally {
            connection.disconnect();
            part.delete();
        }
    }

    void verify(File apk, AndroidRelease release) throws IOException {
        if (!apk.isFile() || apk.length() != release.size() || !release.sha256().equals(digest(apk))) {
            throw new SecurityException("安装包校验失败");
        }
        PackageInfo candidate = app.getPackageManager().getPackageArchiveInfo(
                apk.getAbsolutePath(), PackageManager.GET_SIGNING_CERTIFICATES);
        if (candidate == null || !installed.packageName.equals(candidate.packageName)
                || !release.version().equals(candidate.versionName)
                || candidate.getLongVersionCode() <= installed.getLongVersionCode()
                || AndroidRelease.compare(release.version(), version()) <= 0) {
            throw new SecurityException("安装包的应用或版本不匹配");
        }
        if (installed.signingInfo == null || candidate.signingInfo == null) {
            throw new SecurityException("无法读取应用签名");
        }
        Signature[] current = installed.signingInfo.getApkContentsSigners();
        Signature[] incoming = candidate.signingInfo.getApkContentsSigners();
        if (current == null || current.length == 0 || !Arrays.equals(current, incoming)) {
            throw new SecurityException("安装包签名不匹配");
        }
    }

    private static String digest(File apk) throws IOException {
        MessageDigest sha;
        try {
            sha = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
        try (InputStream input = new FileInputStream(apk)) {
            byte[] buffer = new byte[32768];
            int n;
            while ((n = input.read(buffer)) != -1) sha.update(buffer, 0, n);
        }
        StringBuilder result = new StringBuilder(64);
        for (byte b : sha.digest()) {
            result.append(Character.forDigit((b >>> 4) & 15, 16));
            result.append(Character.forDigit(b & 15, 16));
        }
        return result.toString();
    }

    private static HttpURLConnection open(String url, String method, String ifNoneMatch) throws IOException {
        URL next = new URL(url);
        for (int i = 0; i <= 5; i++) {
            if (!"https".equals(next.getProtocol()) || !HOSTS.contains(next.getHost())
                    || next.getUserInfo() != null || (next.getPort() != -1 && next.getPort() != 443)) {
                throw new IOException("更新地址无效");
            }
            HttpURLConnection connection = (HttpURLConnection) next.openConnection();
            connection.setRequestMethod(method);
            connection.setInstanceFollowRedirects(false);
            connection.setUseCaches(false);
            connection.setConnectTimeout(9000);
            connection.setReadTimeout(15000);
            connection.setRequestProperty("User-Agent", "WechatSeatAssistant-Android");
            if ("api.github.com".equals(next.getHost())) {
                connection.setRequestProperty("Accept", "application/vnd.github+json");
                if (ifNoneMatch != null && !ifNoneMatch.isEmpty()) {
                    connection.setRequestProperty("If-None-Match", ifNoneMatch);
                }
            }
            try {
                int status = connection.getResponseCode();
                if (status == 200 || status == 304) return connection;
                String location = connection.getHeaderField("Location");
                if (status < 300 || status >= 400 || location == null) {
                    throw new IOException("GitHub HTTP " + status);
                }
                next = new URL(next, location);
            } catch (IOException error) {
                connection.disconnect();
                throw error;
            }
            connection.disconnect();
        }
        throw new IOException("更新地址重定向过多");
    }
}
