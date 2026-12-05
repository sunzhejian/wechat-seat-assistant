package io.github.sunzhejian.wxseat;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

final class MailAlert {
    private static final String PREF = "mail_alert";
    private static final String ALIAS = "wxseat.smtp.qq.v1";
    private static final ExecutorService EXECUTOR = Executors.newSingleThreadExecutor();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    record Config(String address, String encrypted, String iv, boolean enabled) {}

    static Config load(Context context) {
        SharedPreferences settings = settings(context);
        return new Config(settings.getString("address", ""), settings.getString("encrypted", ""),
                settings.getString("iv", ""), settings.getBoolean("enabled", false));
    }

    static Config save(Context context, String address, String input, boolean enabled) throws Exception {
        address = address.trim().toLowerCase(Locale.ROOT);
        String code = input.replaceAll("\\s+", "");
        if (!address.isEmpty() && !SmtpSubmit.QQ.matcher(address).matches()) {
            throw new IllegalArgumentException("请填写正确的 QQ 邮箱地址。");
        }
        Config previous = load(context);
        String data = address.equals(previous.address) ? previous.encrypted : "";
        String iv = address.equals(previous.address) ? previous.iv : "";
        if (!code.isEmpty()) {
            if (address.isEmpty()) throw new IllegalArgumentException("请先填写 QQ 邮箱地址。");
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key());
            cipher.updateAAD(address.getBytes(StandardCharsets.UTF_8));
            data = Base64.encodeToString(cipher.doFinal(code.getBytes(StandardCharsets.UTF_8)), Base64.NO_WRAP);
            iv = Base64.encodeToString(cipher.getIV(), Base64.NO_WRAP);
        }
        if (enabled && (address.isEmpty() || data.isEmpty() || iv.isEmpty())) {
            throw new IllegalArgumentException("启用提醒前，请填写 QQ 邮箱和 SMTP 授权码。");
        }
        settings(context).edit().putString("address", address).putString("encrypted", data)
                .putString("iv", iv).putBoolean("enabled", enabled).apply();
        return new Config(address, data, iv, enabled);
    }

    private static synchronized SecretKey key() throws Exception {
        KeyStore store = KeyStore.getInstance("AndroidKeyStore");
        store.load(null);
        if (store.getKey(ALIAS, null) instanceof SecretKey existing) return existing;
        KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        generator.init(new KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setKeySize(256).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build());
        return generator.generateKey();
    }

    private static String code(Config config) throws Exception {
        if (!SmtpSubmit.QQ.matcher(config.address).matches() || config.encrypted.isEmpty() || config.iv.isEmpty()) {
            throw new IllegalArgumentException("请先保存邮箱和 SMTP 授权码。");
        }
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key(), new GCMParameterSpec(128, Base64.decode(config.iv, Base64.NO_WRAP)));
            cipher.updateAAD(config.address.getBytes(StandardCharsets.UTF_8));
            return new String(cipher.doFinal(Base64.decode(config.encrypted, Base64.NO_WRAP)), StandardCharsets.UTF_8);
        } catch (Exception error) {
            throw new IllegalArgumentException("无法读取保存的授权码，请重新输入。");
        }
    }

    static void booked(Context context, String room, String seat) {
        Config config = load(context);
        if (!config.enabled) return;
        String place = room.isEmpty() ? "请查看微信选座页" : room;
        String now = ZonedDateTime.now(ZoneOffset.ofHours(8)).format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
        dispatch(context, config, "图书馆座位预约成功 · " + place + " " + seat + " 号",
                "预约成功。\n\n自习室：" + place + "\n座号：" + seat + " 号\n提醒时间：" + now
                + "（北京时间）\n\n请以微信选座页展示的签到截止时间为准，按时到馆签到。", null);
    }

    static void test(Context context, Config config, Consumer<String> completed) {
        dispatch(context, config, "微信选座助手测试邮件", "邮箱提醒已连通。本邮件没有进行任何选座或预约。", completed);
    }

    private static void dispatch(Context context, Config config, String subject, String body, Consumer<String> completed) {
        Context app = context.getApplicationContext();
        EXECUTOR.execute(() -> {
            String result;
            try {
                SmtpSubmit.send(config.address, code(config), subject, body);
                result = "QQ 邮箱已接受提醒邮件。";
            } catch (SmtpSubmit.AuthenticationFailed error) {
                result = "QQ 邮箱拒绝认证，请检查 SMTP 服务和授权码。";
            } catch (IllegalArgumentException error) {
                result = error.getMessage();
            } catch (Exception error) {
                result = "邮件发送失败，请检查网络或 QQ 邮箱发送状态。";
            }
            String status = result;
            settings(app).edit().putString("status", status).apply();
            if (completed != null) MAIN.post(() -> completed.accept(status));
        });
    }

    static String status(Context context) { return settings(context).getString("status", ""); }

    private static SharedPreferences settings(Context context) {
        return context.getSharedPreferences(PREF, Context.MODE_PRIVATE);
    }

    private MailAlert() {}
}
