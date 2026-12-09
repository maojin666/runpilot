package com.runpilot.app;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;

/** 供激活自检页读取微信打卡配置是否处于开启态。 */
public final class WechatConfigState {
    private WechatConfigState() { }

    public static boolean isOn() {
        for (String p : WechatState.CONFIG_PATHS) {
            File f = new File(p);
            if (!f.exists()) continue;
            BufferedReader r = null;
            try {
                r = new BufferedReader(new FileReader(f));
                StringBuilder sb = new StringBuilder();
                String line;
                while ((line = r.readLine()) != null) sb.append(line);
                JSONObject o = new JSONObject(sb.toString());
                return o.optBoolean("running", false);
            } catch (Exception ignored) {
            } finally {
                if (r != null) try { r.close(); } catch (Exception ignored) { }
            }
        }
        return false;
    }
}
