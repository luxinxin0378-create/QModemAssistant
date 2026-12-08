package com.example.openwrtmonitor;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.Iterator;
import java.util.Map;

/** 主界面：OpenWrt 路由器状态监控，适配 1280x800 横屏大屏 */
public class MainActivity extends Activity {

    private static final String PREF = "owm_conf";
    private static final int REFRESH_MS = 1000; // 实时刷新：1 秒一次
    private static final int REQ_CONFIG = 1001;

    private SharedPreferences prefs;
    private Handler ui = new Handler(Looper.getMainLooper());
    private OpenWrtApi api;
    private Thread worker;
    private final Object lock = new Object();
    private volatile boolean forceRefresh = false;

    private TextView tvTitle, tvRouteIp, tvStatus, tvUpdated, tvSpeed, tvSysInfo;
    private TextView tvFlowIf, tvFlowSpeedUp, tvFlowSpeedDown, tvFlowTotalUp, tvFlowTotalDown;
    private LinearLayout grid;
    private LinearLayout llIfaces, llWifi, llDevices, llModem, llSignal;
    private java.util.List<String> cachedModemLines = new java.util.ArrayList<>();
    private String cachedFreq = "--";
    // 按接口的实时速率（字节/秒）：worker 线程写、UI 线程读，用并发容器
    private final java.util.Map<String, long[]> lastIfaceSnap = new java.util.HashMap<>(); // 上一帧各接口 {rx,tx}
    private final java.util.Map<String, long[]> ifaceSpeed = new java.util.concurrent.ConcurrentHashMap<>(); // 平滑后的速率 {rx,tx}
    private final java.util.Map<String, long[]> ifaceTotal = new java.util.concurrent.ConcurrentHashMap<>(); // 累计用量 {rx,tx}
    private String selectedIface = ""; // 空字符串 = 全部接口
    private String wanIface = "wan";   // WAN IP 显示哪个接口（可点选，默认 wan）
    private float speedFactor = 1.0f;  // 网速校准倍数（USB 蜂窝网卡统计口径可能与测速差一倍）

    // 速率平滑：多次采样滑动平均，避免 1 秒瞬时值跳动导致显示不准
    private static final int SPEED_WINDOW = 5;              // 用最近 5 次采样的平均，接近测速软件的稳定值
    private final java.util.Map<String, long[][]> ifaceHistory = new java.util.HashMap<>(); // 接口 -> 环形样本[索引]{rx,tx}
    private final java.util.Map<String, Integer> ifaceHistIdx = new java.util.HashMap<>();
    private final java.util.Map<String, Integer> ifaceHistCnt = new java.util.HashMap<>();

    private volatile boolean running = true;
    private long lastSnapMs = 0;
    private long lastRx = 0, lastTx = 0;
    private long[][] totalHistory = new long[SPEED_WINDOW][2]; // 总速滑动窗口 {rx,tx}
    private int totalHistIdx = 0, totalHistCnt = 0;
    private int tick = 0;                 // 刷新计数，用于降频查询扩展信息
    private String cachedTemp = "--", cachedDisk = "--", cachedWan = "--";
    private JSONArray cachedDevices = new JSONArray();

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences(PREF, Context.MODE_PRIVATE);
        selectedIface = prefs.getString("sel_iface", "");
        wanIface = prefs.getString("wan_iface", "wan");
        speedFactor = readFactor(prefs.getString("speed_factor", "1.0"));
        buildUi();
        if (!hasConfig()) {
            showConfigDialog(true);
        } else {
            startMonitor();
        }
    }

    @Override
    protected void onDestroy() {
        running = false;
        if (worker != null) worker.interrupt();
        super.onDestroy();
    }

    private boolean hasConfig() {
        return !prefs.getString("host", "").trim().isEmpty();
    }

    // ---------------- UI 构建（纯代码，便于精确控制大屏布局） ----------------
    private void buildUi() {
        int pad = dp(16);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        // 浅色渐变底：浅色毛玻璃的衬底
        android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable(
                android.graphics.drawable.GradientDrawable.Orientation.TL_BR,
                new int[]{Color.parseColor("#EAF1FA"), Color.parseColor("#F7FAFE"), Color.parseColor("#E3ECF7")});
        root.setBackground(bg);
        root.setPadding(pad, dp(12), pad, dp(12));

        // 顶栏
        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        // 左侧标题区：上行「OpenWrt 监控」，下行小字显示路由 IP（把路由 IP 从底部信息行移到这里）
        LinearLayout titleBox = new LinearLayout(this);
        titleBox.setOrientation(LinearLayout.VERTICAL);
        titleBox.setGravity(Gravity.START);
        tvTitle = txt("OpenWrt 监控", 17, Color.parseColor("#1A2540"), true);
        tvTitle.setGravity(Gravity.START);
        tvTitle.setSingleLine(true);
        tvRouteIp = txt("路由 --", 12, Color.parseColor("#5A6780"), false);
        tvRouteIp.setGravity(Gravity.START);
        tvRouteIp.setSingleLine(true);
        tvRouteIp.setPadding(dp(1), dp(1), 0, 0);
        titleBox.addView(tvTitle);
        titleBox.addView(tvRouteIp);
        titleBox.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        tvStatus = txt("● 未连接", 12, Color.parseColor("#5A6780"), false);
        tvStatus.setSingleLine(true);
        tvStatus.setEllipsize(android.text.TextUtils.TruncateAt.END);
        tvStatus.setPadding(dp(6), 0, dp(6), 0);
        // 状态占中间剩余空间，宽度不足时自动省略，保证标题和按钮完整
        tvStatus.setLayoutParams(new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        Button btnCtrl = btn("控制");
        btnCtrl.setOnClickListener(v -> startActivity(new Intent(this, ControlActivity.class)));
        Button btnRefresh = btn("刷新");
        btnRefresh.setOnClickListener(v -> refreshNow());
        Button btnSet = btn("设置");
        btnSet.setOnClickListener(v -> showConfigDialog(false));
        top.addView(titleBox);
        top.addView(tvStatus);
        top.addView(btnCtrl);
        top.addView(btnRefresh);
        top.addView(btnSet);
        root.addView(top, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        // 滚动内容
        android.widget.ScrollView sv = new android.widget.ScrollView(this);
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(0, dp(12), 0, 0);

        // ===== 顶部并排：左=双排实时流量卡，右=缩小版六卡 =====
        LinearLayout topRow = new LinearLayout(this);
        topRow.setOrientation(LinearLayout.HORIZONTAL);
        topRow.setGravity(Gravity.TOP);
        // 固定高度，让左侧流量卡与右侧六卡区上下边缘完全对齐
        topRow.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(176)));

        // 左：双排流量卡（点标题切换接口；上排实时网速 KB/s；下排累计用量 MB）
        LinearLayout flowMain = flowCard();
        LinearLayout.LayoutParams fmp = new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.MATCH_PARENT, 1f);
        fmp.setMargins(dp(2), dp(2), dp(3), dp(2));
        flowMain.setLayoutParams(fmp);
        flowMain.setPadding(dp(10), dp(8), dp(10), dp(8));
        // 5 行内容垂直均分铺满整卡高度，与右侧网格对齐
        flowMain.setWeightSum(5f);

        android.widget.LinearLayout.LayoutParams flowLp =
                new android.widget.LinearLayout.LayoutParams(
                        android.widget.LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f);
        tvFlowIf = txt("接口: 全部（点此选）", 13, Color.parseColor("#1565C0"), true);
        tvFlowIf.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        tvFlowIf.setOnClickListener(v -> showIfacePicker());
        flowMain.addView(tvFlowIf, flowLp);

        // 上排：实时网速（单位 KB/s）
        tvFlowSpeedUp = txt("↑上传 -- KB/s", 15, Color.parseColor("#8E24AA"), true);
        tvFlowSpeedUp.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        flowMain.addView(tvFlowSpeedUp,
                new android.widget.LinearLayout.LayoutParams(
                        android.widget.LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        tvFlowSpeedDown = txt("↓下载 -- KB/s", 15, Color.parseColor("#1B8A3A"), true);
        tvFlowSpeedDown.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        flowMain.addView(tvFlowSpeedDown,
                new android.widget.LinearLayout.LayoutParams(
                        android.widget.LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        // 下排：累计用量（单位 MB）
        tvFlowTotalUp = txt("↑已用 -- MB", 13, Color.parseColor("#5A6780"), false);
        tvFlowTotalUp.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        flowMain.addView(tvFlowTotalUp,
                new android.widget.LinearLayout.LayoutParams(
                        android.widget.LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        tvFlowTotalDown = txt("↓已用 -- MB", 13, Color.parseColor("#5A6780"), false);
        tvFlowTotalDown.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        flowMain.addView(tvFlowTotalDown,
                new android.widget.LinearLayout.LayoutParams(
                        android.widget.LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        topRow.addView(flowMain);

        // 右：缩小版六卡（占 2 份宽度，垂直两行等权铺满，与左侧等高）
        grid = new LinearLayout(this);
        grid.setOrientation(LinearLayout.VERTICAL);
        grid.setWeightSum(2f);
        grid.setLayoutParams(new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.MATCH_PARENT, 2f));
        topRow.addView(grid);

        content.addView(topRow);

        // 系统信息行：WAN IP / 总流量（CPU 温度与频率已合并到顶部指标卡）
        tvSysInfo = txt("WAN --   ·   累计 ↓-- ↑--",
                14, Color.parseColor("#44536B"), false);
        tvSysInfo.setSingleLine(true);
        tvSysInfo.setGravity(Gravity.START);
        tvSysInfo.setPadding(dp(16), dp(10), dp(16), dp(4));
        content.addView(tvSysInfo);

        content.addView(sectionTitle("蜂窝模组 (qmodem)"));
        // 信号强度卡：信号格 + 大字百分比 + 颜色分级，一眼看清强弱
        llSignal = new LinearLayout(this);
        llSignal.setOrientation(LinearLayout.VERTICAL);
        content.addView(llSignal);
        llModem = new LinearLayout(this);
        llModem.setOrientation(LinearLayout.VERTICAL);
        content.addView(llModem);

        content.addView(sectionTitle("网络接口 / 流量（实时）"));
        tvSpeed = txt("↓ 0 B/s    ↑ 0 B/s", 20, Color.parseColor("#1B8A3A"), true);
        tvSpeed.setGravity(Gravity.START);
        tvSpeed.setPadding(dp(16), dp(6), dp(16), dp(10));
        content.addView(tvSpeed);
        llIfaces = new LinearLayout(this);
        llIfaces.setOrientation(LinearLayout.VERTICAL);
        content.addView(llIfaces);

        content.addView(sectionTitle("无线 (WiFi)"));
        llWifi = new LinearLayout(this);
        llWifi.setOrientation(LinearLayout.VERTICAL);
        content.addView(llWifi);

        content.addView(sectionTitle("在线设备 (DHCP 租约)"));
        llDevices = new LinearLayout(this);
        llDevices.setOrientation(LinearLayout.VERTICAL);
        content.addView(llDevices);

        tvUpdated = txt("尚未更新", 13, Color.parseColor("#5A6780"), false);
        tvUpdated.setGravity(Gravity.CENTER);
        tvUpdated.setPadding(0, dp(14), 0, dp(8));
        content.addView(tvUpdated);

        sv.addView(content, new android.widget.ScrollView.LayoutParams(
                android.widget.ScrollView.LayoutParams.MATCH_PARENT,
                android.widget.ScrollView.LayoutParams.WRAP_CONTENT));
        root.addView(sv, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        setContentView(root);

        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    }

    private TextView sectionTitle(String s) {
        TextView t = txt(s, 17, Color.parseColor("#1565C0"), true);
        t.setGravity(Gravity.START);
        t.setPadding(0, dp(18), 0, dp(8));
        return t;
    }

    private TextView txt(String s, int sp, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        t.setGravity(Gravity.CENTER);
        if (bold) t.getPaint().setFakeBoldText(true);
        return t;
    }

    private Button btn(String s) {
        Button b = new Button(this);
        b.setText(s);
        b.setTextSize(14);
        b.setTextColor(Color.parseColor("#1A2540"));
        b.setBackground(glassDrawable("#D8E4F4"));
        b.setPadding(dp(10), dp(6), dp(10), dp(6));
        return b;
    }

    /** 顶部六个指标卡：两行，每行三个等权卡片（CPU 温度与频率在同一张卡） */
    private void setCards(String load, String memPct, String memFree, String memAvail,
                          String uptime, String devices, String temp, String freq, String disk) {
        grid.removeAllViews();
        LinearLayout row1 = cardRow();
        row1.addView(makeCard("负载", load, "#1B8A3A"));
        row1.addView(makeMemCard(memPct, memFree, memAvail));
        row1.addView(makeCard("运行时间", uptime, "#1565C0"));
        LinearLayout row2 = cardRow();
        row2.addView(makeCard("在线设备", devices, "#8E24AA"));
        row2.addView(makeTempCard(temp, freq));
        row2.addView(makeCard("磁盘占用", disk, "#00838F"));
        grid.addView(row1);
        grid.addView(row2);
    }

    /** CPU 卡：大字温度，下方一行小字显示频率 */
    private LinearLayout makeTempCard(String temp, String freq) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(glassDrawable("#FFFFFF"));
        card.setPadding(dp(6), dp(6), dp(6), dp(6));
        card.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.MATCH_PARENT, 1f);
        p.setMargins(dp(3), dp(3), dp(3), dp(3));
        card.setLayoutParams(p);

        card.addView(txt(temp, 16, Color.parseColor("#D32F2F"), true));
        TextView label = txt("CPU温度", 11, Color.parseColor("#5A6780"), false);
        label.setPadding(0, dp(1), 0, 0);
        card.addView(label);
        TextView f = txt("频率 " + freq, 9, Color.parseColor("#5A6780"), false);
        f.setPadding(0, dp(1), 0, 0);
        card.addView(f);
        return card;
    }

    /** 内存卡：大字显示占用百分比，下方两行小字显示剩余/可用内存 */
    private LinearLayout makeMemCard(String pct, String free, String avail) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(glassDrawable("#FFFFFF"));
        card.setPadding(dp(6), dp(6), dp(6), dp(6));
        card.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.MATCH_PARENT, 1f);
        p.setMargins(dp(3), dp(3), dp(3), dp(3));
        card.setLayoutParams(p);

        card.addView(txt(pct, 16, Color.parseColor("#C77000"), true));
        TextView label = txt("内存占用", 11, Color.parseColor("#5A6780"), false);
        label.setPadding(0, dp(1), 0, 0);
        card.addView(label);
        TextView detail = txt("剩 " + free + " · 可用 " + avail, 9, Color.parseColor("#5A6780"), false);
        detail.setPadding(0, dp(1), 0, 0);
        card.addView(detail);
        return card;
    }

    private LinearLayout cardRow() {
        LinearLayout r = new LinearLayout(this);
        r.setOrientation(LinearLayout.HORIZONTAL);
        // 每行等权铺满 grid 高度，两行对齐
        r.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        return r;
    }

    /** 实时流量卡容器：毛玻璃圆角卡片 */
    private LinearLayout flowCard() {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setBackground(glassDrawable("#FFFFFF"));
        c.setPadding(dp(14), dp(12), dp(14), dp(12));
        return c;
    }

    /** 渲染系统信息行：WAN<接口> IP 部分做成可点击，点它切换要显示哪个接口的 IP（路由 IP 已移到标题下方） */
    private void renderSysInfo(String ip, final long rxTotal, final long txTotal) {
        String prefix = "";
        String wanPart = "WAN(" + wanIface + ") " + ip;
        String suffix = "   ·   累计 ↓" + OpenWrtApi.fmtBytes(rxTotal) + " ↑" + OpenWrtApi.fmtBytes(txTotal);
        String full = prefix + wanPart + suffix;
        android.text.SpannableString sp = new android.text.SpannableString(full);
        final int a = prefix.length();
        final int b = a + wanPart.length();
        // WAN(eth0) 1.2.3.4 整体可点击，蓝色下划线提示可选
        sp.setSpan(new android.text.style.ClickableSpan() {
            @Override
            public void onClick(View widget) {
                showWanIfacePicker();
            }

            @Override
            public void updateDrawState(android.text.TextPaint ds) {
                super.updateDrawState(ds);
                ds.setColor(Color.parseColor("#1E6FD0"));
                ds.setUnderlineText(true);
            }
        }, a, b, android.text.Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
        tvSysInfo.setText(sp);
        tvSysInfo.setMovementMethod(android.text.method.LinkMovementMethod.getInstance());
        tvSysInfo.setHighlightColor(Color.TRANSPARENT);
    }

    /** 弹出 WAN IP 接口选择器：选择后系统信息行显示该接口的 IPv4 */
    private void showWanIfacePicker() {
        java.util.List<String> names = new java.util.ArrayList<>();
        names.add("wan"); // 默认 WAN 逻辑接口
        for (String n : ifaceTotal.keySet()) if (!"wan".equals(n)) names.add(n);
        java.util.Collections.sort(names);
        final String[] arr = names.toArray(new String[0]);
        int checked = 0;
        for (int i = 0; i < arr.length; i++) if (arr[i].equals(wanIface)) { checked = i; break; }
        new AlertDialog.Builder(this)
                .setTitle("选择 WAN IP 显示的接口")
                .setSingleChoiceItems(arr, checked, (d, w) -> {
                    wanIface = arr[w];
                    prefs.edit().putString("wan_iface", wanIface).apply();
                    refreshNow(); // 立即重读所选接口 IP
                    d.dismiss();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /** 弹出接口选择器：可选“全部接口”或任意一个具体接口，网速与用量随切换更新 */
    private void showIfacePicker() {
        java.util.List<String> names = new java.util.ArrayList<>();
        names.add(""); // 空串代表全部接口
        names.addAll(ifaceTotal.keySet());
        java.util.Collections.sort(names);
        final String[] arr = names.toArray(new String[0]);
        String[] labels = new String[arr.length];
        for (int i = 0; i < arr.length; i++) labels[i] = arr[i].isEmpty() ? "全部接口" : arr[i];
        int checked = 0;
        for (int i = 0; i < arr.length; i++) if (arr[i].equals(selectedIface)) { checked = i; break; }
        new AlertDialog.Builder(this)
                .setTitle("选择接口（实时网速 KB/s + 累计用量 MB）")
                .setSingleChoiceItems(labels, checked, (d, w) -> {
                    selectedIface = arr[w];
                    prefs.edit().putString("sel_iface", selectedIface).apply();
                    renderFlow();
                    d.dismiss();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /** 刷新置顶双排流量卡。上排：所选接口实时网速 KB/s；下排：该接口累计用量 MB
     *  ifaceSpeed / ifaceTotal 值均为 {rx(下载), tx(上传)} */
    private void renderFlow() {
        long downSpeed = 0, upSpeed = 0, downTotal = 0, upTotal = 0;
        if (selectedIface.isEmpty()) {
            // 不能累加所有接口：同一份外网流量会流经 pppoe-wan→eth0→br-lan 等多个接口，
            // 累加会重复计算导致速率翻倍。取各接口的最大值即真实外网吞吐（WAN 口量最大）
            for (long[] v : ifaceSpeed.values()) { downSpeed = Math.max(downSpeed, v[0]); upSpeed = Math.max(upSpeed, v[1]); }
            for (long[] v : ifaceTotal.values()) { downTotal = Math.max(downTotal, v[0]); upTotal = Math.max(upTotal, v[1]); }
            tvFlowIf.setText("接口: 全部（点此选）" + factorTag());
        } else {
            long[] sp = ifaceSpeed.get(selectedIface);
            long[] tt = ifaceTotal.get(selectedIface);
            downSpeed = sp == null ? 0 : sp[0];
            upSpeed = sp == null ? 0 : sp[1];
            downTotal = tt == null ? 0 : tt[0];
            upTotal = tt == null ? 0 : tt[1];
            tvFlowIf.setText("接口: " + selectedIface + "（点选）" + factorTag());
        }
        // 应用网速校准倍数：USB 蜂窝网卡链路层统计常比 IP 层净吞吐高一倍，
        // 用户按手机测速结果填入倍数（如 0.5）后即可对齐。累计用量是真实用量，不校准。
        long calUp = Math.round(upSpeed * speedFactor);
        long calDown = Math.round(downSpeed * speedFactor);
        setSpeedText(tvFlowSpeedUp, "↑上传 ", fmtKBs(calUp), calUp);
        setSpeedText(tvFlowSpeedDown, "↓下载 ", fmtKBs(calDown), calDown);
        tvFlowTotalUp.setText("↑已用 " + fmtMB(upTotal));
        tvFlowTotalDown.setText("↓已用 " + fmtMB(downTotal));
    }

    /** 校准倍数标记：非 1.0 时在接口标签后显示，便于确认已生效 */
    private String factorTag() {
        return Math.abs(speedFactor - 1.0f) < 0.001f ? "" : "  ·校准×" + speedFactor;
    }

    /** 读取网速校准倍数，非法值回退 1.0 */
    private static float readFactor(String s) {
        try {
            float f = Float.parseFloat(s);
            if (f >= 0.01f && f <= 100f) return f;
        } catch (Exception ignored) {}
        return 1.0f;
    }

    /** 网速文本：主单位为 KB/s 或 MB/s（大字），后附 Mbps 换算（小字灰），方便与测速软件同单位对比 */
    private void setSpeedText(TextView tv, String label, String main, long bytesPerSec) {
        long mbps = bytesPerSec * 8L / 1000000L;
        String full = label + main + "  (~" + mbps + "M)";
        android.text.SpannableString sp = new android.text.SpannableString(full);
        int s = full.indexOf("(~");
        if (s >= 0) {
            sp.setSpan(new android.text.style.AbsoluteSizeSpan(10, true), s, full.length(),
                    android.text.Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
            sp.setSpan(new android.text.style.ForegroundColorSpan(Color.parseColor("#7A8AA0")), s, full.length(),
                    android.text.Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        tv.setText(sp);
    }

    /** 字节/秒 -> KB/s（1 KB = 1024 B） */
    /** 单接口速率滑动平均：写入一个样本并返回平均后的 {rx,tx}（打包为 high=rx, low=tx） */
    private long smoothSample(String name, long rs, long ts) {
        long[][] hist = ifaceHistory.get(name);
        if (hist == null) {
            hist = new long[SPEED_WINDOW][2];
            ifaceHistory.put(name, hist);
            ifaceHistIdx.put(name, 0);
            ifaceHistCnt.put(name, 0);
        }
        int idx = ifaceHistIdx.get(name);
        hist[idx][0] = rs;
        hist[idx][1] = ts;
        idx = (idx + 1) % SPEED_WINDOW;
        ifaceHistIdx.put(name, idx);
        int cnt = ifaceHistCnt.get(name);
        if (cnt < SPEED_WINDOW) { cnt++; ifaceHistCnt.put(name, cnt); }
        long r = 0, t = 0;
        for (int i = 0; i < cnt; i++) { r += hist[i][0]; t += hist[i][1]; }
        r /= cnt; t /= cnt;
        // 速率不会超过 int 范围（GB/s 级足够），打包进一个 long 传递
        return ((r & 0xFFFFFFFFL) << 32) | (t & 0xFFFFFFFFL);
    }

    /** 总量滑动窗口的平均值（idx=0 取下载 rx，idx=1 取上传 tx） */
    private long avgTotal(int idx) {
        if (totalHistCnt == 0) return 0;
        long s = 0;
        for (int i = 0; i < totalHistCnt; i++) s += totalHistory[i][idx];
        return s / totalHistCnt;
    }

    /** 字节/秒 -> 智能单位：<1024 KB/s 显示 KB/s，达到 1024 自动切换 MB/s */
    private static String fmtKBs(long bytesPerSec) {
        double kb = bytesPerSec / 1024.0;
        if (kb < 1024) {
            return String.format("%.1f KB/s", kb);
        }
        return String.format("%.2f MB/s", bytesPerSec / 1048576.0);
    }

    /** 字节 -> 智能单位：<1024 MB 显示 MB，达到 1024 自动切换 GB（1024 进制） */
    private static String fmtMB(long bytes) {
        double mb = bytes / 1048576.0;
        if (mb < 1024) {
            return String.format("%.1f MB", mb);
        }
        return String.format("%.2f GB", bytes / 1073741824.0);
    }

    private LinearLayout makeCard(String label, String value, String accent) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(glassDrawable("#FFFFFF")); // 浅色毛玻璃卡片
        card.setPadding(dp(8), dp(6), dp(8), dp(6));
        card.setGravity(Gravity.CENTER); // 内容垂直+水平居中，与同行卡片对齐
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.MATCH_PARENT, 1f);
        p.setMargins(dp(3), dp(3), dp(3), dp(3));
        card.setLayoutParams(p);

        TextView v = txt(value, 17, Color.parseColor(accent), true);
        TextView l = txt(label, 11, Color.parseColor("#5A6780"), false);
        l.setPadding(0, dp(2), 0, 0);
        card.addView(v);
        card.addView(l);
        return card;
    }

    /** 生成浅色毛玻璃质感的圆角半透明背景（兼容低版本 Android，无需系统模糊 API） */
    private android.graphics.drawable.Drawable glassDrawable(String color) {
        android.graphics.drawable.GradientDrawable g = new android.graphics.drawable.GradientDrawable();
        g.setShape(android.graphics.drawable.GradientDrawable.RECTANGLE);
        g.setCornerRadius(dp(12));
        int c = Color.parseColor(color);
        g.setColor(Color.argb(200, Color.red(c), Color.green(c), Color.blue(c))); // 半透明磨砂
        g.setStroke(dp(1), Color.parseColor("#FFFFFF")); // 白色高光边框模拟玻璃边缘
        return g;
    }

    // ---------------- 配置：启动独立全屏配置页（小屏友好） ----------------
    private void showConfigDialog(final boolean firstTime) {
        Intent i = new Intent(this, ConfigActivity.class);
        i.putExtra(ConfigActivity.EXTRA_FIRST, firstTime);
        startActivityForResult(i, REQ_CONFIG);
    }

    @Override
    protected void onActivityResult(int req, int result, Intent data) {
        super.onActivityResult(req, result, data);
        if (req == REQ_CONFIG) {
            if (result == RESULT_OK) {
                // 配置已保存，重读校准倍数并重新连接
                speedFactor = readFactor(prefs.getString("speed_factor", "1.0"));
                startMonitor();
            } else if (!hasConfig()) {
                // 首次配置取消且无配置，退出
                finish();
            }
        }
    }

    private EditText input(String label, String def, int type) {
        EditText e = new EditText(this);
        e.setHint(label);
        e.setText(def);
        e.setInputType(type);
        e.setTextColor(Color.parseColor("#E8EDF5"));
        e.setHintTextColor(Color.parseColor("#8895A8"));
        // 加背景色块+内边距，避免部分主题下只有下划线、输入区域不明显
        e.setBackgroundColor(Color.parseColor("#2A3550"));
        e.setPadding(dp(12), dp(10), dp(12), dp(10));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 0, 0, dp(12));
        e.setLayoutParams(lp);
        return e;
    }

    private TextView fieldLabel(String s) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(15);
        t.setTextColor(Color.parseColor("#7FD1FF"));
        t.getPaint().setFakeBoldText(true);
        t.setPadding(dp(2), dp(2), 0, dp(5));
        return t;
    }

    private TextView hint(String s) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(13);
        t.setTextColor(Color.parseColor("#5A6780"));
        t.setPadding(0, 0, 0, dp(10));
        return t;
    }

    // ---------------- 监控逻辑 ----------------
    private void startMonitor() {
        if (worker != null) worker.interrupt();
        String h = prefs.getString("host", "");
        String u = prefs.getString("user", "root");
        String p = prefs.getString("pass", "");
        api = new OpenWrtApi(h, u, p);
        running = true;
        worker = new Thread(() -> {
            while (running && !Thread.currentThread().isInterrupted()) {
                doRefresh();
                // 用 wait 代替 sleep，支持被「刷新」按钮立即唤醒，实现实时响应
                synchronized (lock) {
                    if (!forceRefresh) {
                        try {
                            lock.wait(REFRESH_MS);
                        } catch (InterruptedException e) {
                            break;
                        }
                    }
                    forceRefresh = false;
                }
            }
        }, "monitor-worker");
        worker.start();
    }

    private void refreshNow() {
        // 立即唤醒工作线程刷新一次
        synchronized (lock) {
            forceRefresh = true;
            lock.notifyAll();
        }
    }

    private void doRefresh() {
        final StringBuilder status = new StringBuilder();
        // 单个接口失败不应让整个页面崩溃：每个调用独立容错，失败时用空对象/缓存值兜底
        JSONObject info = null, net = null, wifi = null, board = null;
        try {
            // 1) 系统信息：负载、内存、运行时间
            try { info = api.call("system", "info", null); }
            catch (Exception e) { info = new JSONObject(); status.append("系统信息失败: ").append(e.getMessage()).append("\n"); }
            // load 兼容两种格式：标准浮点(0.82)，或 16.16 定点整数(53696 = 0.82*65536)
            double loadRaw = info.optJSONArray("load") != null ? info.optJSONArray("load").optDouble(0) : 0;
            double load = loadRaw > 100 ? loadRaw / 65536.0 : loadRaw;
            JSONObject mem = info.optJSONObject("memory");
            String memPct = "--", memFree = "", memAvail = "";
            if (mem != null) {
                long total = mem.optLong("total");
                long freeRaw = mem.optLong("free");
                long avail = freeRaw + mem.optLong("buffered") + mem.optLong("cached");
                int used = total > 0 ? (int) ((total - avail) * 100 / total) : 0;
                memPct = used + "%";
                memFree = OpenWrtApi.fmtBytes(freeRaw);
                memAvail = OpenWrtApi.fmtBytes(avail);
            }
            long uptime = info.optLong("uptime");

            // 2) 网络接口流量
            try { net = api.call("network.device", "status", null); }
            catch (Exception e) { net = new JSONObject(); status.append("网络接口失败: ").append(e.getMessage()).append("\n"); }
            long rx = 0, tx = 0;
            java.util.Map<String, long[]> curSnap = new java.util.HashMap<>();
            if (net != null) {
                Iterator<String> it = net.keys();
                while (it.hasNext()) {
                    String ifaceName = it.next();
                    JSONObject dev = net.optJSONObject(ifaceName);
                    if (dev == null) continue;
                    JSONObject st = dev.optJSONObject("statistics");
                    long irx = 0, itx = 0;
                    if (st != null) {
                        String rn = pickKey(st, "rx_bytes", "rx_bytes");
                        String tn = pickKey(st, "tx_bytes", "tx_bytes");
                        irx = st.optLong(rn);
                        itx = st.optLong(tn);
                    }
                    // 取各接口最大值而非累加，避免同一份流量经多个接口被重复计算（速率翻倍）
                    rx = Math.max(rx, irx);
                    tx = Math.max(tx, itx);
                    curSnap.put(ifaceName, new long[]{irx, itx});
                    // 累计用量（供置顶双排卡下排显示，单位 MB）
                    ifaceTotal.put(ifaceName, new long[]{irx, itx});
                }
            }
            // 清理已消失接口的累计用量
            ifaceTotal.keySet().retainAll(curSnap.keySet());
            // 用单调时钟计时（系统时间被 NTP/手动调整时不会干扰速率计算）
            long now = android.os.SystemClock.elapsedRealtime();
            long rxSpeed = 0, txSpeed = 0;
            if (lastSnapMs > 0) {
                long dtMs = now - lastSnapMs;
                // 采样间隔过小（如手动点刷新、SSH 耗时波动）会放大瞬时值造成尖峰，跳过这次计算
                if (dtMs >= 700) {
                    // 每个接口瞬时速率 = (本帧 - 上帧) / 时间差，再做滑动窗口平均
                    for (java.util.Map.Entry<String, long[]> e : curSnap.entrySet()) {
                        String name = e.getKey();
                        long[] prev = lastIfaceSnap.get(name);
                        if (prev == null) continue;
                        long rs = Math.max(0, (e.getValue()[0] - prev[0]) * 1000 / dtMs);
                        long ts = Math.max(0, (e.getValue()[1] - prev[1]) * 1000 / dtMs);
                        long avg = smoothSample(name, rs, ts);
                        ifaceSpeed.put(name, new long[]{avg >> 32, avg & 0xFFFFFFFFL});
                    }
                    // 清理已消失接口
                    ifaceSpeed.keySet().retainAll(curSnap.keySet());
                    // 总量速率同样做滑动平均
                    long irs = Math.max(0, (rx - lastRx) * 1000 / dtMs);
                    long its = Math.max(0, (tx - lastTx) * 1000 / dtMs);
                    totalHistory[totalHistIdx][0] = irs;
                    totalHistory[totalHistIdx][1] = its;
                    totalHistIdx = (totalHistIdx + 1) % SPEED_WINDOW;
                    if (totalHistCnt < SPEED_WINDOW) totalHistCnt++;
                    long tr = 0, tt = 0;
                    for (int i = 0; i < totalHistCnt; i++) { tr += totalHistory[i][0]; tt += totalHistory[i][1]; }
                    rxSpeed = tr / totalHistCnt;
                    txSpeed = tt / totalHistCnt;
                } else {
                    // 间隔太短：沿用上一帧已平滑的速率，避免尖峰
                    rxSpeed = avgTotal(0);
                    txSpeed = avgTotal(1);
                }
            }
            // 只有间隔足够才更新基准，避免短间隔污染下一次计算
            if (now - lastSnapMs >= 700) {
                lastSnapMs = now;
                lastRx = rx;
                lastTx = tx;
                lastIfaceSnap.clear();
                lastIfaceSnap.putAll(curSnap);
            }

            // 3) 扩展信息（温度/磁盘/WAN/设备列表）：每 5 次刷新查一次，避免每秒多条SSH命令
            tick++;
            if (tick == 1 || tick % 5 == 0) {
                try { int t = api.getCpuTemp(); cachedTemp = t < 0 ? "--" : t + "°C"; } catch (Exception ignored) {}
                try { cachedDisk = api.getDiskUsage(); } catch (Exception ignored) {}
                try { cachedDevices = api.getDhcpLeases(); } catch (Exception ignored) {}
                try { cachedModemLines = api.getModemInfoLines(); } catch (Exception ignored) {}
                try { cachedFreq = api.getCpuFreq(); } catch (Exception ignored) {}
            }
            // WAN IP 每秒读所选接口，保证点选切换后立即生效
            try { cachedWan = api.getIfIp(wanIface); } catch (Exception ignored) {}
            int deviceCount = cachedDevices.length();

            // 3.5) 模组信号：每秒实时刷新（与上面 5 秒一次的模块信息解耦）
            api.refreshSignal();

            // 4) WiFi 状态（部分路由无无线 ubus 接口，失败则显示无 WiFi，不影响其他指标）
            try { wifi = api.call("network.wireless", "status", null); }
            catch (Exception e) { wifi = new JSONObject(); status.append("WiFi状态失败: ").append(e.getMessage()).append("\n"); }

            // 5) 系统版本
            try { board = api.call("system", "board", null); }
            catch (Exception e) { board = new JSONObject(); }
            final String fw = board.optString("release", "");
            final String model = board.optString("model", "");

            final String fLoad = String.format("%.2f", load);
            final String fMemPct = memPct;
            final String fMemFree = memFree;
            final String fMemAvail = memAvail;
            final String fUp = OpenWrtApi.fmtUptime(uptime);
            final String fDev = String.valueOf(deviceCount);
            final String fTemp = cachedTemp;
            final String fDisk = cachedDisk;
            final String fRx = OpenWrtApi.fmtSpeed(rxSpeed);
            final String fTx = OpenWrtApi.fmtSpeed(txSpeed);
            final JSONObject netFinal = net;
            final JSONObject wifiFinal = wifi;
            final String fWan = cachedWan;
            final String fFreq = cachedFreq;
            final long fRxTotal = rx, fTxTotal = tx;
            final JSONArray devicesFinal = cachedDevices;
            final java.util.List<String> modemFinal = new java.util.ArrayList<>(cachedModemLines);
            final OpenWrtApi.ModemSignal signalFinal = api.getModemSignal();

            ui.post(() -> {
                setCards(fLoad, fMemPct, fMemFree, fMemAvail, fUp, fDev, fTemp, fFreq, fDisk);
                renderFlow();
                tvSpeed.setText("全部接口实时  ↓ " + fRx + "    ↑ " + fTx);
                tvRouteIp.setText("路由 " + api.getBaseUrl());
                renderSysInfo(fWan, fRxTotal, fTxTotal);
                renderSignal(signalFinal);
                renderModem(modemFinal);
                renderInterfaces(netFinal);
                renderWifi(wifiFinal);
                renderDevices(devicesFinal);
                // 有部分接口失败时，主状态仍显示"已连接"（数据已正常渲染），失败项放小字提示
                boolean partialFail = status.length() > 0;
                tvStatus.setText(partialFail ? "● 部分项不可用" : "● 已连接");
                tvStatus.setTextColor(Color.parseColor(partialFail ? "#EF6C00" : "#1B8A3A"));
                String tail = partialFail ? "  ·  部分功能不可用【点此诊断】" : "";
                tvUpdated.setText("实时刷新 1秒  ·  更新于 " + new java.text.SimpleDateFormat("HH:mm:ss").format(new java.util.Date())
                        + "  ·  固件 " + (fw.isEmpty() ? "OpenWrt" : fw)
                        + (model.isEmpty() ? "" : "  ·  " + model) + tail);
                tvUpdated.setTextColor(Color.parseColor(partialFail ? "#EF6C00" : "#5A6780"));
                tvUpdated.setTextSize(13);
                if (partialFail) tvUpdated.setOnClickListener(v -> showDiagnosis());
                else tvUpdated.setOnClickListener(null);
            });
            status.setLength(0);
        } catch (Exception e) {
            final String err = e.getMessage() == null ? "未知错误" : e.getMessage();
            ui.post(() -> {
                tvStatus.setText("● 连接失败");
                tvStatus.setTextColor(Color.parseColor("#D32F2F"));
                tvUpdated.setText("⚠ " + err + "   【点此诊断】");
                tvUpdated.setTextColor(Color.parseColor("#C62828"));
                tvUpdated.setTextSize(15);
                tvUpdated.setOnClickListener(v -> showDiagnosis());
            });
        }
    }

    /** 弹出诊断页：逐项显示登录/各ubus调用结果，定位卡在哪一步 */
    private void showDiagnosis() {
        final TextView tv = new TextView(this);
        tv.setText("诊断中，请稍候…");
        tv.setTextSize(15);
        tv.setTextColor(Color.parseColor("#1A2540"));
        tv.setPadding(dp(20), dp(20), dp(20), dp(20));
        android.widget.ScrollView sv = new android.widget.ScrollView(this);
        sv.addView(tv);

        new AlertDialog.Builder(this)
                .setTitle("连接诊断")
                .setView(sv)
                .setPositiveButton("关闭", null)
                .show();

        final OpenWrtApi diagApi = new OpenWrtApi(
                prefs.getString("host", ""),
                prefs.getString("user", "root"),
                prefs.getString("pass", ""));
        new Thread(() -> {
            final String result = diagApi.diagnose();
            ui.post(() -> tv.setText(result));
        }, "diag-worker").start();
    }

    /** 统计 DHCP 租约数量（通过 ubus luci 或直接读文件） */
    private int countDhcpLeases() {
        try {
            JSONObject leases = api.call("luci", "getDHCPLeases", null);
            if (leases != null && leases.has("result")) {
                Object r = leases.get("result");
                if (r instanceof JSONArray) return ((JSONArray) r).length();
            }
        } catch (Exception ignored) {
        }
        return -1;
    }

    private String pickKey(JSONObject o, String... names) {
        for (String n : names) if (o.has(n)) return n;
        return names[0];
    }

    private void renderInterfaces(JSONObject net) {
        llIfaces.removeAllViews();
        if (net == null) {
            llIfaces.addView(row("无法获取接口信息", Color.parseColor("#F44336"), 15));
            return;
        }
        Iterator<String> it = net.keys();
        while (it.hasNext()) {
            String name = it.next();
            JSONObject dev = net.optJSONObject(name);
            if (dev == null) continue;
            boolean up = dev.optBoolean("up", false);
            String mac = dev.optString("macaddr", "");
            JSONObject st = dev.optJSONObject("statistics");
            long rx = st == null ? 0 : (st.has("rx_bytes") ? st.optLong("rx_bytes") : 0);
            long tx = st == null ? 0 : (st.has("tx_bytes") ? st.optLong("tx_bytes") : 0);

            LinearLayout card = new LinearLayout(this);
            card.setOrientation(LinearLayout.HORIZONTAL);
            card.setBackground(glassDrawable("#FFFFFF"));
            card.setPadding(dp(16), dp(12), dp(16), dp(12));
            LinearLayout.LayoutParams cp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            cp.setMargins(0, 0, 0, dp(8));
            card.setLayoutParams(cp);

            TextView left = txt(name + "  " + (up ? "● UP" : "○ DOWN"), 16,
                    Color.parseColor(up ? "#1B8A3A" : "#C62828"), true);
            left.setGravity(Gravity.START);
            left.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

            TextView mid = txt("↓ " + OpenWrtApi.fmtBytes(rx) + "   ↑ " + OpenWrtApi.fmtBytes(tx), 15,
                    Color.parseColor("#33415C"), false);
            mid.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.2f));

            TextView right = txt("MAC " + mac, 13, Color.parseColor("#5A6780"), false);
            right.setGravity(Gravity.END);
            right.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

            card.addView(left);
            card.addView(mid);
            card.addView(right);
            llIfaces.addView(card);
        }
    }

    private void renderWifi(JSONObject wifi) {
        llWifi.removeAllViews();
        if (wifi == null) {
            llWifi.addView(row("无 WiFi 信息", Color.parseColor("#5A6780"), 15));
            return;
        }
        Iterator<String> it = wifi.keys();
        while (it.hasNext()) {
            String radio = it.next();
            JSONObject r = wifi.optJSONObject(radio);
            if (r == null) continue;
            boolean up = r.optBoolean("up", false);
            JSONArray in = r.optJSONArray("interfaces");
            String ssid = "";
            if (in != null && in.length() > 0) {
                JSONObject i0 = in.optJSONObject(0);
                if (i0 != null) {
                    ssid = i0.optString("ssid", "");
                    if (ssid.isEmpty() && i0.has("config")) {
                        ssid = i0.optJSONObject("config").optString("ssid", "");
                    }
                }
            }
            llWifi.addView(row(radio + "  " + (up ? "启用" : "关闭") + (ssid.isEmpty() ? "" : "   SSID: " + ssid),
                    Color.parseColor(up ? "#1B8A3A" : "#C62828"), 16));
        }
    }

    private void renderDevices(JSONArray devices) {
        llDevices.removeAllViews();
        if (devices == null || devices.length() == 0) {
            llDevices.addView(row("无在线设备", Color.parseColor("#5A6780"), 14));
            return;
        }
        for (int i = 0; i < devices.length(); i++) {
            JSONObject d = devices.optJSONObject(i);
            if (d == null) continue;
            String host = d.optString("hostname", "未知设备");
            String ip = d.optString("ip", "");
            String mac = d.optString("mac", "");
            llDevices.addView(row("● " + host + "   " + ip + "   " + mac,
                    Color.parseColor("#33415C"), 14));
        }
    }

    /** 渲染模组信号强度卡：4 格信号条 + 大字百分比 + dBm，颜色按强弱分级 */
    private void renderSignal(OpenWrtApi.ModemSignal s) {
        llSignal.removeAllViews();
        if (s == null || !s.valid()) {
            llSignal.addView(row("信号强度: 无数据", Color.parseColor("#5A6780"), 14));
            return;
        }
        int pct = s.pct;
        int color = pct >= 60 ? Color.parseColor("#1B8A3A")
                : (pct >= 30 ? Color.parseColor("#EF6C00") : Color.parseColor("#D32F2F"));
        String grade = pct >= 60 ? "信号强" : (pct >= 30 ? "信号一般" : "信号弱");

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.HORIZONTAL);
        card.setGravity(Gravity.CENTER_VERTICAL);
        card.setBackground(glassDrawable("#FFFFFF"));
        card.setPadding(dp(16), dp(12), dp(16), dp(12));
        LinearLayout.LayoutParams cp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        cp.setMargins(0, 0, 0, dp(8));
        card.setLayoutParams(cp);

        // 4 个信号格（从左到右递增高度，按强度点亮）
        LinearLayout bars = new LinearLayout(this);
        bars.setOrientation(LinearLayout.HORIZONTAL);
        bars.setGravity(Gravity.BOTTOM);
        int lit = pct >= 75 ? 4 : (pct >= 50 ? 3 : (pct >= 25 ? 2 : 1));
        for (int i = 0; i < 4; i++) {
            View bar = new View(this);
            int h = dp(7 + i * 6);
            bar.setLayoutParams(new LinearLayout.LayoutParams(dp(9), h));
            bar.setBackgroundColor(i < lit ? color : Color.parseColor("#D8DFE9"));
            bars.addView(bar, new LinearLayout.LayoutParams(dp(9), h));
        }
        LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        bp.setMargins(0, 0, dp(16), 0);
        bars.setLayoutParams(bp);
        card.addView(bars);

        // 大字百分比 + 等级
        TextView big = txt(pct + "%", 26, color, true);
        big.setGravity(Gravity.START);
        big.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        card.addView(big);

        TextView detail = txt(grade + (s.dbm != 0 ? "  ·  " + s.dbm + " dBm" : "")
                + (s.csq >= 0 ? "  ·  CSQ " + s.csq + "/31" : ""),
                13, Color.parseColor("#5A6780"), false);
        detail.setGravity(Gravity.END);
        detail.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.6f));
        card.addView(detail);

        llSignal.addView(card);
    }

    /** 渲染蜂窝模组信息（qmodem）：多项一行，浅色毛玻璃卡片 */
    private void renderModem(java.util.List<String> lines) {
        llModem.removeAllViews();
        if (lines == null || lines.isEmpty()) {
            llModem.addView(row("无 qmodem 信息", Color.parseColor("#5A6780"), 14));
            return;
        }
        // 两列排布，节省小屏空间
        LinearLayout cur = null;
        for (int i = 0; i < lines.size(); i++) {
            if (i % 2 == 0) {
                cur = new LinearLayout(this);
                cur.setOrientation(LinearLayout.HORIZONTAL);
                cur.setLayoutParams(new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
                llModem.addView(cur);
            }
            TextView t = txt(lines.get(i), 13, Color.parseColor("#33415C"), false);
            t.setGravity(Gravity.START);
            t.setSingleLine(true);
            t.setBackground(glassDrawable("#FFFFFF"));
            t.setPadding(dp(12), dp(9), dp(12), dp(9));
            LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(0,
                    LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            p.setMargins(0, 0, dp(6), dp(6));
            t.setLayoutParams(p);
            if (cur != null) cur.addView(t);
        }
    }

    private TextView row(String s, int color, int sp) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        t.setPadding(dp(16), dp(12), dp(16), dp(12));
        t.setBackground(glassDrawable("#FFFFFF"));
        return t;
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density);
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }
}
