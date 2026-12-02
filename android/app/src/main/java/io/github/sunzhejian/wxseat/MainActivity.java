package io.github.sunzhejian.wxseat;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Bundle;
import android.provider.Settings;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.Switch;
import android.widget.TextView;

public final class MainActivity extends Activity {
    static final String PREFS = "seat_settings";
    static final String AUTO = "auto_confirm";
    static final String INTERVAL = "refresh_ms";
    private static final int[] INTERVALS = {1000, 2000, 3000, 5000, 10000};
    private TextView status;
    private TextView inspection;
    private TextView mapStatus;

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        SharedPreferences preferences = getSharedPreferences(PREFS, MODE_PRIVATE);
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(Color.rgb(244, 248, 246));
        scroll.setFitsSystemWindows(true);
        LinearLayout panel = new LinearLayout(this);
        panel.setPadding(dp(24), dp(26), dp(24), dp(26));
        panel.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(panel);
        setContentView(scroll);

        TextView title = text("微信选座助手", 30);
        title.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        add(panel, title, 0);
        status = text("", 15);
        add(panel, status, 12);

        Button settings = new Button(this);
        settings.setText("打开无障碍设置");
        settings.setOnClickListener(view -> startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)));
        add(panel, settings, 12);

        Button check = new Button(this);
        check.setText("检测微信选座页面");
        check.setOnClickListener(view -> {
            if (SeatService.connected()) {
                SeatService.beginInspection();
                inspection.setText("请切回微信，在自习室列表或座位图顶部查看状态。");
            } else {
                refreshStatus();
                inspection.setText("服务尚未启动。启用无障碍后再检测。");
            }
        });
        add(panel, check, 4);
        inspection = text("", 14);
        add(panel, inspection, 6);
        mapStatus = text("", 14);
        add(panel, mapStatus, 0);

        add(panel, text("刷新间隔", 17), 22);
        Spinner refresh = new Spinner(this);
        ArrayAdapter<String> refreshChoices = new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_item, new String[]{"1 秒", "2 秒", "3 秒", "5 秒", "10 秒"});
        refreshChoices.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        refresh.setAdapter(refreshChoices);
        int stored = preferences.getInt(INTERVAL, 1000);
        for (int i = 0; i < INTERVALS.length; i++) {
            if (INTERVALS[i] == stored) refresh.setSelection(i);
        }
        refresh.setOnItemSelectedListener(new android.widget.AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(android.widget.AdapterView<?> parent, android.view.View view,
                                                  int position, long id) {
                preferences.edit().putInt(INTERVAL, INTERVALS[position]).apply();
            }
            @Override public void onNothingSelected(android.widget.AdapterView<?> parent) {}
        });
        add(panel, refresh, 4);

        Switch confirm = new Switch(this);
        confirm.setText("找到空位后自动确认");
        confirm.setTextSize(17);
        confirm.setChecked(preferences.getBoolean(AUTO, false));
        confirm.setOnCheckedChangeListener((button, checked) -> preferences.edit().putBoolean(AUTO, checked).apply());
        add(panel, confirm, 14);

        Switch quiet = new Switch(this);
        quiet.setText("至少 3 个可见空位时优先安静位置");
        quiet.setTextSize(16);
        quiet.setChecked(preferences.getBoolean(SeatPreference.ENABLED, true));
        quiet.setOnCheckedChangeListener((button, checked) ->
                preferences.edit().putBoolean(SeatPreference.ENABLED, checked).apply());
        add(panel, quiet, 14);

        add(panel, text("自动识别入口，也可手动补充门位", 17), 14);
        for (SeatPreference.Side side : SeatPreference.Side.values()) {
            LinearLayout line = new LinearLayout(this);
            line.setGravity(android.view.Gravity.CENTER_VERTICAL);
            TextView label = text(side.title, 15);
            line.addView(label, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
            Spinner field = new Spinner(this);
            ArrayAdapter<String> options = new ArrayAdapter<>(this, android.R.layout.simple_spinner_item, side.slots);
            options.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
            field.setAdapter(options);
            field.setContentDescription(side.title);
            int slot = preferences.getInt(side.key(), 0);
            field.setSelection(slot >= 0 && slot < side.slots.length ? slot : 0);
            field.setOnItemSelectedListener(new android.widget.AdapterView.OnItemSelectedListener() {
                @Override public void onItemSelected(android.widget.AdapterView<?> parent, android.view.View view,
                                                      int position, long id) {
                    preferences.edit().putInt(side.key(), position).apply();
                }
                @Override public void onNothingSelected(android.widget.AdapterView<?> parent) {}
            });
            line.addView(field, new LinearLayout.LayoutParams(0, dp(44), 1.35f));
            add(panel, line, 2);
        }
        add(panel, text("在微信自习室列表点「开始等空位」，助手会用首页和选座标签更新列表，进入有空位的自习室。也可直接在当日座位图点「开始选座」。默认只预选。", 16), 22);
        add(panel, text("能在 30 分钟内到馆签到时，再开启自动确认。", 14), 10);
        add(panel, text("座位画面只在手机本机用于识别，切到其他应用会结束等待。", 14), 12);
    }

    @Override protected void onResume() {
        super.onResume();
        refreshStatus();
        String last = SeatService.inspectionSummary();
        if (last != null) inspection.setText(last);
        String map = SeatService.visionSummary();
        mapStatus.setText(map == null ? "" : map);
        mapStatus.setVisibility(map == null ? android.view.View.GONE : android.view.View.VISIBLE);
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
