package com.example.openwrtmonitor;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Rect;
import android.os.Bundle;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

/**
 * 路由器配置页。独立全屏 Activity，专治小屏（如 600x360）：
 * - ScrollView 可滚动，内容再多也不怕
 * - adjustResize 键盘弹出时压缩布局
 * - 输入框聚焦时自动滚动到可见区域
 */
public class ConfigActivity extends Activity {

    public static final String EXTRA_FIRST = "firstTime";
    private static final String PREF = "owm_conf";

    private SharedPreferences prefs;
    private ScrollView scroll;
    private LinearLayout content; // 提升为成员变量，buildField 直接往里加子View
    private EditText etHost, etUser, etPass, etFactor;
    private boolean firstTime;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences(PREF, Context.MODE_PRIVATE);
        firstTime = getIntent().getBooleanExtra(EXTRA_FIRST, false);

        // 关键：键盘弹出时调整布局，配合 ScrollView 让输入框始终可用
        getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);

        buildUi();
    }

    private void buildUi() {
        int pad = dp(20);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.parseColor("#0F1420"));

        scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(pad, dp(20), pad, dp(40));

        TextView title = new TextView(this);
        title.setText("路由器连接设置");
        title.setTextSize(22);
        title.setTextColor(Color.WHITE);
        title.setGravity(Gravity.CENTER);
        title.getPaint().setFakeBoldText(true);
        title.setPadding(0, 0, 0, dp(6));
        content.addView(title);

        TextView tip = new TextView(this);
        tip.setText("填写 OpenWrt 后台的登录信息，保存后自动连接");
        tip.setTextSize(13);
        tip.setTextColor(Color.parseColor("#7C889E"));
        tip.setGravity(Gravity.CENTER);
        tip.setPadding(0, 0, 0, dp(18));
        content.addView(tip);

        etHost = buildField("① 路由器地址", "例如 192.168.1.1",
                prefs.getString("host", "192.168.1.1"),
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        etUser = buildField("② 账号 / 用户名", "例如 root",
                prefs.getString("user", "root"),
                InputType.TYPE_CLASS_TEXT);
        etPass = buildField("③ 密码（明文显示，方便确认）", "OpenWrt 后台登录密码",
                prefs.getString("pass", ""),
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD);

        // 网速校准倍数：USB 蜂窝网卡统计口径可能与手机测速差一倍，用户可自行校准
        TextView factorTip = new TextView(this);
        factorTip.setText("④ 网速校准倍数（可选，默认 1.0）");
        factorTip.setTextSize(16);
        factorTip.setTextColor(Color.parseColor("#7FD1FF"));
        factorTip.getPaint().setFakeBoldText(true);
        factorTip.setPadding(dp(2), dp(6), 0, dp(2));
        content.addView(factorTip);

        TextView factorDesc = new TextView(this);
        factorDesc.setText("实测若显示是手机测速的 2 倍，填 0.5 即可对齐；一般保持 1.0");
        factorDesc.setTextSize(12);
        factorDesc.setTextColor(Color.parseColor("#7C889E"));
        factorDesc.setPadding(dp(2), 0, 0, dp(6));
        content.addView(factorDesc);

        etFactor = new EditText(this);
        etFactor.setHint("例如 1.0 或 0.5");
        etFactor.setText(prefs.getString("speed_factor", "1.0"));
        etFactor.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL);
        etFactor.setTextSize(17);
        etFactor.setTextColor(Color.parseColor("#E8EDF5"));
        etFactor.setHintTextColor(Color.parseColor("#8895A8"));
        etFactor.setBackgroundColor(Color.parseColor("#2A3550"));
        etFactor.setPadding(dp(14), dp(14), dp(14), dp(14));
        etFactor.setMinHeight(dp(52));
        etFactor.setSingleLine(true);
        LinearLayout.LayoutParams fp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        fp.setMargins(0, 0, 0, dp(10));
        etFactor.setLayoutParams(fp);
        content.addView(etFactor);

        Button btnSave = new Button(this);
        btnSave.setText("保存并连接");
        btnSave.setTextSize(17);
        btnSave.setTextColor(Color.WHITE);
        btnSave.setBackgroundColor(Color.parseColor("#2E7D5B"));
        btnSave.setMinHeight(dp(52));
        btnSave.setAllCaps(false);
        LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        bp.setMargins(0, dp(12), 0, dp(10));
        btnSave.setLayoutParams(bp);
        btnSave.setOnClickListener(v -> save());
        content.addView(btnSave);

        Button btnCancel = new Button(this);
        btnCancel.setText("取消");
        btnCancel.setTextSize(15);
        btnCancel.setTextColor(Color.parseColor("#9AA4B2"));
        btnCancel.setBackgroundColor(Color.parseColor("#2A3550"));
        btnCancel.setMinHeight(dp(46));
        btnCancel.setAllCaps(false);
        btnCancel.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        btnCancel.setOnClickListener(v -> {
            setResult(RESULT_CANCELED);
            finish();
        });
        content.addView(btnCancel);

        scroll.addView(content, new ScrollView.LayoutParams(
                ScrollView.LayoutParams.MATCH_PARENT, ScrollView.LayoutParams.WRAP_CONTENT));
        root.addView(scroll, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        setContentView(root);
    }

    /** 标签在上、输入框在下，输入框加大方便触屏点击 */
    private EditText buildField(String label, String hint, String def, int type) {
        TextView tv = new TextView(this);
        tv.setText(label);
        tv.setTextSize(16);
        tv.setTextColor(Color.parseColor("#7FD1FF"));
        tv.getPaint().setFakeBoldText(true);
        tv.setPadding(dp(2), dp(6), 0, dp(6));
        content.addView(tv);

        EditText e = new EditText(this);
        e.setHint(hint);
        e.setText(def);
        e.setInputType(type);
        e.setTextSize(17);
        e.setTextColor(Color.parseColor("#E8EDF5"));
        e.setHintTextColor(Color.parseColor("#8895A8"));
        e.setBackgroundColor(Color.parseColor("#2A3550"));
        e.setPadding(dp(14), dp(14), dp(14), dp(14));
        e.setMinHeight(dp(52));
        e.setSingleLine(true);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 0, 0, dp(10));
        e.setLayoutParams(lp);
        // 聚焦时自动滚动到可见区域，键盘弹出也能看到正在输入的框
        e.setOnFocusChangeListener((v, hasFocus) -> {
            if (hasFocus) {
                v.post(() -> {
                    Rect r = new Rect();
                    v.getDrawingRect(r);
                    v.requestRectangleOnScreen(r, true);
                });
            }
        });
        content.addView(e);
        return e;
    }

    private void save() {
        String h = etHost.getText().toString().trim();
        String u = etUser.getText().toString().trim();
        String p = etPass.getText().toString();
        if (h.isEmpty()) {
            toast("请输入路由器地址");
            return;
        }
        // 校准倍数：只接受 0.01~100 的正数，非法值回退 1.0
        String fs = etFactor.getText().toString().trim();
        float factor = 1.0f;
        try {
            if (!fs.isEmpty()) factor = Float.parseFloat(fs);
        } catch (NumberFormatException ignored) {
            factor = 1.0f;
        }
        if (factor < 0.01f || factor > 100f) factor = 1.0f;
        prefs.edit().putString("host", h).putString("user", u).putString("pass", p)
                .putString("speed_factor", String.valueOf(factor)).apply();
        setResult(RESULT_OK);
        finish();
    }

    @Override
    public void onBackPressed() {
        setResult(RESULT_CANCELED);
        super.onBackPressed();
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density);
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }
}
