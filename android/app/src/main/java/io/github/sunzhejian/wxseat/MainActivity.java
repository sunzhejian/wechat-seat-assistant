package io.github.sunzhejian.wxseat;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ComponentName;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.Switch;
import android.widget.TextView;

public final class MainActivity extends Activity {
    static final String PREFS = "seat_settings";
    static final String AUTO = "auto_confirm";
    static final String INTERVAL = "refresh_ms";
    static final String PAN = "pan_map";
    static final String PAN_SPEED = "pan_speed";
    private static final int[] INTERVALS = {1000, 2000, 3000, 5000, 10000};
    private TextView status;
    private TextView inspection;
    private TextView mapStatus;
    private TextView mailStatus;
    private TextView lastResult;
    private AppUpdates updates;
    private TextView updateStatus;
    private Button install;
    private Button checkUpdates;
    private final Runnable renderUpdate = this::renderUpdate;

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        updates = AppUpdates.get(this);
        SharedPreferences preferences = getSharedPreferences(PREFS, MODE_PRIVATE);
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(Color.rgb(244, 248, 246));
        scroll.setFitsSystemWindows(true);
        LinearLayout panel = new LinearLayout(this);
        panel.setPadding(dp(16), dp(20), dp(16), dp(28));
        panel.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(panel);
        setContentView(scroll);

        TextView title = text("微信选座助手", 26);
        title.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        add(panel, title, 0);
        LinearLayout version = row();
        TextView number = text("Android  v" + updates.version(), 14);
        version.addView(number, weighted(1));
        checkUpdates = action("检查更新", view -> updates.check(true));
        version.addView(checkUpdates);
        add(panel, version, 2);
        updateStatus = text("", 14);
        add(panel, updateStatus, 0);
        install = action("安装更新", view -> updates.install(this));
        add(panel, install, 4);

        LinearLayout access = section(panel, "微信连接");
        status = text("", 15);
        add(access, status, 6);
        LinearLayout actions = row();
        actions.addView(action("无障碍设置", view -> startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))), weighted(1));
        actions.addView(action("检测选座页", view -> {
            if (SeatService.connected()) {
                SeatService.beginInspection();
                showText(inspection, "请切回微信，在自习室列表或座位图顶部查看状态。");
            } else {
                refreshStatus();
                showText(inspection, "服务尚未启动。启用无障碍后再检测。");
            }
        }), weighted(1));
        add(access, actions, 8);
        inspection = text("", 14);
        add(access, inspection, 4);
        lastResult = text("", 15);
        add(access, lastResult, 6);
        mapStatus = text("", 14);
        add(access, mapStatus, 4);

        LinearLayout booking = section(panel, "当日选座");
        add(booking, text("在微信自习室列表点「刷新列表」或「开始等空位」，在座位图点「开始选座」。若没有悬浮按钮，先点「检测选座页」。", 14), 6);
        int stored = preferences.getInt(INTERVAL, 1000);
        int selected = 0;
        for (int i = 0; i < INTERVALS.length; i++) {
            if (INTERVALS[i] == stored) selected = i;
        }
        choice(booking, "刷新间隔", new String[]{"1 秒", "2 秒", "3 秒", "5 秒", "10 秒"}, selected,
                index -> preferences.edit().putInt(INTERVAL, INTERVALS[index]).apply());
        toggle(booking, "当前屏没有空位时下翻", preferences.getBoolean(PAN, true),
                on -> preferences.edit().putBoolean(PAN, on).apply());
        String[] panLabels = SeatLogic.panLabels();
        int storedSpeed = preferences.getInt(PAN_SPEED, 0);
        if (storedSpeed < 0 || storedSpeed >= panLabels.length) storedSpeed = 0;
        choice(booking, "翻屏速度", panLabels, storedSpeed,
                index -> preferences.edit().putInt(PAN_SPEED, index).apply());
        toggle(booking, "找到空位后自动确认", preferences.getBoolean(AUTO, false),
                on -> preferences.edit().putBoolean(AUTO, on).apply());
        add(booking, text("关闭自动确认时只预选。开启前请确认能按时到馆签到。", 14), 2);
        add(booking, action("QQ 邮箱提醒", view -> openMailSettings()), 8);
        mailStatus = text("", 14);
        add(booking, mailStatus, 1);

        LinearLayout seats = section(panel, "位置偏好");
        toggle(seats, "至少 3 个空位时优先安静位置", preferences.getBoolean(SeatPreference.ENABLED, true),
                on -> preferences.edit().putBoolean(SeatPreference.ENABLED, on).apply());
        add(seats, text("助手根据可见座位图识别入口和过道。图外的门可在下方补充。", 14), 4);
        for (SeatPreference.Side side : SeatPreference.Side.values()) {
            choice(seats, side.title, side.slots, preferences.getInt(side.key(), 0),
                    index -> preferences.edit().putInt(side.key(), index).apply());
        }
        LinearLayout versions = section(panel, "版本更新");
        toggle(versions, "打开时自动检查并下载新版", updates.automatic(), updates::automatic);
        add(versions, text("从 GitHub 获取 Android 版本（含预览版）。校验通过后，由你在系统安装界面确认。", 14), 2);
        add(versions, action("打开 GitHub 发布页", view -> AppUpdates.openReleases(this)), 6);
    }

    @Override protected void onStart() {
        super.onStart();
        updates.attach(renderUpdate);
        updates.check(false);
    }

    @Override protected void onStop() {
        updates.detach(renderUpdate);
        super.onStop();
    }

    private void renderUpdate() {
        String version = updates.readyVersion();
        showText(updateStatus, updates.status());
        install.setVisibility(version == null ? View.GONE : View.VISIBLE);
        if (version != null) install.setText(getString(R.string.install_update, version));
        install.setEnabled(!updates.busy());
        checkUpdates.setEnabled(!updates.busy());
    }

    @Override protected void onResume() {
        super.onResume();
        refreshStatus();
        showText(inspection, SeatService.inspectionSummary());
        showText(mapStatus, SeatService.visionSummary());
        showText(lastResult, getSharedPreferences(PREFS, MODE_PRIVATE).getString("last_result", ""));
        refreshMailStatus();
    }

    private void refreshMailStatus() {
        String result = MailAlert.status(this);
        String mode = MailAlert.load(this).enabled() ? "邮件提醒已启用" : "邮件提醒未启用";
        mailStatus.setText(result.isEmpty() ? mode : mode + " · " + result);
    }

    private void openMailSettings() {
        MailAlert.Config initial = MailAlert.load(this);
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(dp(20), dp(10), dp(20), dp(8));
        EditText address = new EditText(this);
        address.setSingleLine(true);
        address.setInputType(android.text.InputType.TYPE_CLASS_TEXT
                | android.text.InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS);
        address.setHint("QQ 邮箱（发件和收件地址相同）");
        address.setText(initial.address());
        add(form, address, 0);
        EditText code = new EditText(this);
        code.setSingleLine(true);
        code.setInputType(android.text.InputType.TYPE_CLASS_TEXT
                | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD);
        code.setHint(initial.encrypted().isEmpty() ? "SMTP 授权码" : "SMTP 授权码（留空沿用）");
        add(form, code, 8);
        CheckBox enabled = new CheckBox(this);
        enabled.setText("预约成功后自动发送邮件");
        enabled.setChecked(initial.enabled());
        add(form, enabled, 9);
        TextView result = text("", 14);
        add(form, result, 6);
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("QQ 邮箱提醒").setView(form).setPositiveButton("保存", null)
                .setNeutralButton("发送测试邮件", null).setNegativeButton("关闭", null).create();
        dialog.show();
        dialog.getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE);
        var saveButton = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
        var testButton = dialog.getButton(AlertDialog.BUTTON_NEUTRAL);
        saveButton.setOnClickListener(view -> {
            if (saveMail(address, code, enabled, result) != null) dialog.dismiss();
        });
        testButton.setOnClickListener(view -> {
            MailAlert.Config saved = saveMail(address, code, enabled, result);
            if (saved == null) return;
            result.setText("正在发送测试邮件…");
            testButton.setEnabled(false);
            MailAlert.test(this, saved, statusText -> {
                result.setText(statusText);
                testButton.setEnabled(true);
                refreshMailStatus();
            });
        });
    }

    private MailAlert.Config saveMail(EditText address, EditText code, CheckBox enabled, TextView result) {
        try {
            MailAlert.Config saved = MailAlert.save(this, address.getText().toString(),
                    code.getText().toString(), enabled.isChecked());
            code.setText("");
            mailStatus.setText(saved.enabled() ? "邮件提醒已启用" : "已保存，自动提醒未启用");
            return saved;
        } catch (IllegalArgumentException error) {
            result.setText(error.getMessage());
        } catch (Exception error) {
            result.setText("无法保存授权码，请检查手机的安全存储是否可用。");
        }
        return null;
    }

    private void refreshStatus() {
        String service = new ComponentName(this, SeatService.class).flattenToString();
        String enabled = Settings.Secure.getString(getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        boolean active = enabled != null && java.util.Arrays.stream(enabled.split(":")).anyMatch(value -> {
            ComponentName name = ComponentName.unflattenFromString(value);
            return name != null && name.flattenToString().equals(service);
        });
        if (SeatService.connected()) {
            status.setText("无障碍服务正在运行。");
        } else {
            status.setText(active ? "系统开关已开，服务暂未连接。可在系统设置中重新开关一次。"
                    : "无障碍未开启。请到系统设置中启用「微信选座助手」。");
        }
    }

    private void showText(TextView view, String value) {
        view.setText(value);
        view.setVisibility(value == null || value.isEmpty() ? View.GONE : View.VISIBLE);
    }

    private LinearLayout section(LinearLayout parent, String title) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(16), dp(15), dp(16), dp(14));
        GradientDrawable surface = new GradientDrawable();
        surface.setColor(Color.WHITE);
        surface.setCornerRadius(dp(16));
        box.setBackground(surface);
        TextView heading = text(title, 19);
        heading.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        add(box, heading, 0);
        add(parent, box, 12);
        return box;
    }

    private LinearLayout row() {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        return row;
    }

    private LinearLayout.LayoutParams weighted(float weight) {
        return new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, weight);
    }

    private Button action(String title, View.OnClickListener listener) {
        Button button = new Button(this);
        button.setText(title);
        button.setAllCaps(false);
        button.setMinHeight(dp(48));
        button.setTextColor(Color.rgb(20, 91, 83));
        button.setBackgroundTintList(android.content.res.ColorStateList.valueOf(Color.rgb(219, 239, 233)));
        button.setOnClickListener(listener);
        return button;
    }

    private void toggle(LinearLayout parent, String label, boolean checked, java.util.function.Consumer<Boolean> save) {
        Switch field = new Switch(this);
        field.setText(label);
        field.setTextSize(16);
        field.setMinHeight(dp(48));
        field.setSwitchPadding(dp(8));
        field.setChecked(checked);
        field.setOnCheckedChangeListener((button, on) -> save.accept(on));
        add(parent, field, 2);
    }

    private void choice(LinearLayout parent, String title, String[] values, int selected,
                        java.util.function.IntConsumer save) {
        LinearLayout line = row();
        line.addView(text(title, 15), weighted(1));
        Spinner field = new Spinner(this);
        ArrayAdapter<String> options = new ArrayAdapter<>(this, android.R.layout.simple_spinner_item, values);
        options.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        field.setAdapter(options);
        field.setMinimumHeight(dp(48));
        field.setContentDescription(title);
        field.setSelection(selected >= 0 && selected < values.length ? selected : 0);
        field.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                save.accept(position);
            }
            @Override public void onNothingSelected(AdapterView<?> parent) {}
        });
        line.addView(field, weighted(1.45f));
        add(parent, line, 2);
    }

    private TextView text(String value, int size) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextColor(Color.rgb(22, 51, 47));
        view.setTextSize(size);
        view.setLineSpacing(dp(3), 1f);
        return view;
    }

    private void add(LinearLayout panel, android.view.View view, int margin) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.topMargin = dp(margin);
        panel.addView(view, params);
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
