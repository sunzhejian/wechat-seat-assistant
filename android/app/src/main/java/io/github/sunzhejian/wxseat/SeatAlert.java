package io.github.sunzhejian.wxseat;

import android.content.Context;
import android.media.AudioManager;
import android.media.ToneGenerator;
import android.os.VibrationEffect;
import android.os.Vibrator;

/** 预选或预约成功时的本机震动与短促提示音，避免手机放桌面错过签到确认。 */
final class SeatAlert {
    static void notifyFound(Context context, boolean enabled) {
        if (!enabled || context == null) return;
        try {
            Vibrator vibrator = context.getSystemService(Vibrator.class);
            if (vibrator != null && vibrator.hasVibrator()) {
                vibrator.vibrate(VibrationEffect.createWaveform(new long[]{0, 140, 80, 180}, -1));
            }
        } catch (RuntimeException ignored) {
            // 某些设备可能禁用震动器，忽略异常不影响主流程。
        }
        try {
            ToneGenerator tone = new ToneGenerator(AudioManager.STREAM_NOTIFICATION, 85);
            tone.startTone(ToneGenerator.TONE_PROP_BEEP2, 260);
            new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(tone::release, 450);
        } catch (RuntimeException ignored) {
            // 音频焦点不可用或静音模式下跳过提示音。
        }
    }

    private SeatAlert() {}
}
