package com.runpilot.app;

import android.accessibilityservice.AccessibilityService;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 乐跑步数闭环观测器（v3.37，无 root / 无 Xposed 可用）。
 *
 * 无障碍服务在乐跑界面读取「步数」显示值，写入
 * /sdcard/Download/runpilot_lepao_steps.txt（保留最近 30 行）。
 * 它与 /sdcard/Download/runpilot_vibe_diag.txt（本机物理执行器自检）
 * 对照，直接回答「乐跑到底有没有在数步」：
 *   - steps 增长 → 步数问题已解决，保持当前通道；
 *   - 自检 OK 但 steps 不涨 → 说明客户端计步与服务端/界面不同步，
 *     按诊断调整 step_profile.json 热更参数即可。
 *
 * 只读界面，不点击、不修改任何目标 App 数据，节流 1 秒且仅在数值变化时落盘。
 */
public final class LepaoStepObserver {

    private static final String DIAG_FILE = "/sdcard/Download/runpilot_lepao_steps.txt";
    private static final int KEEP_LINES = 30;
    private static final long THROTTLE_MS = 1000L;

    private static final Pattern P_LABEL = Pattern.compile(
            "(?:步数|总计步数|累计步数|已跑步数|步)\\s*[:：]?\\s*(\\d{1,6})");
    private static final Pattern P_TRAIL = Pattern.compile(
            "(\\d{1,6})\\s*(?:步|steps?)", Pattern.CASE_INSENSITIVE);

    private static volatile int lastSteps = -1;
    private static volatile long lastWriteMs = 0L;
    private static volatile long lastChangeMs = 0L;
    private static volatile String lastSource = "none";

    private LepaoStepObserver() { }

    public static int lastSteps() { return lastSteps; }
    public static long lastChangeMs() { return lastChangeMs; }
    public static String lastSource() { return lastSource; }

    public static void observe(AccessibilityEvent event, AccessibilityService service) {
        if (event == null || service == null) return;
        CharSequence pkg = event.getPackageName();
        if (pkg == null || !pkg.toString().toLowerCase(Locale.ROOT).contains("lptiyu")) return;
        long now = System.currentTimeMillis();
        if (now - lastWriteMs < THROTTLE_MS) return;

        String best = extract(event, service);
        if (best == null) return;
        int value;
        try {
            value = Integer.parseInt(best);
        } catch (Throwable ignored) {
            return;
        }
        if (value < 0 || value > 200000) return;
        // 单调递增保护：界面重启/切页时不要回退
        if (lastSteps >= 0 && value < lastSteps) return;
        if (value == lastSteps) return;
        int delta = lastSteps >= 0 ? (value - lastSteps) : 0;
        lastSteps = value;
        lastChangeMs = now;
        lastWriteMs = now;
        lastSource = event.getEventType() == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED
                ? "text-changed" : "window";
        append("steps=" + value + " delta=+" + delta + " src=" + lastSource);
    }

    private static String extract(AccessibilityEvent event, AccessibilityService service) {
        // 1) 事件自带文本优先（开销最低）
        List<CharSequence> texts = event.getText();
        if (texts != null) {
            for (CharSequence cs : texts) {
                String hit = matchLabel(cs == null ? "" : cs.toString());
                if (hit != null) return hit;
            }
        }
        // 2) 遍历窗口节点，找「步数」标签紧邻的纯数字
        AccessibilityNodeInfo root = service.getRootInActiveWindow();
        if (root == null) return null;
        try {
            List<AccessibilityNodeInfo> nodes = new ArrayList<AccessibilityNodeInfo>();
            collect(root, nodes, 0, 320);
            boolean hasStepLabel = false;
            List<String> numbers = new ArrayList<String>();
            for (AccessibilityNodeInfo n : nodes) {
                if (n == null) continue;
                CharSequence cs = n.getText();
                if (cs == null) continue;
                String s = cs.toString().trim();
                if (s.isEmpty()) continue;
                String hit = matchLabel(s);
                if (hit != null) return hit;
                if (s.contains("步") || s.toLowerCase(Locale.ROOT).contains("step")) {
                    hasStepLabel = true;
                }
                if (s.matches("\\d{1,6}")) numbers.add(s);
            }
            if (hasStepLabel && !numbers.isEmpty()) {
                // 步数界面最大的纯数字通常是当前步数（排除计时/距离等小数字）
                int max = -1;
                for (String s : numbers) {
                    try {
                        int v = Integer.parseInt(s);
                        if (v <= 200000 && v > max) max = v;
                    } catch (Throwable ignored) { }
                }
                if (max >= 0) return String.valueOf(max);
            }
        } catch (Throwable ignored) {
        } finally {
            try { root.recycle(); } catch (Throwable ignored) { }
        }
        return null;
    }

    private static String matchLabel(String s) {
        Matcher m = P_LABEL.matcher(s);
        if (m.find()) return m.group(1);
        m = P_TRAIL.matcher(s);
        if (m.find()) return m.group(1);
        return null;
    }

    private static void collect(AccessibilityNodeInfo node, List<AccessibilityNodeInfo> out,
                                int depth, int limit) {
        if (node == null || out.size() >= limit || depth > 18) return;
        out.add(node);
        int n = node.getChildCount();
        for (int i = 0; i < n && out.size() < limit; i++) {
            collect(node.getChild(i), out, depth + 1, limit);
        }
    }

    private static void append(String text) {
        String line = "ts=" + System.currentTimeMillis() + " " + text;
        try {
            File f = new File(DIAG_FILE);
            List<String> lines = new ArrayList<String>();
            if (f.isFile()) {
                BufferedReader r = new BufferedReader(
                        new InputStreamReader(new FileInputStream(f), "UTF-8"));
                try {
                    String s;
                    while ((s = r.readLine()) != null) {
                        if (s.trim().isEmpty()) continue;
                        lines.add(s);
                    }
                } finally {
                    r.close();
                }
            }
            while (lines.size() >= KEEP_LINES) lines.remove(0);
            lines.add(line);
            FileOutputStream out = new FileOutputStream(f, false);
            try {
                for (String s : lines) out.write((s + "\n").getBytes("UTF-8"));
                out.flush();
            } finally {
                out.close();
            }
        } catch (Throwable ignored) { }
    }
}
