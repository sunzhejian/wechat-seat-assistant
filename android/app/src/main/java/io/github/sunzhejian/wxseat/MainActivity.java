package io.github.sunzhejian.wxseat;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ComponentName;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Bundle;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowManager;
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
    static final String KEEP_AWAKE = "keep_awake";
    static final String ALERT_SOUND = "alert_sound";

    private static final int[] INTERVALS = {1000, 2000, 3000, 5000, 10000};
    private static final int BG_PAGE = Color.rgb(241, 246, 244);
    private static final int BG_CARD = Color.WHITE;
    private static final int BG_INSET = Color.rgb(245, 249, 247);
    private static final int BORDER_CARD = Color.rgb(223, 234, 229);
    private static final int BORDER_INSET = Color.rgb(220, 232, 227);
    private static final int DIVIDER = Color.rgb(234, 241, 238);
    private static final int BRAND_PRIMARY = Color.rgb(20, 108, 96);
    private static final int BRAND_SOFT = Color.rgb(228, 242, 238);
    private static final int BRAND_SOFT_BORDER = Color.rgb(200, 226, 218);
    private static final int TEXT_PRIMARY = Color.rgb(19, 46, 42);
    private static final int TEXT_MUTED = Color.rgb(86, 112, 107);
    private static final int OK_BG = Color.rgb(227, 246, 238);
    private static final int OK_BORDER = Color.rgb(189, 232, 214);
    private static final int OK_TEXT = Color.rgb(15, 110, 79);
    private static final int WARN_BG = Color.rgb(254, 243, 199);
    private static final int WARN_BORDER = Color.rgb(253, 230, 138);
    private static final int WARN_TEXT = Color.rgb(146, 64, 14);
    private static final int ERR_BG = Color.rgb(254, 244, 236);
    private static final int ERR_BORDER = Color.rgb(247, 215, 190);
    private static final int ERR_TEXT = Color.rgb(154, 74, 18);

    private TextView status;
    private TextView statusBadge;
    private Button accessibilityButton;
    private Button inspectButton;
    private LinearLayout statusBox;
    private TextView inspection;
    private TextView mapStatus;
    private TextView mailStatus;
    private TextView lastResult;
    private AppUpdates updates;
    private TextView updateStatus;
    private Button install;
    private Button checkUpdates;
    private final Runnable renderUpdate = this::renderUpdate;
    private final Runnable checkConnection = this::refreshStatus;

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        updates = AppUpdates.get(this);
        SharedPreferences preferences = getSharedPreferences(PREFS, MODE_PRIVATE);

        getWindow().setDecorFitsSystemWindows(false);
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(BG_PAGE);
        scroll.setOnApplyWindowInsetsListener((view, insets) -> {
            var bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout()
                    | WindowInsets.Type.ime());
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom);
            return insets;
        });

        LinearLayout panel = new LinearLayout(this);
        int gutter = dp(getResources().getConfiguration().screenWidthDp < 360 ? 10 : 16);
        panel.setPadding(gutter, dp(14), gutter, dp(28));
        panel.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(panel);
        scroll.addOnLayoutChangeListener((v, l, t, r, b, oldL, oldT, oldR, oldB) -> {
            int padding = Math.max(gutter, (v.getWidth() - v.getPaddingLeft() - v.getPaddingRight() - dp(600)) / 2);
            if (padding != panel.getPaddingLeft()) panel.setPadding(padding, dp(14), padding, dp(28));
        });
        setContentView(scroll);

        // 顶部概览卡片：标题、版本徽章、实时运行状态与更新入口
        LinearLayout hero = card(panel, 0);
        TextView title = text("微信选座助手", 22);
        title.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        TextView versionBadge = pill("v" + updates.version(), BRAND_SOFT, BRAND_SOFT_BORDER, BRAND_PRIMARY);
        add(hero, pair(title, versionBadge, PairStyle.TITLE), 0);
        statusBadge = pill("● 无障碍未开启", WARN_BG, WARN_BORDER, WARN_TEXT);
        checkUpdates = compactButton("检查更新", view -> updates.check(true));
        add(hero, pair(statusBadge, checkUpdates, PairStyle.STATUS), 8);

        updateStatus = text("", 13.5f);
        updateStatus.setPadding(dp(12), dp(9), dp(12), dp(9));
        updateStatus.setBackground(roundedBox(BG_INSET, BORDER_INSET, 12));
        add(hero, updateStatus, 10);

        install = action("安装更新", true, view -> updates.install(this));
        add(hero, install, 10);

        // 微信连接与状态卡片
        LinearLayout access = section(panel, "微信连接");
        status = mutedText("", 14);
        add(access, status, 6);

        accessibilityButton = action("无障碍设置", true,
                view -> startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)));

        inspectButton = action("检测选座页", false, view -> {
            if (SeatService.connected()) {
                SeatService.beginInspection();
                showText(inspection, "请切回微信，在自习室列表或座位图顶部查看悬浮胶囊。");
            } else {
                refreshStatus();
                showText(inspection, "服务尚未启动，请先在无障碍设置中启用「微信选座助手」。");
            }
            refreshStatusBoxVisibility();
        });
        add(access, pair(accessibilityButton, inspectButton, PairStyle.ACTIONS), 12);

        statusBox = new LinearLayout(this);
        statusBox.setOrientation(LinearLayout.VERTICAL);
        statusBox.setPadding(dp(12), dp(10), dp(12), dp(10));
        statusBox.setBackground(roundedBox(BG_INSET, BORDER_INSET, 12));
        inspection = text("", 13.5f);
        lastResult = text("", 13.5f);
        mapStatus = mutedText("", 13);
        add(statusBox, inspection, 0);
        add(statusBox, lastResult, 4);
        add(statusBox, mapStatus, 4);
        add(access, statusBox, 12);

        // 当日选座与抢座策略卡片
        LinearLayout booking = section(panel, "当日选座");
        add(booking, mutedText(
                "在微信列表等多个房间，或进入座位图只等当前房间。悬浮按钮显示「视觉」时，助手会在手机上识别画面。",
                13.5f), 6);
        divider(booking);

        int stored = preferences.getInt(INTERVAL, 1000);
        int selected = 0;
        for (int i = 0; i < INTERVALS.length; i++) {
            if (INTERVALS[i] == stored) selected = i;
        }
        choice(booking, "刷新间隔", new String[]{"1 秒", "2 秒", "3 秒", "5 秒", "10 秒"}, selected,
                index -> preferences.edit().putInt(INTERVAL, INTERVALS[index]).apply());
        divider(booking);

        toggle(booking, "本屏无空位时下翻", preferences.getBoolean(PAN, true),
                on -> preferences.edit().putBoolean(PAN, on).apply());
        divider(booking);

        String[] panLabels = SeatLogic.panLabels();
        int storedSpeed = preferences.getInt(PAN_SPEED, 0);
        if (storedSpeed < 0 || storedSpeed >= panLabels.length) storedSpeed = 0;
        choice(booking, "翻屏速度", panLabels, storedSpeed,
                index -> preferences.edit().putInt(PAN_SPEED, index).apply());
        add(booking, mutedText("稳健防漏步幅更小、低惯性滑屏，减少翻过中间空位。", 12.5f), 2);
        divider(booking);

        toggle(booking, "等座时保持屏幕常亮", preferences.getBoolean(KEEP_AWAKE, true),
                on -> preferences.edit().putBoolean(KEEP_AWAKE, on).apply());
        add(booking, mutedText("等座或选座时防止息屏锁屏中断，停止后自动恢复。", 12.5f), 2);
        divider(booking);

        toggle(booking, "预选或预约成功时提醒", preferences.getBoolean(ALERT_SOUND, true),
                on -> preferences.edit().putBoolean(ALERT_SOUND, on).apply());
        add(booking, mutedText("用振动和提示音提醒你查看微信。", 12.5f), 2);
        divider(booking);

        toggle(booking, "找到空位后自动确认", preferences.getBoolean(AUTO, false),
                on -> preferences.edit().putBoolean(AUTO, on).apply());
        add(booking, mutedText("默认仅预选。自动确认前请确保能按时签到。视觉模式读不清房间或预选座号时，需手动确认。", 12.5f), 2);
        divider(booking);

        add(booking, action("QQ 邮箱提醒", false, view -> openMailSettings()), 10);
        mailStatus = mutedText("", 13);
        add(booking, mailStatus, 6);

        // 位置偏好卡片
        LinearLayout seats = section(panel, "位置偏好");
        toggle(seats, "至少 3 个空位时优先安静位置", preferences.getBoolean(SeatPreference.ENABLED, true),
                on -> preferences.edit().putBoolean(SeatPreference.ENABLED, on).apply());
        add(seats, mutedText("助手根据可见座位图自动识别入口和过道，图外大门可在下方补充。", 13), 2);
        for (SeatPreference.Side side : SeatPreference.Side.values()) {
            divider(seats);
            choice(seats, side.title, side.slots, preferences.getInt(side.key(), 0),
                    index -> preferences.edit().putInt(side.key(), index).apply());
        }

        // 版本更新卡片
        LinearLayout versions = section(panel, "版本更新");
        toggle(versions, "打开时自动检查并下载新版", updates.automatic(), updates::automatic);
        add(versions, mutedText(
                "自动获取 GitHub 正式版与预览版，限流时自动回退备用源；安装包经 SHA-256 与签名双校验，并由你在系统界面确认。",
                13), 2);
        add(versions, action("打开 GitHub 发布页", false, view -> AppUpdates.openReleases(this)), 12);
    }

    @Override protected void onStart() {
        super.onStart();
        updates.attach(renderUpdate);
        updates.check(false);
    }

    @Override protected void onStop() {
        updates.detach(renderUpdate);
        status.removeCallbacks(checkConnection);
        super.onStop();
    }

    private void renderUpdate() {
        String version = updates.readyVersion();
        String msg = updates.status();
        showText(updateStatus, msg);
        if (msg != null && !msg.isEmpty()) {
            if (msg.contains("无法") || msg.contains("受限") || msg.contains("超时")
                    || msg.contains("失效") || msg.contains("未通过") || msg.contains("HTTP")) {
                updateStatus.setBackground(roundedBox(ERR_BG, ERR_BORDER, 12));
                updateStatus.setTextColor(ERR_TEXT);
            } else if (msg.contains("最新") || msg.contains("已下载") || msg.contains("已校验")
                    || msg.contains("已就绪")) {
                updateStatus.setBackground(roundedBox(OK_BG, OK_BORDER, 12));
                updateStatus.setTextColor(OK_TEXT);
            } else {
                updateStatus.setBackground(roundedBox(BG_INSET, BORDER_INSET, 12));
                updateStatus.setTextColor(TEXT_MUTED);
            }
        }
        install.setVisibility(version == null ? View.GONE : View.VISIBLE);
        if (version != null) install.setText(getString(R.string.install_update, version));
        install.setEnabled(!updates.busy());
        checkUpdates.setEnabled(!updates.busy());
        checkUpdates.setAlpha(updates.busy() ? 0.55f : 1f);
    }

    @Override protected void onResume() {
        super.onResume();
        refreshStatus();
        status.postDelayed(checkConnection, 1800);
        showText(inspection, SeatService.inspectionSummary());
        showText(mapStatus, SeatService.visionSummary());
        showText(lastResult, getSharedPreferences(PREFS, MODE_PRIVATE).getString("last_result", ""));
        refreshStatusBoxVisibility();
        refreshMailStatus();
    }

    private void refreshStatusBoxVisibility() {
        boolean visible = inspection.getVisibility() == View.VISIBLE
                || lastResult.getVisibility() == View.VISIBLE
                || mapStatus.getVisibility() == View.VISIBLE;
        statusBox.setVisibility(visible ? View.VISIBLE : View.GONE);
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
        form.setPadding(dp(20), dp(12), dp(20), dp(8));
        EditText address = new EditText(this);
        address.setSingleLine(true);
        address.setInputType(android.text.InputType.TYPE_CLASS_TEXT
                | android.text.InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS);
        address.setHint("QQ 邮箱");
        address.setText(initial.address());
        add(form, address, 0);
        EditText code = new EditText(this);
        code.setSingleLine(true);
        code.setInputType(android.text.InputType.TYPE_CLASS_TEXT
                | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD);
        code.setHint("SMTP 授权码");
        add(form, code, 8);
        if (!initial.encrypted().isEmpty()) add(form, mutedText("授权码留空可沿用原设置。", 13), 4);
        CheckBox enabled = new CheckBox(this);
        enabled.setText("预约成功后自动发送邮件");
        enabled.setMinHeight(dp(48));
        enabled.setChecked(initial.enabled());
        add(form, enabled, 9);
        Button testButton = action("保存并发送测试邮件", false, null);
        add(form, testButton, 8);
        TextView result = mutedText("", 13.5f);
        result.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        add(form, result, 6);
        ScrollView content = new ScrollView(this);
        content.addView(form);
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("QQ 邮箱提醒").setView(content).setPositiveButton("保存", null)
                .setNegativeButton("关闭", null).create();
        if (dialog.getWindow() != null) {
            dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
            dialog.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        }
        dialog.show();
        var saveButton = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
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
        boolean running = SeatService.connected();
        if (running) {
            stylePill(statusBadge, "● 服务运行中", OK_BG, OK_BORDER, OK_TEXT);
            status.setText("无障碍服务已连接，切到微信选座页即可自动显示顶部悬浮胶囊。");
        } else if (active) {
            stylePill(statusBadge, "● 等待重连", WARN_BG, WARN_BORDER, WARN_TEXT);
            status.setText("系统无障碍开关已开，但服务暂未连接。可在无障碍设置中重新开关一次。");
        } else {
            stylePill(statusBadge, "● 无障碍未开启", WARN_BG, WARN_BORDER, WARN_TEXT);
            status.setText("尚未开启无障碍服务。请点下方「无障碍设置」启用「微信选座助手」。");
        }
        styleActionButton(accessibilityButton, !running);
        styleActionButton(inspectButton, running);
    }

    private void showText(TextView view, String value) {
        view.setText(value);
        view.setVisibility(value == null || value.isEmpty() ? View.GONE : View.VISIBLE);
    }

    private LinearLayout card(LinearLayout parent, int topMargin) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(16), dp(16), dp(16), dp(16));
        box.setBackground(roundedBox(BG_CARD, BORDER_CARD, 18));
        box.setElevation(dp(2));
        add(parent, box, topMargin);
        return box;
    }

    private LinearLayout section(LinearLayout parent, String title) {
        LinearLayout box = card(parent, 12);
        TextView heading = text(title, 17.5f);
        heading.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        add(box, heading, 0);
        return box;
    }

    private void divider(LinearLayout parent) {
        View line = new View(this);
        line.setBackgroundColor(DIVIDER);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(1));
        params.topMargin = dp(8);
        params.bottomMargin = dp(4);
        parent.addView(line, params);
    }

    private enum PairStyle { TITLE, STATUS, ACTIONS, CHOICE }

    // 以实际字宽和卡片可用宽度决定是否换行，保留原有控件、焦点和选择状态。
    private LinearLayout pair(View first, View second, PairStyle style) {
        int gap = dp(10);
        boolean equal = style == PairStyle.ACTIONS;
        boolean fillRight = equal || style == PairStyle.CHOICE;
        LinearLayout pair = new LinearLayout(this) {
            @Override protected void onMeasure(int widthSpec, int heightSpec) {
                first.measure(MeasureSpec.UNSPECIFIED, MeasureSpec.UNSPECIFIED);
                second.measure(MeasureSpec.UNSPECIFIED, MeasureSpec.UNSPECIFIED);
                int a = first.getMeasuredWidth(), b = second.getMeasuredWidth();
                int needed = gap + (equal ? 2 * Math.max(a, b) : a + b);
                boolean stack = MeasureSpec.getMode(widthSpec) != MeasureSpec.UNSPECIFIED
                        && needed > MeasureSpec.getSize(widthSpec);
                setOrientation(stack ? VERTICAL : HORIZONTAL);
                LayoutParams left = (LayoutParams) first.getLayoutParams();
                LayoutParams right = (LayoutParams) second.getLayoutParams();
                left.width = equal ? (stack ? LayoutParams.MATCH_PARENT : 0) : LayoutParams.WRAP_CONTENT;
                left.weight = equal && !stack ? 1 : 0;
                right.width = stack && style != PairStyle.TITLE ? LayoutParams.MATCH_PARENT
                        : !stack && fillRight ? 0 : LayoutParams.WRAP_CONTENT;
                right.weight = !stack && fillRight ? 1 : 0;
                right.leftMargin = stack ? 0 : fillRight ? gap : Math.max(gap, MeasureSpec.getSize(widthSpec) - a - b);
                right.topMargin = stack ? dp(6) : 0;
                super.onMeasure(widthSpec, heightSpec);
            }
        };
        pair.setGravity(Gravity.CENTER_VERTICAL);
        pair.addView(first, ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        pair.addView(second, ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        return pair;
    }

    private TextView pill(String label, int bgColor, int strokeColor, int textColor) {
        TextView badge = new TextView(this);
        badge.setTextSize(12);
        badge.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        badge.setPadding(dp(10), dp(4), dp(10), dp(4));
        stylePill(badge, label, bgColor, strokeColor, textColor);
        return badge;
    }

    private void stylePill(TextView badge, String label, int bgColor, int strokeColor, int textColor) {
        badge.setText(label);
        badge.setTextColor(textColor);
        badge.setBackground(roundedBox(bgColor, strokeColor, 999));
    }

    private Drawable roundedBox(int fillColor, int strokeColor, int radiusDp) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(fillColor);
        shape.setCornerRadius(dp(radiusDp));
        if (strokeColor != Color.TRANSPARENT) {
            shape.setStroke(dp(1), strokeColor);
        }
        return shape;
    }

    private Drawable rippleBox(int fillColor, int strokeColor, int rippleColor, int radiusDp) {
        Drawable content = roundedBox(fillColor, strokeColor, radiusDp);
        return new RippleDrawable(ColorStateList.valueOf(rippleColor), content, null);
    }

    private Button compactButton(String title, View.OnClickListener listener) {
        Button button = new Button(this);
        button.setText(title);
        button.setAllCaps(false);
        button.setTextSize(13.5f);
        button.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        button.setMinHeight(dp(48));
        button.setMinimumHeight(dp(48));
        button.setPadding(dp(14), dp(6), dp(14), dp(6));
        button.setStateListAnimator(null);
        button.setTextColor(BRAND_PRIMARY);
        button.setBackground(rippleBox(BRAND_SOFT, BRAND_SOFT_BORDER, Color.argb(38, 20, 108, 96), 20));
        button.setOnClickListener(listener);
        return button;
    }

    private Button action(String title, boolean primary, View.OnClickListener listener) {
        Button button = new Button(this);
        button.setText(title);
        button.setAllCaps(false);
        button.setTextSize(15);
        button.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        button.setMinHeight(dp(48));
        button.setMinimumHeight(dp(48));
        button.setPadding(dp(14), dp(10), dp(14), dp(10));
        button.setStateListAnimator(null);
        styleActionButton(button, primary);
        button.setOnClickListener(listener);
        return button;
    }

    private void styleActionButton(Button button, boolean primary) {
        if (primary) {
            button.setTextColor(Color.WHITE);
            button.setBackground(rippleBox(BRAND_PRIMARY, Color.TRANSPARENT, Color.argb(56, 255, 255, 255), 12));
        } else {
            button.setTextColor(BRAND_PRIMARY);
            button.setBackground(rippleBox(BRAND_SOFT, BRAND_SOFT_BORDER, Color.argb(38, 20, 108, 96), 12));
        }
    }

    private void toggle(LinearLayout parent, String label, boolean checked, java.util.function.Consumer<Boolean> save) {
        Switch field = new Switch(this);
        field.setText(label);
        field.setTextColor(TEXT_PRIMARY);
        field.setTextSize(15.5f);
        field.setMinHeight(dp(48));
        field.setSwitchPadding(dp(12));
        field.setChecked(checked);
        field.setOnCheckedChangeListener((button, on) -> save.accept(on));
        add(parent, field, 2);
    }

    private void choice(LinearLayout parent, String title, String[] values, int selected,
                        java.util.function.IntConsumer save) {
        TextView label = text(title, 15.5f);

        LinearLayout pickerBox = new LinearLayout(this);
        pickerBox.setGravity(Gravity.CENTER_VERTICAL);
        pickerBox.setPadding(dp(8), 0, dp(2), 0);
        pickerBox.setBackground(roundedBox(BG_INSET, BORDER_INSET, 10));

        Spinner field = new Spinner(this);
        ArrayAdapter<String> options = new ArrayAdapter<>(this, android.R.layout.simple_spinner_item, values) {
            @Override public View getView(int position, View convertView, ViewGroup parentGroup) {
                View view = super.getView(position, convertView, parentGroup);
                if (view instanceof TextView tv) {
                    tv.setTextColor(TEXT_PRIMARY);
                    tv.setTextSize(14.5f);
                    tv.setSingleLine(false);
                    tv.setEllipsize(null);
                }
                return view;
            }
        };
        options.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        field.setAdapter(options);
        field.setMinimumHeight(dp(48));
        field.setContentDescription(title);
        field.setSelection(selected >= 0 && selected < values.length ? selected : 0);
        field.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> parentView, View view, int position, long id) {
                save.accept(position);
            }
            @Override public void onNothingSelected(AdapterView<?> parentView) {}
        });
        pickerBox.addView(field, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        add(parent, pair(label, pickerBox, PairStyle.CHOICE), 4);
    }

    private TextView text(String value, float size) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextColor(TEXT_PRIMARY);
        view.setTextSize(size);
        view.setLineSpacing(dp(3), 1f);
        return view;
    }

    private TextView mutedText(String value, float size) {
        TextView view = text(value, size);
        view.setTextColor(TEXT_MUTED);
        return view;
    }

    private void add(LinearLayout panel, View view, int margin) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.topMargin = dp(margin);
        panel.addView(view, params);
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
