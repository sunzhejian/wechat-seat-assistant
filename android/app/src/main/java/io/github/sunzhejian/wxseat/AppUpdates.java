package io.github.sunzhejian.wxseat;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.widget.Toast;

import androidx.core.content.FileProvider;

import java.io.File;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import javax.net.ssl.SSLException;

/** Keep one download across activity recreation. Only the foreground user can start installation. */
final class AppUpdates {
    private static final long CHECK_INTERVAL = 30 * 60_000L;
    private static AppUpdates instance;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final UpdateStore store;
    private Runnable listener;
    private AndroidRelease ready;
    private long nextCheck;
    private boolean busy;
    private boolean restored;
    private String status = "";

    static AppUpdates get(Context context) {
        if (instance == null) instance = new AppUpdates(context);
        return instance;
    }

    private AppUpdates(Context context) {
        store = new UpdateStore(context);
    }

    String version() { return store.version(); }
    boolean automatic() { return store.automatic(); }
    boolean busy() { return busy; }
    String status() { return status; }
    String readyVersion() { return ready == null ? null : ready.version(); }

    void attach(Runnable changed) {
        listener = changed;
        changed.run();
    }

    void detach(Runnable changed) {
        if (listener == changed) listener = null;
    }

    void automatic(boolean on) {
        store.automatic(on);
        if (on) check(true);
    }

    private void display(String message, boolean working) {
        status = message;
        busy = working;
        if (listener != null) listener.run();
    }

    void check(boolean manual) {
        if (busy) return;
        boolean network = manual || (automatic() && SystemClock.elapsedRealtime() >= nextCheck);
        if (restored && !network) return;
        display(network ? "正在检查 Android 更新…" : "正在读取已下载的更新…", true);
        worker.execute(() -> {
            AndroidRelease local = store.cached();
            store.clean(local);
            String message = local == null ? "" : "更新包已校验，可安装。";
            boolean checked = false;
            if (network) {
                try {
                    AndroidRelease latest = store.latest();
                    if (AndroidRelease.compare(latest.version(), store.version()) <= 0) {
                        message = "已是最新的 Android 版本。";
                    } else {
                        if (!latest.equals(local)) {
                            main.post(() -> display("正在下载并校验 v" + latest.version() + "…", true));
                            store.download(latest);
                            local = latest;
                        }
                        message = "新版已下载，文件和签名校验通过。";
                    }
                    checked = true;
                } catch (SecurityException invalid) {
                    message = "更新校验未通过，请重新检查或查看发布页。";
                } catch (UnknownHostException unavailable) {
                    message = "暂时无法连接 GitHub，请检查网络后重试。";
                } catch (SocketTimeoutException unavailable) {
                    message = "连接 GitHub 超时，请稍后重试或打开发布页。";
                } catch (SSLException unavailable) {
                    message = "无法验证 GitHub 的安全连接，请检查网络和系统时间。";
                } catch (Exception unavailable) {
                    String detail = unavailable.getMessage();
                    String reason;
                    if ("GitHub HTTP 403".equals(detail) || "GitHub HTTP 429".equals(detail)) {
                        reason = "GitHub 请求受限（" + detail + "）";
                    } else if (detail != null && detail.matches("GitHub HTTP [0-9]{3}")) {
                        reason = detail;
                    } else {
                        reason = "暂时无法获取更新";
                    }
                    message = reason + "，可稍后重试或打开发布页。";
                    android.util.Log.w("AppUpdates", unavailable.getClass().getSimpleName());
                }
            }
            AndroidRelease verified = local;
            String result = message;
            boolean success = checked;
            main.post(() -> {
                ready = verified;
                restored = true;
                if (network) nextCheck = SystemClock.elapsedRealtime() + (success ? CHECK_INTERVAL : 60_000);
                display(result, false);
            });
        });
    }

    void install(Activity activity) {
        if (busy || ready == null) return;
        if (!activity.getPackageManager().canRequestPackageInstalls()) {
            display("请在系统页面允许此来源安装应用，然后返回点「安装更新」。", false);
            open(activity, new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:" + activity.getPackageName())));
            return;
        }
        AndroidRelease target = ready;
        File apk = store.file(target);
        display("正在核对安装包…", true);
        worker.execute(() -> {
            try {
                store.verify(apk, target);
            } catch (Exception invalid) {
                main.post(() -> {
                    ready = null;
                    display("安装包已失效，请重新检查更新。", false);
                });
                return;
            }
            main.post(() -> {
                display("更新包已就绪，请在系统安装界面确认。", false);
                if (activity.isFinishing() || activity.isDestroyed() || !activity.hasWindowFocus()) return;
                Uri uri = FileProvider.getUriForFile(activity, activity.getPackageName() + ".updates", apk);
                Intent intent = new Intent(Intent.ACTION_VIEW)
                        .setDataAndType(uri, "application/vnd.android.package-archive")
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                intent.setClipData(ClipData.newRawUri("APK", uri));
                open(activity, intent);
            });
        });
    }

    static void openReleases(Activity activity) {
        open(activity, new Intent(Intent.ACTION_VIEW, Uri.parse(AndroidRelease.RELEASES)));
    }

    private static void open(Activity activity, Intent intent) {
        try {
            activity.startActivity(intent);
        } catch (ActivityNotFoundException | SecurityException unavailable) {
            Toast.makeText(activity, "系统无法打开此页面，请从项目发布页手动更新。", Toast.LENGTH_LONG).show();
        }
    }
}
