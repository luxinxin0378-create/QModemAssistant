package com.example.openwrtmonitor;

import android.util.Log;

import com.jcraft.jsch.ChannelExec;
import com.jcraft.jsch.JSch;
import com.jcraft.jsch.JSchException;
import com.jcraft.jsch.Session;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.util.Iterator;

/**
 * OpenWrt 监控客户端（SSH + ubus 方案）。
 *
 * 为什么不用 JSON-RPC：OpenWrt 21.02+ 已移除 /cgi-bin/luci/rpc/* 接口，
 * 访问会返回 LuCI 主题(如 argon)的登录页 HTML 而非 JSON —— 正是本 App 遇到的报错。
 *
 * SSH 方案：OpenWrt 默认开启 dropbear(22端口)，root 密码即 LuCI 登录密码；
 * 通过 SSH 执行 `ubus call <object> <method>`，ubus 直接输出 JSON，稳定且不受主题影响。
 */
public class OpenWrtApi {

    public static class ApiException extends Exception {
        public ApiException(String msg) { super(msg); }
    }

    private final String user;
    private final String pass;
    private final String hostname;
    private final int port;
    private final String display;
    private Session session;
    private volatile String cachedModemSection = null;   // qmodem 实际 UCI 配置节名（探测一次后缓存）
    private static final String[] QMODEM_SECTION_GUESS = {"modem1", "modem", "4_1", "1_1", "main"};
    private volatile ModemSignal lastSignal = new ModemSignal();
    private volatile String cachedAtPort = null;         // 缓存成功的 AT 端口，保证每秒刷新只发一条 AT 命令

    /** 模组信号强度（供界面画直观信号条） */
    public static class ModemSignal {
        public int csq = -1;      // 0~31，99/未知为 -1
        public int dbm = 0;       // dBm，如 -51
        public int pct = 0;       // 0~100 百分比
        public String src = "";   // 来源：CSQ / RSRP / AT+CSQ
        public boolean valid() { return pct > 0 || csq >= 0 || dbm != 0; }
    }

    /** 获取最近一次刷新读到的信号强度 */
    public ModemSignal getModemSignal() { return lastSignal; }

    /**
     * 实时刷新信号强度（供主界面每秒调用）。
     * 只读信号相关的轻量方法（cell_info/info），没有则 AT+CSQ 兜底，更新 lastSignal。
     * 与每 5 秒一次的 getModemInfoLines() 解耦，让信号卡真正每秒变化。
     */
    public void refreshSignal() {
        String sec = detectModemSection();
        if (sec == null) return;
        java.util.Map<String, Object> flat = new java.util.LinkedHashMap<>();
        // 信号通常在 cell_info / info 中，只读这两个方法，减少开销
        String[] methods = {"cell_info", "info"};
        for (String method : methods) {
            try {
                String raw = runCommand("ubus call qmodem " + method
                        + " '{\"config_section\":\"" + sec + "\"}' 2>/dev/null");
                String json = extractJson(raw);
                if (json != null && json.length() > 2) {
                    flatten(new JSONObject(json), flat, "");
                }
            } catch (Exception ignored) {}
        }
        expandKeyValueArrays(flat);
        ModemSignal sig = parseSignalFromFlat(flat);
        if (!sig.valid()) {
            ModemSignal atSig = readSignalViaAt(sec); // AT+CSQ 兜底
            if (atSig != null) sig = atSig;
        }
        if (sig.valid()) lastSignal = sig;
    }

    private static int clampPct(int v) { return Math.max(0, Math.min(100, v)); }

    public OpenWrtApi(String host, String user, String pass) {
        this.user = user == null || user.isEmpty() ? "root" : user.trim();
        this.pass = pass == null ? "" : pass;
        String h = host == null ? "" : host.trim();
        h = h.replaceFirst("(?i)^https?://", "");
        int slash = h.indexOf('/');
        if (slash >= 0) h = h.substring(0, slash);
        h = h.replaceAll("\\s", "");
        String hostname = h;
        int port = 22;
        int colon = h.lastIndexOf(':');
        if (colon > 0 && colon < h.length() - 1) {
            try {
                port = Integer.parseInt(h.substring(colon + 1).trim());
                hostname = h.substring(0, colon);
            } catch (NumberFormatException ignored) {
                hostname = h;
            }
        }
        if (hostname.isEmpty()) hostname = "192.168.1.1";
        this.hostname = hostname;
        this.port = port;
        this.display = hostname + (port == 22 ? "" : ":" + port);
    }

    public String getBaseUrl() { return display; }

    /** 建立 SSH 连接并认证 */
    public void login() throws ApiException {
        try {
            if (session != null && session.isConnected()) session.disconnect();
            JSch jsch = new JSch();
            session = jsch.getSession(user, hostname, port);
            session.setPassword(pass);
            java.util.Properties cfg = new java.util.Properties();
            cfg.put("StrictHostKeyChecking", "no");
            cfg.put("UserKnownHostsFile", "/dev/null");
            cfg.put("PreferredAuthentications", "password,keyboard-interactive");
            session.setConfig(cfg);
            session.setTimeout(10000);
            session.connect(10000);
        } catch (JSchException e) {
            throw new ApiException("SSH连接失败: " + friendly(e.getMessage()));
        }
    }

    private void ensureConnected() throws ApiException {
        if (session == null || !session.isConnected()) login();
    }

    /** 调用 ubus：object.method -> `ubus call object method`，返回 ubus 输出的 JSON 对象 */
    public JSONObject call(String object, String method, JSONObject params) throws ApiException {
        ensureConnected();
        // luci.getDHCPLeases 不是标准 ubus 方法，读 /tmp/dhcp.leases 文件解析
        if ("luci".equals(object) && "getDHCPLeases".equals(method)) {
            String out = exec("cat /tmp/dhcp.leases 2>/dev/null");
            return parseDhcp(out);
        }
        String cmd = "ubus call " + object + " " + method;
        String out = exec(cmd);
        String json = extractJson(out);
        if (json == null) {
            throw new ApiException(object + "." + method + " 输出非JSON: " + brief(out));
        }
        try {
            return new JSONObject(json);
        } catch (JSONException e) {
            throw new ApiException(object + "." + method + " JSON解析失败: " + brief(json));
        }
    }

    // ==================== 控制类 API ====================

    /** 执行任意远程命令（返回 stdout），供控制功能使用 */
    public String runCommand(String cmd) throws ApiException {
        return exec(cmd);
    }

    /** 重启路由器 */
    public void reboot() throws ApiException {
        exec("sync; reboot >/dev/null 2>&1 &");
    }

    /** 设置某个 WiFi radio 的启用/关闭 */
    public void setWifiEnabled(String radio, boolean enable) throws ApiException {
        if (radio == null || radio.isEmpty()) throw new ApiException("radio 名为空");
        String val = enable ? "0" : "1";
        String cmd = "uci set wireless." + radio + ".disabled=" + val
                + " && uci commit wireless && wifi reload >/dev/null 2>&1";
        String out = exec(cmd);
        // uci 报错会在 stderr，用 runCommand 再确认一次配置值
        String check = exec("uci get wireless." + radio + ".disabled 2>/dev/null").trim();
        if (!check.isEmpty() && !check.equals(val)) {
            throw new ApiException("WiFi 开关未生效(读到 " + check + ")");
        }
    }

    /** 断开指定 MAC 的无线客户端（ban 30 秒） */
    public void kickDevice(String ifname, String mac) throws ApiException {
        if (mac == null || mac.isEmpty()) throw new ApiException("MAC 为空");
        // 找 hostapd 接口：优先用传入的 ifname，否则遍历所有 hostapd.*
        String target;
        if (ifname != null && !ifname.isEmpty()) {
            target = "hostapd." + ifname;
        } else {
            String list = exec("ubus list 2>/dev/null | grep '^hostapd\\.' | head -1").trim();
            if (list.isEmpty()) {
                // 备用：尝试常见接口名
                String probe = exec("ubus call hostapd.wlan0 get_clients 2>/dev/null").trim();
                if (!probe.contains("Command failed") && !probe.contains("not found")) {
                    target = "hostapd.wlan0";
                } else {
                    throw new ApiException("未找到 hostapd 接口(可能无WiFi客户端或已关闭WiFi)");
                }
            } else {
                target = list;
            }
        }
        String cmd = "ubus call " + target + " del_client '{\"addr\":\"" + mac
                + "\",\"ban_time\":30000,\"reason\":5,\"deauth\":true}'";
        exec(cmd);
    }

    /**
     * 获取 CPU 温度（摄氏度），失败返回 -1。
     * x86 路由器(如 Intel Atom)温度在 hwmon/coretemp；ARM 路由在 thermal_zone；
     * 5G CPE 模组机器可能只有 qmodem 模组温度。全部覆盖，取第一个合理值。
     */
    public int getCpuTemp() {
        // 1) Linux 标准温度节点：hwmon(coretemp, x86) + thermal_zone(ARM)，一次 SSH 抓全部取最大
        try {
            String raw = runCommand(
                    "cat /sys/class/hwmon/hwmon*/temp*_input /sys/class/thermal/thermal_zone*/temp 2>/dev/null");
            int t = parseSysTemp(raw);
            if (t > 0) return t;
        } catch (Exception ignored) {}
        // 2) lm-sensors 输出（部分 x86 机器）
        try {
            String raw = runCommand("sensors 2>/dev/null");
            int t = parseSensorsTemp(raw);
            if (t > 0) return t;
        } catch (Exception ignored) {}
        // 3) qmodem 模组温度（4G/5G 模组机器，没有 CPU 温度节点时）
        try {
            String sec = detectModemSection();
            if (sec != null) {
                String raw = runCommand("ubus call qmodem info '{\"config_section\":\"" + sec + "\"}' 2>/dev/null");
                int t = parseModemTemp(raw);
                if (t > 0) return t;
            }
        } catch (Exception ignored) {}
        return -1;
    }

    /** 解析 /sys/class/hwmon 和 thermal_zone 的温度（单位毫摄氏度），取合理最大值 */
    private static int parseSysTemp(String raw) {
        if (raw == null || raw.isEmpty()) return -1;
        java.util.List<Integer> vals = new java.util.ArrayList<>();
        for (String line : raw.split("\\s+")) {
            try {
                long v = Long.parseLong(line.trim());
                int t = (int) (v > 10000 ? v / 1000 : v);
                if (t >= 20 && t <= 110) vals.add(t);
            } catch (Exception ignored) {}
        }
        if (vals.isEmpty()) return -1;
        java.util.Collections.sort(vals);
        return vals.get(vals.size() - 1); // 取最高温（CPU 通常比环境传感器高）
    }

    /** 解析 sensors 命令输出里的 +53.0°C / 53 C 等（只取每行冒号后的当前温度，排除 high/crit 阈值） */
    private static int parseSensorsTemp(String raw) {
        if (raw == null || raw.isEmpty()) return -1;
        java.util.List<Integer> vals = new java.util.ArrayList<>();
        for (String line : raw.split("\\n")) {
            // 去掉括号里的 high/crit 阈值部分，只保留当前温度
            int paren = line.indexOf('(');
            String cur = paren > 0 ? line.substring(0, paren) : line;
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("\\+?(\\d{2,3})\\.?\\d*\\s*(?:°?C)").matcher(cur);
            if (m.find()) {
                try {
                    int t = Integer.parseInt(m.group(1));
                    if (t >= 20 && t <= 110) vals.add(t);
                } catch (Exception ignored) {}
            }
        }
        if (vals.isEmpty()) return -1;
        java.util.Collections.sort(vals);
        return vals.get(vals.size() - 1);
    }

    /**
     * 获取 CPU 频率（MHz）。x86: /proc/cpuinfo 的 cpu MHz；ARM: scaling_cur_freq。
     * 返回如 "1744MHz"，失败 "--"。
     */
    public String getCpuFreq() {
        // 1) x86: /proc/cpuinfo 的 "cpu MHz : 1744.000"，用 grep+cut（BusyBox 兼容性最好）
        try {
            String s = runCommand("grep -m1 'cpu MHz' /proc/cpuinfo 2>/dev/null | cut -d: -f2").trim();
            if (!s.isEmpty()) {
                double mhz = Double.parseDouble(s);
                if (mhz > 100 && mhz < 10000) return String.format("%.0fMHz", mhz);
            }
        } catch (Exception ignored) {}
        // 2) model name 里常带 @1.44GHz / @1744MHz，作为后备
        try {
            String s = runCommand("grep -m1 'model name' /proc/cpuinfo 2>/dev/null").trim();
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("@\\s*([0-9.]+)\\s*(GHz|MHz)", java.util.regex.Pattern.CASE_INSENSITIVE).matcher(s);
            if (m.find()) {
                double v = Double.parseDouble(m.group(1));
                boolean ghz = m.group(2).equalsIgnoreCase("GHz");
                double mhz = ghz ? v * 1000 : v;
                if (mhz > 100 && mhz < 10000) return String.format("%.0fMHz", mhz);
            }
        } catch (Exception ignored) {}
        // 3) ARM: scaling_cur_freq（单位 kHz）
        try {
            String s = runCommand("cat /sys/devices/system/cpu/cpu0/cpufreq/scaling_cur_freq 2>/dev/null").trim();
            if (!s.isEmpty()) {
                long khz = Long.parseLong(s);
                if (khz > 100000) return (khz / 1000) + "MHz";
            }
        } catch (Exception ignored) {}
        return "--";
    }

    /**
     * 探测 qmodem 插件在 /etc/config/qmodem 中的真实 UCI 配置节名。
     * 不同固件/插件版本节名不同（modem1 / 4_1 / 1_1 / NL668 等），写死必然读不到。
     * 探测顺序：uci show → 配置文件解析 → 常见名逐个验证，结果缓存。
     * 返回 null 表示机器上没有 qmodem 插件。
     */
    private String detectModemSection() {
        if (cachedModemSection != null) return cachedModemSection.isEmpty() ? null : cachedModemSection;
        String found = null;
        // 1) uci show qmodem：列出形如 qmodem.modem1=modem / qmodem.4_1=modem-device 的节
        try {
            String raw = runCommand("uci show qmodem 2>/dev/null");
            java.util.regex.Matcher m = java.util.regex.Pattern
                    .compile("qmodem\\.([A-Za-z0-9_]+)=modem(?:-device)?\\b")
                    .matcher(raw == null ? "" : raw);
            if (m.find()) found = m.group(1);
        } catch (Exception ignored) {}
        // 2) 直接解析 /etc/config/qmodem：config modem 'xxx' / config modem-device 'xxx'
        if (found == null) {
            try {
                String raw = runCommand("cat /etc/config/qmodem 2>/dev/null");
                java.util.regex.Matcher m = java.util.regex.Pattern
                        .compile("config\\s+modem(?:-device)?\\s+'([^']+)'")
                        .matcher(raw == null ? "" : raw);
                if (m.find()) found = m.group(1);
            } catch (Exception ignored) {}
        }
        // 3) 常见名逐个验证：能返回有效（非 error）JSON 才算有效节
        if (found == null) {
            for (String guess : QMODEM_SECTION_GUESS) {
                String raw = probeBaseInfo(guess);
                if (isModemData(raw)) { found = guess; break; }
            }
        }
        // 最终校验：无论从哪一步得到的节名，都必须能返回真实模块数据；
        // 只返回 error（如 "explicit valid modem section required"，即未插模块）视为无效
        if (found != null && !isModemData(probeBaseInfo(found))) {
            found = null;
        }
        cachedModemSection = found == null ? "" : found; // 空串表示探测过但无有效模块
        return found;
    }

    /** 探测某配置节的 base_info 原始输出 */
    private String probeBaseInfo(String sec) {
        try {
            return runCommand("ubus call qmodem base_info '{\"config_section\":\"" + sec + "\"}' 2>/dev/null");
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 判断 qmodem 返回是否为真实模块数据（排除 error 响应）。
     * 没插模块时插件返回 {"error":"explicit valid modem section required"}，
     * 这类响应不能当作有效节，否则界面会刷屏错误 JSON。
     */
    private boolean isModemData(String raw) {
        String json = extractJson(raw);
        if (json == null || json.length() <= 2) return false;
        String lower = json.toLowerCase();
        if (lower.contains("\"error\"") || lower.contains("explicit valid modem")
                || lower.contains("not found") || lower.contains("invalid")) return false;
        // 至少要有一个常见模块字段才算有效
        return lower.contains("imei") || lower.contains("model") || lower.contains("manufacturer")
                || lower.contains("vendor") || lower.contains("firmware") || lower.contains("revision")
                || lower.contains("name") || lower.contains("csq") || lower.contains("rssi")
                || lower.contains("band") || lower.contains("sim") || lower.contains("status");
    }

    /**
     * 读取 qmodem 插件的模组信息（原始 JSON 文本），供界面展示。
     * 自动探测配置节，聚合 base_info（厂商/型号/固件）+ info 的多个方法，取首个有效 JSON。
     */
    public String getModemInfoRaw() {
        String sec = detectModemSection();
        if (sec == null) return "";
        // base_info 字段最规整（厂商/型号/固件），优先；再取 info 综合信息
        String[] methods = {"base_info", "info"};
        for (String m : methods) {
            try {
                String raw = runCommand("ubus call qmodem " + m + " '{\"config_section\":\"" + sec + "\"}' 2>/dev/null");
                String json = extractJson(raw);
                if (json != null && json.length() > 2) return json;
            } catch (Exception ignored) {}
        }
        return "";
    }

    /** 供诊断/界面显示当前识别到的 qmodem 节名 */
    public String getModemSection() {
        String s = detectModemSection();
        return s == null ? "未检测到" : s;
    }

    /** 从 qmodem 输出文本里递归查找温度值（兼容 temp/temperature/QTEMP 等多种结构） */
    private static int parseModemTemp(String raw) {
        if (raw == null || raw.isEmpty()) return -1;
        try {
            String json = extractJson(raw);
            if (json != null) {
                int t = findTempRecursive(new JSONObject(json), 0);
                if (t > 0) return t;
            }
        } catch (Exception ignored) {}
        // AT+QTEMP:"mdm-q6-usr","53" 这类文本格式：抓 "数字" 里合理的温度
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("\"?(-?\\d{1,3})\"?").matcher(raw);
        java.util.List<Integer> candidates = new java.util.ArrayList<>();
        while (m.find()) {
            try {
                int v = Integer.parseInt(m.group(1));
                if (v >= 20 && v <= 100) candidates.add(v); // 模组温度通常 20~100
            } catch (Exception ignored) {}
        }
        if (candidates.isEmpty()) return -1;
        // 取中位数附近的稳定值：排序后取中间，避免个别传感器 -273/异常值
        java.util.Collections.sort(candidates);
        return candidates.get(candidates.size() / 2);
    }

    /** 递归遍历 JSON，找 key 含 temp 的数值（支持嵌套、字符串、数组） */
    private static int findTempRecursive(Object node, int depth) {
        if (node == null || depth > 8) return -1;
        if (node instanceof JSONObject) {
            JSONObject o = (JSONObject) node;
            Iterator<String> it = o.keys();
            while (it.hasNext()) {
                String k = it.next();
                Object v = o.opt(k);
                if (k.toLowerCase().contains("temp")) {
                    int t = toTemp(v);
                    if (t > 0) return t;
                }
                if (v instanceof JSONObject || v instanceof JSONArray) {
                    int t = findTempRecursive(v, depth + 1);
                    if (t > 0) return t;
                }
            }
        } else if (node instanceof JSONArray) {
            JSONArray a = (JSONArray) node;
            for (int i = 0; i < a.length(); i++) {
                Object v = a.opt(i);
                if (v instanceof JSONObject || v instanceof JSONArray) {
                    int t = findTempRecursive(v, depth + 1);
                    if (t > 0) return t;
                }
            }
        }
        return -1;
    }

    /** 把任意值转成合理温度（摄氏度），无效返回 -1 */
    private static int toTemp(Object v) {
        if (v == null) return -1;
        try {
            long n;
            if (v instanceof Number) n = ((Number) v).longValue();
            else n = Long.parseLong(v.toString().trim().split("\\s+")[0]);
            int t = (int) (n > 10000 ? n / 1000 : n);
            return (t >= -40 && t <= 125) ? t : -1;
        } catch (Exception e) {
            return -1;
        }
    }

    /**
     * 获取 qmodem 模组信息的可读摘要（厂商/型号/固件/信号/SIM/温度等）。
     * 自动探测配置节，聚合 base_info / info / cell_info / sim_info 多个 ubus 方法，
     * 递归摊平 JSON 后按友好顺序拼接，供界面一行行展示。
     */
    public java.util.List<String> getModemInfoLines() {
        java.util.List<String> lines = new java.util.ArrayList<>();
        String sec = detectModemSection();
        if (sec == null) {
            lines.add("未检测到 qmodem 插件");
            return lines;
        }

        // 聚合多个方法的字段
        java.util.Map<String, Object> flat = new java.util.LinkedHashMap<>();
        java.util.List<String> raws = new java.util.ArrayList<>();
        String[] methods = {"base_info", "info", "cell_info", "sim_info",
                "network_info", "get_imei", "get_mode", "get_current_band"};
        for (String method : methods) {
            try {
                String raw = runCommand("ubus call qmodem " + method
                        + " '{\"config_section\":\"" + sec + "\"}' 2>/dev/null");
                String json = extractJson(raw);
                if (json != null && json.length() > 2) {
                    raws.add(method + ": " + json);
                    flatten(new JSONObject(json), flat, "");
                }
            } catch (Exception ignored) {}
        }

        // 把 modem_info 里的 [{"key":"SIM Status","value":"..."}] 结构展开成普通字段
        expandKeyValueArrays(flat);

        if (flat.isEmpty() && raws.isEmpty()) {
            lines.add("qmodem 节 " + sec + " 无数据（插件未就绪）");
            return lines;
        }

        // 先从摊平字段里解析信号强度，写入 lastSignal 供界面画信号卡（不再作为普通文字行）
        ModemSignal sig = parseSignalFromFlat(flat);
        if (!sig.valid()) {
            ModemSignal atSig = readSignalViaAt(sec); // AT+CSQ 兜底
            if (atSig != null) sig = atSig;
        }
        lastSignal = sig;

        // 中文标签字典：按优先级顺序输出这些字段（信号类已从此处移除，交给信号卡展示）
        String[][] keys = {
                {"manufacturer", "厂商"}, {"vendor", "厂商"}, {"model", "型号"},
                {"name", "名称"}, {"platform", "平台"}, {"module_name", "模组名"},
                {"firmware_version", "固件版本"}, {"firmware", "固件版本"}, {"revision", "修订版本"},
                {"imei", "IMEI"}, {"iccid", "ICCID"}, {"phone_number", "号码"},
                {"temperature", "模组温度"}, {"temp", "模组温度"},
                {"operator", "运营商"}, {"carrier", "运营商"},
                {"network_mode", "网络模式"}, {"network_type", "网络类型"}, {"mode", "网络模式"},
                {"sim_status", "SIM状态"}, {"sim_state", "SIM状态"},
                {"registration", "注册状态"}, {"status", "状态"}, {"role", "角色"},
                {"rat", "制式"}, {"band", "频段"}, {"band_name", "频段"},
                {"channel", "频点"}, {"channel_type", "频点类型"}, {"pci", "PCI"},
                {"ul_bandwidth", "上行带宽"}, {"dl_bandwidth", "下行带宽"},
                {"rsrp", "RSRP"}, {"rsrq", "RSRQ"}, {"sinr", "SINR"}
        };
        java.util.Set<String> used = new java.util.HashSet<>();
        for (String[] kv : keys) {
            for (java.util.Map.Entry<String, Object> e : flat.entrySet()) {
                if (used.contains(e.getKey())) continue;
                String lk = leafKey(e.getKey()).toLowerCase();
                if (lk.equals(kv[0])) {
                    String val = String.valueOf(e.getValue());
                    if (val.length() > 40) val = val.substring(0, 40) + "…";
                    if (!val.isEmpty() && !"null".equals(val)) {
                        lines.add(kv[1] + ": " + val);
                        used.add(e.getKey());
                        break;
                    }
                }
            }
        }

        // 处理 modem_info[key/value] 展开出来的中文键（如 "SIM Status" -> "SIM状态"）
        appendNamedValues(flat, used, lines);

        // 剩余未识别字段：过滤纯元数据噪音，其余翻译成中文或原名展示
        int extra = 0;
        for (java.util.Map.Entry<String, Object> e : flat.entrySet()) {
            if (used.contains(e.getKey())) continue;
            String val = String.valueOf(e.getValue());
            if (val.isEmpty() || "null".equals(val)) continue;
            String k = leafKey(e.getKey());
            if (isNoiseKey(k)) continue; // 过滤 full_name/type/class 等元数据
            if (val.length() > 30) val = val.substring(0, 30) + "…";
            lines.add(labelOf(k) + ": " + val);
            used.add(e.getKey());
            if (++extra >= 12) break;
        }
        if (lines.isEmpty() && !raws.isEmpty()) {
            lines.add("qmodem 节 " + sec + " 原始返回（供识别）:");
            for (String r : raws) {
                int max = 80;
                for (int i = 0; i < r.length(); i += max) {
                    lines.add("  " + r.substring(i, Math.min(i + max, r.length())));
                }
                if (lines.size() > 40) break;
            }
        }
        if (lines.isEmpty()) lines.add("qmodem 节 " + sec + " 已连接（无可读字段）");
        return lines;
    }

    /** 取 a.b.c 的最后一段 */
    private static String leafKey(String k) {
        int dot = k.lastIndexOf('.');
        return dot >= 0 ? k.substring(dot + 1) : k;
    }

    /** 纯元数据噪音字段，不展示 */
    private static boolean isNoiseKey(String k) {
        String l = k.toLowerCase();
        return l.equals("full_name") || l.equals("class") || l.equals("class_origin")
                || l.equals("type") || l.equals("key") || l.equals("value")
                || l.equals("name_key") || l.equals("field") || l.equals("id");
    }

    /** 已知字段的中文名映射（用于剩余字段展示） */
    private static String labelOf(String k) {
        String[][] m = {
                {"ecm", "ECM模式"}, {"rndis", "RNDIS模式"}, {"ncm", "NCM模式"},
                {"qmi", "QMI模式"}, {"mbim", "MBIM模式"}, {"platform", "平台"},
                {"full_name", "全称"}, {"enabled", "启用"}
        };
        for (String[] kv : m) if (kv[0].equalsIgnoreCase(k)) return kv[1];
        return k;
    }

    /** 把 modem_info 里的 [{"key":"SIM Status","value":"Ready"}] 展开：key 作字段名，value 作值 */
    private static void expandKeyValueArrays(java.util.Map<String, Object> flat) {
        java.util.List<String> toRemove = new java.util.ArrayList<>();
        java.util.Map<String, Object> toAdd = new java.util.LinkedHashMap<>();
        for (java.util.Map.Entry<String, Object> e : flat.entrySet()) {
            String v = String.valueOf(e.getValue()).trim();
            if (!v.startsWith("[")) continue;
            try {
                JSONArray a = new JSONArray(v);
                boolean allKV = a.length() > 0;
                for (int i = 0; i < a.length(); i++) {
                    Object o = a.opt(i);
                    if (!(o instanceof JSONObject) || !((JSONObject) o).has("key")) { allKV = false; break; }
                }
                if (!allKV) continue;
                String prefix = e.getKey();
                for (int i = 0; i < a.length(); i++) {
                    JSONObject item = a.optJSONObject(i);
                    String key = item.optString("key");
                    Object val = item.has("value") ? item.opt("value") : item.opt("val");
                    if (key.isEmpty() || val == null) continue;
                    toAdd.put(prefix + "." + key, val);
                }
                toRemove.add(e.getKey());
            } catch (Exception ignored) {}
        }
        for (String k : toRemove) flat.remove(k);
        flat.putAll(toAdd);
    }

    /** 展开出来的中文键（如 "SIM Status"/"Network Type"）转成中文标签输出 */
    private static void appendNamedValues(java.util.Map<String, Object> flat, java.util.Set<String> used,
                                          java.util.List<String> lines) {
        String[][] named = {
                {"SIM Status", "SIM状态"}, {"Network Type", "网络类型"}, {"Signal Strength", "信号强度"},
                {"Operator", "运营商"}, {"Registration", "注册状态"}, {"Band", "频段"},
                {"RSRP", "RSRP"}, {"RSRQ", "RSRQ"}, {"SINR", "SINR"}, {"RSSI", "RSSI"}
        };
        for (String[] kv : named) {
            for (java.util.Map.Entry<String, Object> e : flat.entrySet()) {
                if (used.contains(e.getKey())) continue;
                String lk = leafKey(e.getKey()).toLowerCase().trim();
                if (lk.equals(kv[0].toLowerCase())) {
                    String val = String.valueOf(e.getValue());
                    if (val.length() > 40) val = val.substring(0, 40) + "…";
                    if (!val.isEmpty() && !"null".equals(val)) {
                        lines.add(kv[1] + ": " + val);
                        used.add(e.getKey());
                        break;
                    }
                }
            }
        }
    }

    /** 从摊平字段里解析信号强度；CSQ / RSRP / RSSI 都能换算成百分比 */
    private static ModemSignal parseSignalFromFlat(java.util.Map<String, Object> flat) {
        ModemSignal s = new ModemSignal();
        for (java.util.Map.Entry<String, Object> e : flat.entrySet()) {
            String k = leafKey(e.getKey()).toLowerCase().trim();
            String v = String.valueOf(e.getValue()).trim();
            try {
                if (k.equals("csq")) {
                    int csq = Integer.parseInt(v.replaceAll("[^0-9].*", ""));
                    if (csq <= 31) s.csq = csq;
                } else if (k.equals("rsrp")) {
                    int d = Integer.parseInt(v.replaceAll("[^0-9-].*", ""));
                    if (d >= -150 && d < 0) s.dbm = d;
                } else if (k.equals("rssi")) {
                    int d = Integer.parseInt(v.replaceAll("[^0-9-].*", ""));
                    if (d >= -150 && d < 0 && s.dbm == 0) s.dbm = d;
                }
            } catch (Exception ignored) {}
        }
        if (s.csq >= 0) {
            s.dbm = -113 + s.csq * 2;
            s.pct = clampPct(s.csq * 3);
            s.src = "CSQ";
        } else if (s.dbm != 0) {
            s.pct = clampPct((s.dbm + 113) * 100 / 62); // -113→0%, -51→100%
            s.src = "RSRP";
        }
        return s;
    }

    /** 通过 qmodem send_at 发送 AT+CSQ 读取信号（返回结构化 ModemSignal） */
    private ModemSignal readSignalViaAt(String sec) {
        // 已探测到可用端口时优先直接用它，避免每秒扫描全部端口
        String[] ports;
        if (cachedAtPort != null) {
            ports = new String[]{cachedAtPort, "/dev/ttyUSB2", "/dev/ttyUSB1",
                    "/dev/ttyUSB0", "/dev/ttyACM0", "/dev/modem"};
        } else {
            ports = new String[]{"/dev/ttyUSB2", "/dev/ttyUSB1", "/dev/ttyUSB0", "/dev/ttyACM0", "/dev/modem"};
        }
        for (String port : ports) {
            try {
                String cmd = "ubus call qmodem send_at '{\"config_section\":\"" + sec
                        + "\",\"params\":{\"at\":\"AT+CSQ\",\"port\":\"" + port + "\"}}' 2>/dev/null";
                String raw = runCommand(cmd);
                java.util.regex.Matcher m = java.util.regex.Pattern
                        .compile("\\+CSQ:\\s*(\\d{1,2})\\s*,\\s*(\\d{1,2})").matcher(raw);
                if (m.find()) {
                    int csq = Integer.parseInt(m.group(1));
                    cachedAtPort = port; // 记住可用端口，之后每秒直连
                    ModemSignal s = new ModemSignal();
                    s.csq = csq;
                    s.dbm = (csq >= 99) ? -113 : (-113 + csq * 2);
                    s.pct = (csq >= 99) ? 0 : clampPct(csq * 3);
                    s.src = "AT+CSQ";
                    return s;
                }
            } catch (Exception ignored) {}
        }
        return null;
    }

    /** 递归把 JSON 摊平成 key.value -> value 的映射（字符串若是 JSON 也继续拆） */
    private static void flatten(JSONObject o, java.util.Map<String, Object> out, String prefix) {
        Iterator<String> it = o.keys();
        while (it.hasNext()) {
            String k = it.next();
            Object v = o.opt(k);
            String full = prefix.isEmpty() ? k : prefix + "." + k;
            if (v instanceof JSONObject) {
                flatten((JSONObject) v, out, full);
            } else if (v instanceof JSONArray) {
                JSONArray a = (JSONArray) v;
                if (a.length() == 1 && a.opt(0) instanceof JSONObject) flatten((JSONObject) a.opt(0), out, full);
                else if (a.length() == 1 && a.opt(0) instanceof String) flattenString(a.optString(0), out, full);
                else out.put(full, a.toString());
            } else if (v instanceof String && ((String) v).trim().startsWith("{")) {
                // 有些固件把子结构塞进 JSON 字符串，例如 "info":"{\"rsrp\":-95,...}"
                flattenString((String) v, out, full);
            } else if (v != null && !JSONObject.NULL.equals(v)) {
                out.put(full, v);
            }
        }
    }

    /** 把一段可能是 JSON 的字符串拆开摊平；不是合法 JSON 就当普通值存储 */
    private static void flattenString(String s, java.util.Map<String, Object> out, String prefix) {
        if (s == null) return;
        String t = s.trim();
        if (t.startsWith("{")) {
            try {
                flatten(new JSONObject(t), out, prefix);
                return;
            } catch (Exception ignored) {}
        }
        if (t.startsWith("[")) {
            try {
                JSONArray a = new JSONArray(t);
                if (a.length() == 1 && a.opt(0) instanceof JSONObject) {
                    flatten((JSONObject) a.opt(0), out, prefix);
                    return;
                }
            } catch (Exception ignored) {}
        }
        out.put(prefix, s);
    }

    /** 获取根分区/overlay 磁盘使用率，如 "42%" */
    public String getDiskUsage() {
        try {
            String s = exec("df -h /overlay 2>/dev/null | tail -1").trim();
            if (s.isEmpty()) s = exec("df -h / 2>/dev/null | tail -1").trim();
            if (s.isEmpty()) return "--";
            String[] p = s.split("\\s+");
            for (String x : p) if (x.endsWith("%")) return x;
            return "--";
        } catch (Exception e) {
            return "--";
        }
    }

    /** 获取 WAN 口 IP */
    public String getWanIp() {
        try {
            JSONObject wan = call("network.interface.wan", "status", null);
            JSONArray a = wan.optJSONArray("ipv4-address");
            if (a != null && a.length() > 0) {
                String ip = a.optJSONObject(0).optString("address", "");
                if (!ip.isEmpty()) return ip;
            }
        } catch (Exception ignored) {}
        try {
            String s = exec("ip -4 addr show dev wan 2>/dev/null | grep -o 'inet [0-9.]*' | head -1").trim();
            if (!s.isEmpty()) return s.replace("inet ", "");
        } catch (Exception ignored) {}
        return "--";
    }

    /** 获取指定接口的 IPv4 地址（支持设备名如 eth0/br-lan/pppoe-wan，也支持逻辑接口名如 wan/lan） */
    public String getIfIp(String iface) {
        if (iface == null || iface.trim().isEmpty()) return "--";
        String name = iface.trim();
        if ("wan".equalsIgnoreCase(name)) return getWanIp();
        // 优先：按设备名读取（interface 列表里的 eth0 等就是设备名）
        try {
            String s = exec("ip -4 addr show dev " + name + " 2>/dev/null | grep -o 'inet [0-9.]*' | head -1").trim();
            if (!s.isEmpty()) return s.replace("inet ", "");
        } catch (Exception ignored) {}
        // 后备：按逻辑接口名走 ubus（wan/lan/wwan 等）
        try {
            JSONObject o = call("network.interface." + name, "status", null);
            JSONArray a = o.optJSONArray("ipv4-address");
            if (a != null && a.length() > 0) {
                String ip = a.optJSONObject(0).optString("address", "");
                if (!ip.isEmpty()) return ip;
            }
        } catch (Exception ignored) {}
        return "--";
    }

    /** 获取详细 DHCP 租约列表（hostname/ip/mac） */
    public JSONArray getDhcpLeases() {
        JSONArray arr = new JSONArray();
        try {
            String out = exec("cat /tmp/dhcp.leases 2>/dev/null");
            for (String line : out.split("\n")) {
                String[] p = line.trim().split("\\s+");
                if (p.length >= 4) {
                    JSONObject o = new JSONObject();
                    try {
                        String host = p[3];
                        o.put("hostname", "*".equals(host) || host.isEmpty() ? "未知设备" : host);
                        o.put("ip", p[2]);
                        o.put("mac", p[1]);
                        arr.put(o);
                    } catch (JSONException ignored) {}
                }
            }
        } catch (Exception ignored) {}
        return arr;
    }

    /** 获取所有 hostapd 无线接口名（用于踢设备） */
    public String[] getWifiIfnames() {
        try {
            String out = exec("ubus list 2>/dev/null | grep '^hostapd\\.' | sed 's/^hostapd\\.//'").trim();
            if (out.isEmpty()) return new String[0];
            return out.split("\\s+");
        } catch (Exception e) {
            return new String[0];
        }
    }

    /** 执行远程命令，返回 stdout */
    private String exec(String cmd) throws ApiException {
        ChannelExec ch = null;
        try {
            ensureConnected();
            ch = (ChannelExec) session.openChannel("exec");
            ch.setCommand(cmd);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            ByteArrayOutputStream err = new ByteArrayOutputStream();
            ch.setOutputStream(out);
            ch.setErrStream(err);
            ch.connect(8000);
            long deadline = System.currentTimeMillis() + 10000;
            while (!ch.isClosed() && System.currentTimeMillis() < deadline) {
                try { Thread.sleep(40); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); break; }
            }
            if (!ch.isClosed()) {
                throw new ApiException("命令超时: " + cmd);
            }
            String so = new String(out.toByteArray(), java.nio.charset.StandardCharsets.UTF_8);
            String se = new String(err.toByteArray(), java.nio.charset.StandardCharsets.UTF_8);
            int rc = ch.getExitStatus();
            if (rc != 0 && so.trim().isEmpty()) {
                throw new ApiException("命令失败(" + rc + "): " + brief(se));
            }
            return so;
        } catch (JSchException e) {
            // 连接掉了，下次重连
            session = null;
            throw new ApiException("SSH执行失败: " + friendly(e.getMessage()));
        } finally {
            if (ch != null) ch.disconnect();
        }
    }

    /** 逐步诊断，返回可读结果 */
    public String diagnose() {
        StringBuilder sb = new StringBuilder();
        sb.append("目标: ").append(display).append(" (SSH)\n");
        sb.append("账号: ").append(user).append("\n\n");
        try {
            login();
            sb.append("[OK] SSH连接与登录成功\n");
        } catch (Exception e) {
            sb.append("[失败] SSH连接 → ").append(e.getMessage()).append("\n");
            sb.append("\n可能原因:\n");
            sb.append("· 路由器SSH未开启(系统→管理权→SSH)\n");
            sb.append("· 密码错误(root密码=登录密码)\n");
            sb.append("· IP不对/不在同一网络\n");
            return sb.toString();
        }
        String[][] tests = {
                {"system", "info"},
                {"network.device", "status"},
                {"network.wireless", "status"},
                {"system", "board"},
                {"luci", "getDHCPLeases"}
        };
        for (String[] t : tests) {
            try {
                JSONObject d = call(t[0], t[1], null);
                sb.append("[OK] ").append(t[0]).append(".").append(t[1])
                        .append(" → ").append(d.length()).append("项\n");
            } catch (Exception e) {
                sb.append("[失败] ").append(t[0]).append(".").append(t[1])
                        .append(" → ").append(e.getMessage()).append("\n");
            }
        }
        // qmodem 逐项诊断：节名 + 各方法输出
        sb.append("\n-- QModem --\n");
        String sec = detectModemSection();
        sb.append("配置节: ").append(sec == null ? "未检测到插件" : sec).append("\n");
        if (sec != null) {
            String[] qm = {"base_info", "info", "cell_info", "sim_info"};
            for (String method : qm) {
                try {
                    String raw = runCommand("ubus call qmodem " + method
                            + " '{\"config_section\":\"" + sec + "\"}' 2>/dev/null").trim();
                    if (raw.isEmpty()) raw = "(空输出)";
                    else if (raw.length() > 160) raw = raw.substring(0, 160) + "…";
                    sb.append("[").append(method).append("] ").append(raw.replace("\n", " ")).append("\n");
                } catch (Exception e) {
                    sb.append("[").append(method).append("] 失败: ").append(e.getMessage()).append("\n");
                }
            }
        }
        return sb.toString();
    }

    /** 从 ubus 输出里截取 JSON（有时前面会混入 warning 文本） */
    private static String extractJson(String s) {
        if (s == null) return null;
        int start = s.indexOf('{');
        int end = s.lastIndexOf('}');
        if (start >= 0 && end > start) return s.substring(start, end + 1);
        return null;
    }

    /** 解析 /tmp/dhcp.leases：每行 "时间戳 mac ip 主机名 clientid" */
    private static JSONObject parseDhcp(String out) {
        JSONArray arr = new JSONArray();
        if (out != null) {
            for (String line : out.split("\n")) {
                String[] p = line.trim().split("\\s+");
                if (p.length >= 4) {
                    JSONObject o = new JSONObject();
                    try {
                        o.put("hostname", p[3]);
                        o.put("ip", p[2]);
                        o.put("mac", p[1]);
                        arr.put(o);
                    } catch (JSONException ignored) {}
                }
            }
        }
        JSONObject r = new JSONObject();
        try { r.put("result", arr); } catch (JSONException ignored) {}
        return r;
    }

    private static String friendly(String m) {
        if (m == null) return "未知错误";
        String s = m.toLowerCase();
        if (s.contains("auth fail") || s.contains("authentication")) return "账号或密码错误";
        if (s.contains("connection refused")) return "连接被拒绝(SSH未开启或端口错)";
        if (s.contains("timed out") || s.contains("timeout")) return "连接超时";
        if (s.contains("unknownhost") || s.contains("unknown host")) return "找不到主机，检查IP";
        if (s.contains("no route") || s.contains("unreachable")) return "网络不可达";
        return m;
    }

    private static String brief(String s) {
        if (s == null) return "";
        s = s.trim().replace("\n", " ");
        return s.length() > 100 ? s.substring(0, 100) + "..." : s;
    }

    public static String fmtBytes(long b) {
        if (b < 1024) return b + " B";
        if (b < 1024L * 1024) return String.format("%.1f KB", b / 1024.0);
        if (b < 1024L * 1024 * 1024) return String.format("%.1f MB", b / (1024.0 * 1024));
        return String.format("%.2f GB", b / (1024.0 * 1024 * 1024));
    }

    public static String fmtSpeed(long bps) {
        if (bps < 1024) return bps + " B/s";
        if (bps < 1024L * 1024) return String.format("%.1f KB/s", bps / 1024.0);
        return String.format("%.2f MB/s", bps / (1024.0 * 1024));
    }

    public static String fmtUptime(long s) {
        long d = s / 86400, h = (s % 86400) / 3600, m = (s % 3600) / 60;
        if (d > 0) return d + "天 " + h + "小时";
        if (h > 0) return h + "小时 " + m + "分";
        return m + "分钟";
    }
}
