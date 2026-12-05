package com.example.openwrtmonitor;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

/** 控制面板：WiFi 开关、断开设备、重启路由。全屏可滚动，适配小屏。 */
public class ControlActivity extends Activity {

    private static final String PREF = "owm_conf";
    private SharedPreferences prefs;
    private OpenWrtApi api;
    private Handler ui = new Handler(Looper.getMainLooper());

    private LinearLayout content;
    private LinearLayout llWifi, llDevices;
    private TextView tvStatus;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences(PREF, Context.MODE_PRIVATE);
        api = new OpenWrtApi(
                prefs.getString("host", ""),
                prefs.getString("user", "root"),
                prefs.getString("pass", ""));
        buildUi();
        loadData();
    }

    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable(
                android.graphics.drawable.GradientDrawable.Orientation.TL_BR,
                new int[]{Color.parseColor("#EAF1FA"), Color.parseColor("#F7FAFE"), Color.parseColor("#E3ECF7")});
        root.setBackground(bg);
        root.setPadding(dp(16), dp(14), dp(16), dp(14));

        // 顶栏
        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = txt("控制台", 24, Color.parseColor("#1A2540"), true);
        title.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        Button back = btn("返回");
        back.setOnClickListener(v -> finish());
        top.addView(title);
        top.addView(back);
        root.addView(top);

        tvStatus = txt("加载中…", 14, Color.parseColor("#5A6780"), false);
        tvStatus.setGravity(Gravity.START);
        tvStatus.setPadding(0, dp(10), 0, dp(4));
        root.addView(tvStatus);

        ScrollView sv = new ScrollView(this);
        content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(0, dp(8), 0, dp(30));

        // WiFi 控制区
        content.addView(section("WiFi 开关"));
        llWifi = new LinearLayout(this);
        llWifi.setOrientation(LinearLayout.VERTICAL);
        content.addView(llWifi);

        // 设备区
        content.addView(section("在线设备（点「断开」踢下线）"));
        llDevices = new LinearLayout(this);
        llDevices.setOrientation(LinearLayout.VERTICAL);
        content.addView(llDevices);

        // 系统区
        content.addView(section("系统操作"));
        Button reboot = btn("重启路由器");
        reboot.setTextColor(Color.parseColor("#C62828"));
        reboot.setOnClickListener(v -> confirmReboot());
        LinearLayout rebootWrap = new LinearLayout(this);
        rebootWrap.addView(reboot);
        content.addView(rebootWrap);

        TextView tip = txt("⚠ 重启后需等待 1-3 分钟，所有设备网络会短暂中断", 13,
                Color.parseColor("#C77000"), false);
        tip.setGravity(Gravity.START);
        tip.setPadding(dp(4), dp(10), dp(4), dp(4));
        content.addView(tip);

        sv.addView(content, new ScrollView.LayoutParams(
                ScrollView.LayoutParams.MATCH_PARENT, ScrollView.LayoutParams.WRAP_CONTENT));
        root.addView(sv, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        setContentView(root);
    }

    /** 后台加载 WiFi 列表和设备列表 */
    private void loadData() {
        tvStatus.setText("加载中…");
        new Thread(() -> {
            final StringBuilder sb = new StringBuilder();
            final JSONArray wifis = new JSONArray();
            final JSONArray devices = new JSONArray();
            try {
                JSONObject wifi = api.call("network.wireless", "status", null);
                if (wifi != null) {
                    java.util.Iterator<String> it = wifi.keys();
                    while (it.hasNext()) {
                        String radio = it.next();
                        JSONObject r = wifi.optJSONObject(radio);
                        if (r == null) continue;
                        JSONObject item = new JSONObject();
                        item.put("radio", radio);
                        item.put("up", r.optBoolean("up", false));
                        JSONArray ins = r.optJSONArray("interfaces");
                        String ssid = "";
                        if (ins != null && ins.length() > 0) {
                            JSONObject i0 = ins.optJSONObject(0);
                            if (i0 != null) {
                                ssid = i0.optString("ssid", "");
                                if (ssid.isEmpty() && i0.has("config"))
                                    ssid = i0.optJSONObject("config").optString("ssid", "");
                                String ifname = i0.optString("ifname", "");
                                item.put("ifname", ifname);
                            }
                        }
                        item.put("ssid", ssid);
                        wifis.put(item);
                    }
                }
            } catch (Exception e) {
                sb.append("WiFi读取失败: ").append(e.getMessage()).append("\n");
            }
            try {
                JSONArray leases = api.getDhcpLeases();
                for (int i = 0; i < leases.length(); i++) devices.put(leases.getJSONObject(i));
            } catch (Exception e) {
                sb.append("设备读取失败: ").append(e.getMessage()).append("\n");
            }

            ui.post(() -> {
                tvStatus.setText(sb.length() == 0 ? "● 数据已加载" : sb.toString());
                tvStatus.setTextColor(Color.parseColor(sb.length() == 0 ? "#1B8A3A" : "#C77000"));
                renderWifi(wifis);
                renderDevices(devices);
            });
        }, "ctrl-load").start();
    }

    private void renderWifi(JSONArray wifis) {
        llWifi.removeAllViews();
        if (wifis.length() == 0) {
            llWifi.addView(row("无 WiFi 信息", Color.parseColor("#5A6780")));
            return;
        }
        for (int i = 0; i < wifis.length(); i++) {
            JSONObject w = wifis.optJSONObject(i);
            if (w == null) continue;
            String radio = w.optString("radio");
            boolean up = w.optBoolean("up", false);
            String ssid = w.optString("ssid", "");

            LinearLayout card = cardRow();
            TextView info = txt(radio + (ssid.isEmpty() ? "" : "  " + ssid) + "\n"
                    + (up ? "● 已启用" : "○ 已关闭"), 15,
                    Color.parseColor(up ? "#1B8A3A" : "#C62828"), false);
            info.setGravity(Gravity.START);
            info.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
            Button toggle = btn(up ? "关闭" : "开启");
            toggle.setOnClickListener(v -> doToggleWifi(radio, !up));
            card.addView(info);
            card.addView(toggle);
            llWifi.addView(card);
        }
    }

    private void renderDevices(JSONArray devices) {
        llDevices.removeAllViews();
        if (devices.length() == 0) {
            llDevices.addView(row("无在线设备", Color.parseColor("#5A6780")));
            return;
        }
        for (int i = 0; i < devices.length(); i++) {
            JSONObject d = devices.optJSONObject(i);
            if (d == null) continue;
            String host = d.optString("hostname", "未知设备");
            String ip = d.optString("ip", "");
            String mac = d.optString("mac", "");

            LinearLayout card = cardRow();
            TextView info = txt(host + "\n" + ip + "  " + mac, 15,
                    Color.parseColor("#33415C"), false);
            info.setGravity(Gravity.START);
            info.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
            Button kick = btn("断开");
            kick.setTextColor(Color.parseColor("#C62828"));
            kick.setOnClickListener(v -> confirmKick(mac));
            card.addView(info);
            card.addView(kick);
            llDevices.addView(card);
        }
    }

    private void doToggleWifi(String radio, boolean enable) {
        toast(enable ? "正在开启 " + radio + "…" : "正在关闭 " + radio + "…");
        new Thread(() -> {
            try {
                api.setWifiEnabled(radio, enable);
                ui.post(() -> { toast("操作成功"); loadData(); });
            } catch (Exception e) {
                ui.post(() -> toast("失败: " + e.getMessage()));
            }
        }, "ctrl-wifi").start();
    }

    private void confirmKick(String mac) {
        new AlertDialog.Builder(this)
                .setTitle("断开设备")
                .setMessage("确定要断开 " + mac + " 吗？该设备需重新连接 WiFi。")
                .setPositiveButton("确定断开", (d, w) -> new Thread(() -> {
                    try {
                        api.kickDevice(null, mac);
                        ui.post(() -> { toast("已断开"); loadData(); });
                    } catch (Exception e) {
                        ui.post(() -> toast("失败: " + e.getMessage()));
                    }
                }, "ctrl-kick").start())
                .setNegativeButton("取消", null)
                .show();
    }

    private void confirmReboot() {
        new AlertDialog.Builder(this)
                .setTitle("重启路由器")
                .setMessage("⚠ 确定重启吗？所有设备网络将中断 1-3 分钟。")
                .setPositiveButton("确定重启", (d, w) -> new Thread(() -> {
                    try {
                        api.reboot();
                        ui.post(() -> toast("重启命令已发送，稍后重连"));
                    } catch (Exception e) {
                        ui.post(() -> toast("失败: " + e.getMessage()));
                    }
                }, "ctrl-reboot").start())
                .setNegativeButton("取消", null)
                .show();
    }

    // ---------- UI 辅助 ----------
    private TextView section(String s) {
        TextView t = txt(s, 18, Color.parseColor("#1565C0"), true);
        t.setGravity(Gravity.START);
        t.setPadding(0, dp(18), 0, dp(10));
        return t;
    }

    private LinearLayout cardRow() {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.HORIZONTAL);
        c.setGravity(Gravity.CENTER_VERTICAL);
        c.setBackground(glassDrawable());
        c.setPadding(dp(14), dp(10), dp(14), dp(10));
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        p.setMargins(0, 0, 0, dp(8));
        c.setLayoutParams(p);
        return c;
    }

    private TextView row(String s, int color) {
        TextView t = txt(s, 15, color, false);
        t.setGravity(Gravity.START);
        t.setPadding(dp(16), dp(12), dp(16), dp(12));
        t.setBackground(glassDrawable());
        return t;
    }

    private TextView txt(String s, int sp, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        if (bold) t.getPaint().setFakeBoldText(true);
        return t;
    }

    private Button btn(String s) {
        Button b = new Button(this);
        b.setText(s);
        b.setTextSize(14);
        b.setTextColor(Color.parseColor("#1A2540"));
        b.setBackground(glassDrawable());
        b.setPadding(dp(16), dp(8), dp(16), dp(8));
        return b;
    }

    /** 浅色毛玻璃圆角半透明背景 */
    private android.graphics.drawable.Drawable glassDrawable() {
        android.graphics.drawable.GradientDrawable g = new android.graphics.drawable.GradientDrawable();
        g.setShape(android.graphics.drawable.GradientDrawable.RECTANGLE);
        g.setCornerRadius(dp(12));
        g.setColor(Color.argb(200, 255, 255, 255));
        g.setStroke(dp(1), Color.parseColor("#FFFFFF"));
        return g;
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density);
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }
}
