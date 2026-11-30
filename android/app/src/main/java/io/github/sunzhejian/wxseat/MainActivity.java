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
        add(panel, text("打开微信里的当日自习室座位图，点页面顶部的「开始选座」。默认只预选。能在 30 分钟内到馆签到时，再开启自动确认。", 16), 22);
        add(panel, text("座位画面只在手机本机用于识别，切到其他应用会结束等待。", 14), 12);
    }

    @Override protected void onResume() {
        super.onResume();
        String service = new ComponentName(this, SeatService.class).flattenToString();
        String enabled = Settings.Secure.getString(getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        boolean active = enabled != null && java.util.Arrays.stream(enabled.split(":")).anyMatch(value -> {
            ComponentName name = ComponentName.unflattenFromString(value);
            return name != null && name.flattenToString().equals(service);
        });
        status.setText(active ? "无障碍已开启。请返回微信选座图。" : "在系统设置中开启本助手的无障碍服务。");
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
