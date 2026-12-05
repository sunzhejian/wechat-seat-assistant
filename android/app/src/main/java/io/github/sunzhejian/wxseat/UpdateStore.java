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
        HttpURLConnection connection = open(AndroidRelease.FEED);
        try (InputStream in = connection.getInputStream(); ByteArrayOutputStream bytes = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192];
            int n;
            while ((n = in.read(buffer)) != -1) {
                if (bytes.size() + n > 4 * 1024 * 1024) throw new IOException("发布列表太大");
                bytes.write(buffer, 0, n);
            }
            return AndroidRelease.latest(bytes.toString(StandardCharsets.UTF_8.name()));
        } finally {
            connection.disconnect();
        }
    }

    void download(AndroidRelease release) throws IOException {
        if (!directory.isDirectory() && !directory.mkdirs()) throw new IOException("无法写入更新目录");
        File part = new File(directory, "incoming.apk");
        HttpURLConnection connection = open(release.url());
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

    private static HttpURLConnection open(String url) throws IOException {
        URL next = new URL(url);
        for (int i = 0; i <= 5; i++) {
            if (!"https".equals(next.getProtocol()) || !HOSTS.contains(next.getHost())
                    || next.getUserInfo() != null || (next.getPort() != -1 && next.getPort() != 443)) {
                throw new IOException("更新地址无效");
            }
            HttpURLConnection connection = (HttpURLConnection) next.openConnection();
            connection.setInstanceFollowRedirects(false);
            connection.setUseCaches(false);
            connection.setConnectTimeout(9000);
            connection.setReadTimeout(15000);
            connection.setRequestProperty("User-Agent", "WechatSeatAssistant-Android");
            try {
                int status = connection.getResponseCode();
                if (status == 200) return connection;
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
