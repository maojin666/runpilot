package com.runpilot.app;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.location.Criteria;
import android.location.Location;
import android.location.LocationManager;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.text.TextUtils;
import android.view.View;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;

public class MainActivity extends Activity {
    private static final String PREFS = "runpilot";
    private static final int REQ_PERMISSIONS = 1001;
    /** 步道乐跑包名（模块作用域同一个目标）。 */
    private static final String LEPAO_PKG = "com.lptiyu.tanke";

    private EditText targetEdit;
    private EditText speedEdit;
    private EditText routeEdit;
    private Spinner modeSpinner;
    private Spinner paceSpinner;
    private CheckBox reverseCheck;
    private CheckBox stepSimCheck;
    private CheckBox stepVibrateCheck;
    private TextView statusText;
    private TextView speedText;
    private TextView logText;
    private TextView distanceText;
    private TextView mockStatusText;
    private Button startButton;
    private Button stopButton;
    private TextView routeSummary;
    private Button routeToggle;
    private TextView locationGateText;
    private Button locationGateButton;
    private TextView rootEnvText;
    private TextView autoPilotText;
    private TextView autoPilotLog;
    private Button autoPilotMainButton;
    private RouteMapView mapView;

    private SharedPreferences prefs;
    private List<GeoPoint> currentRoute;
    private boolean spinnerReady;
    private final SimpleDateFormat timeFormat = new SimpleDateFormat("HH:mm:ss", Locale.getDefault());

    private final BroadcastReceiver statusReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            String message = intent.getStringExtra(RunService.EXTRA_MESSAGE);
            boolean isRunning = intent.getBooleanExtra(RunService.EXTRA_RUNNING, false);
            double distance = intent.getDoubleExtra(RunService.EXTRA_DISTANCE, 0);
            double lat = intent.getDoubleExtra(RunService.EXTRA_LAT, 0);
            double lng = intent.getDoubleExtra(RunService.EXTRA_LNG, 0);
            double instant = intent.getDoubleExtra(RunService.EXTRA_SPEED, 0);
            double avg = intent.getDoubleExtra(RunService.EXTRA_AVG_SPEED, 0);
            boolean mockOk = intent.getBooleanExtra(RunService.EXTRA_MOCK_OK, false);
            long points = intent.getLongExtra(RunService.EXTRA_POINTS, 0);

            // 广播可能在界面尚未构建或正在销毁时到达，View 判空避免空指针闪退。
            if (statusText == null || distanceText == null || startButton == null || stopButton == null) return;
            statusText.setText(isRunning ? "● 运行中" : "● 已停止");
            statusText.setTextColor(isRunning ? C_GREEN : C_MUTED);
            distanceText.setText(String.format(Locale.getDefault(), "已模拟 %.2f km", distance / 1000.0));
            if (speedText != null) {
                speedText.setText(String.format(Locale.getDefault(),
                        "当前 %.2f m/s（%s） · 平均 %.2f m/s（配速 %s/km）",
                        instant, RunService.paceText(instant), avg, RunService.paceText(avg)));
            }
            if (mockStatusText != null && isRunning) {
                mockStatusText.setText(mockOk
                        ? String.format(Locale.getDefault(),
                            "✓ 注入中：已向系统推送 %d 帧（约每 0.5 秒一帧）\n现在系统对外广播的就是路线坐标。", points)
                        : "✗ 注入被系统拒绝：还没被选为「模拟位置信息应用」。\n点下面的「去授权模拟位置」，勾选「步道智跑」后回到这里再点开始。");
                mockStatusText.setTextColor(mockOk ? C_GREEN_T : C_RED_T);
            }
            if ((lat != 0 || lng != 0) && mapView != null) mapView.setCurrent(new GeoPoint(lat, lng));
            startButton.setEnabled(!isRunning);
            stopButton.setEnabled(isRunning);
            if (!TextUtils.isEmpty(message)) appendLog(message);
        }
    };

    /** 读取当前真实 GPS；返回 null 表示暂无定位。 */
    private Location currentRealGps() {
        try {
            LocationManager lm = (LocationManager) getSystemService(LOCATION_SERVICE);
            Criteria c = new Criteria();
            c.setAccuracy(Criteria.ACCURACY_FINE);
            String best = lm.getBestProvider(c, true);
            return best == null ? null : lm.getLastKnownLocation(best);
        } catch (Exception e) {
            return null;
        }
    }

    /** 设备指纹伪装（可选）：默认关闭，避免本就在这台真机上的账号被判"换设备"。 */
    private void showDeviceFingerprintDialog() {
        ScrollView scroll = new ScrollView(this);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(18);
        box.setPadding(pad, pad, pad, dp(6));

        TextView warn = new TextView(this);
        warn.setText("⚠ 仅在「新号 / 容器克隆 / 多号隔离」场景开启。\n如果账号本来就在这台真机使用，改 IMEI/Android ID 会被判成换设备登录，反而触发风控。");
        warn.setTextSize(12);
        warn.setTextColor(Color.parseColor("#B54708"));
        warn.setBackgroundColor(Color.parseColor("#FFFAEB"));
        warn.setPadding(dp(10), dp(10), dp(10), dp(10));
        warn.setLineSpacing(dp(3), 1f);
        box.addView(warn);

        TextView desc = new TextView(this);
        desc.setText("由固定种子派生稳定的 IMEI / Android ID / MAC / 序列号，同一 seed 每次读到的值一致，不会反复变化。需重启微信生效。");
        desc.setTextSize(12);
        desc.setTextColor(Color.parseColor("#475467"));
        desc.setPadding(0, dp(12), 0, dp(4));
        box.addView(desc);

        final CheckBox enableCheck = new CheckBox(this);
        enableCheck.setText("启用设备指纹伪装（默认关闭）");
        enableCheck.setTextSize(13);
        enableCheck.setTextColor(Color.parseColor("#344054"));
        enableCheck.setChecked(DeviceFingerprint.isEnabled());
        box.addView(enableCheck);

        final EditText seedEdit = new EditText(this);
        seedEdit.setHint("固定种子（同一串=同一套设备标识）");
        seedEdit.setTextSize(13);
        box.addView(seedEdit);

        scroll.addView(box);
        new AlertDialog.Builder(this)
                .setTitle("设备指纹伪装 · 可选")
                .setView(scroll)
                .setPositiveButton("保存", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int which) {
                        boolean ok = DeviceFingerprint.writeConfig(
                                enableCheck.isChecked(), seedEdit.getText().toString());
                        String msg = ok
                                ? (enableCheck.isChecked()
                                    ? "已开启，请完全退出微信后重开生效"
                                    : "已关闭设备指纹伪装")
                                : "写入失败，请检查 Download 目录权限";
                        Toast.makeText(MainActivity.this, msg, Toast.LENGTH_LONG).show();
                        appendLog(msg);
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /**
     * 微信秒应打卡：v3.10 极简版。
     * 只保留「选地点 → 启动 / 停止」，其余防风控参数全部用经过实测的默认值。
     */
    private void showWechatDialog() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(20);
        box.setPadding(pad, dp(12), pad, dp(4));

        TextView hint = new TextView(this);
        hint.setText("选教学楼，点「启动」即可。默认「即时到位」——发位置立刻就是教学楼坐标；30 分钟自动失效。");
        hint.setTextSize(12);
        hint.setTextColor(Color.parseColor("#667085"));
        box.addView(hint);

        // v3.19：到位方式单选。秒应打卡默认即时到位（点启动立刻生效），
        // 只有需要模拟"从别处走过来"防风控时才选渐进（要等到位）。
        final RadioGroup approachGroup = new RadioGroup(this);
        approachGroup.setOrientation(RadioGroup.HORIZONTAL);
        RadioButton rbInstant = new RadioButton(this);
        rbInstant.setText("即时到位（推荐·秒应）");
        rbInstant.setId(0x1001);
        rbInstant.setChecked(true);
        RadioButton rbGradual = new RadioButton(this);
        rbGradual.setText("渐进移动（防风控·要等）");
        rbGradual.setId(0x1002);
        approachGroup.addView(rbInstant);
        approachGroup.addView(rbGradual);
        box.addView(approachGroup);

        // v3.24：基站模拟开关。让基站与 GPS 指向同一位置，过微信多源一致性风控。
        final CheckBox cellSimCheck = new CheckBox(this);
        cellSimCheck.setText("基站模拟（推荐开·配合 GPS 过风控）");
        cellSimCheck.setChecked(true);
        cellSimCheck.setTextSize(12);
        box.addView(cellSimCheck);

        // v3.26：风控收敛。冷静模式 = 微信零 hook（解锁/聊天时用）；
        // 激进反检测 = 高频 hook 档（默认关，仅在标准档不够时开）。
        final CheckBox cleanModeCheck = new CheckBox(this);
        cleanModeCheck.setText("冷静模式（微信零注入·账号解锁/日常聊天用）");
        cleanModeCheck.setChecked(WechatRisk.cleanMode());
        cleanModeCheck.setTextSize(12);
        box.addView(cleanModeCheck);

        final CheckBox aggressiveCheck = new CheckBox(this);
        aggressiveCheck.setText("激进反检测（默认关·暴露面大，谨慎开）");
        aggressiveCheck.setChecked(WechatRisk.aggressive());
        aggressiveCheck.setTextSize(12);
        box.addView(aggressiveCheck);

        TextView riskHint = new TextView(this);
        riskHint.setText("账号被限/要解锁时勾「冷静模式」→ 完全退出微信重开，环境干净；打卡前取消勾选并重启微信。");
        riskHint.setTextSize(11);
        riskHint.setTextColor(Color.parseColor("#B54708"));
        box.addView(riskHint);

        final List<CampusPlaces.Place> places = CampusPlaces.load(this);
        final String[] names = new String[places.size() + 1];
        names[0] = "手动输入坐标";
        // v3.12：修正索引错位。旧版写 names[i]，导致 names[0] 被覆盖、
        // names[size] 恒为 null——Spinner 里出现空项，点击教学楼即空指针闪退。
        for (int i = 0; i < places.size(); i++) names[i + 1] = places.get(i).name;

        final Spinner placeSpinner = new Spinner(this);
        ArrayAdapter<String> placeAdapter = new ArrayAdapter<String>(this,
                android.R.layout.simple_spinner_item, names);
        placeAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        placeSpinner.setAdapter(placeAdapter);
        box.addView(placeSpinner);

        final EditText latEdit = new EditText(this);
        latEdit.setHint("纬度，如 26.025640");
        latEdit.setInputType(android.text.InputType.TYPE_CLASS_NUMBER
                | android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL
                | android.text.InputType.TYPE_NUMBER_FLAG_SIGNED);
        box.addView(latEdit);

        final EditText lngEdit = new EditText(this);
        lngEdit.setHint("经度，如 119.209843");
        lngEdit.setInputType(android.text.InputType.TYPE_CLASS_NUMBER
                | android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL
                | android.text.InputType.TYPE_NUMBER_FLAG_SIGNED);
        box.addView(lngEdit);

        placeSpinner.setOnItemSelectedListener(new android.widget.AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(android.widget.AdapterView<?> parent, View view, int pos, long id) {
                if (pos <= 0) return;
                if (pos > places.size()) return;
                try {
                    CampusPlaces.Place p = places.get(pos - 1);
                    if (p == null) return;
                    latEdit.setText(String.format(Locale.getDefault(), "%.6f", p.latGcj));
                    lngEdit.setText(String.format(Locale.getDefault(), "%.6f", p.lngGcj));
                } catch (Throwable t) {
                    CrashLog.saveCrash(MainActivity.this, t);
                }
            }
            @Override public void onNothingSelected(android.widget.AdapterView<?> parent) { }
        });

        new AlertDialog.Builder(this)
                .setTitle("微信秒应 · 定位打卡")
                .setView(box)
                .setPositiveButton("启动", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int which) {
                        double lat, lng;
                        try {
                            lat = Double.parseDouble(latEdit.getText().toString().trim());
                            lng = Double.parseDouble(lngEdit.getText().toString().trim());
                        } catch (Exception e) {
                            Toast.makeText(MainActivity.this, "坐标格式不对", Toast.LENGTH_SHORT).show();
                            return;
                        }
                        // v3.12：整段写入逻辑加异常兜底。MIUI/HyperOS 上一旦任一环
                        // （坐标转换 / 取 GPS / 写配置）抛空指针，旧版会直接闪退并被
                        // 系统弹「三方应用异常分析」。现在只记日志 + Toast，不崩进程。
                        try {
                            // 预设和常见地图复制的都是 GCJ-02，统一转换成系统用的 WGS84
                            double[] w = GeoUtils.gcj02ToWgs84(lat, lng);
                            if (w == null || w.length < 2) {
                                Toast.makeText(MainActivity.this, "坐标转换失败", Toast.LENGTH_SHORT).show();
                                return;
                            }
                            double startLat = Double.NaN, startLng = Double.NaN;
                            Location real = currentRealGps();
                            if (real != null) {
                                startLat = real.getLatitude();
                                startLng = real.getLongitude();
                            }
                            double dist = Double.isNaN(startLat) ? 0
                                    : GeoUtils.distanceMeters(startLat, startLng, w[0], w[1]);

                            // v3.19：默认即时到位——点启动后微信立刻读到教学楼坐标，
                            // 不再需要等"约600秒"。只有用户主动选渐进才走移动逻辑。
                            boolean gradual = approachGroup.getCheckedRadioButtonId() == 0x1002;
                            String approach;
                            if (gradual && !Double.isNaN(startLat) && dist >= 1 && dist < 5000) {
                                approach = WechatConfig.APPROACH_RIDE;
                            } else {
                                approach = WechatConfig.APPROACH_INSTANT;
                                // 即时到位：起点设成目标点本身，避免 hook 端因 hasStart
                                // 仍按旧起点算渐进（双保险，配置和状态源都落在目标点）。
                                startLat = w[0];
                                startLng = w[1];
                            }
                            boolean cellSim = cellSimCheck.isChecked();
                            boolean clean = cleanModeCheck.isChecked();
                            boolean aggressive = aggressiveCheck.isChecked();
                            // v3.26：冷静模式优先——勾了就停掉微信定位接管，写零 hook 配置
                            if (clean) {
                                WechatConfig.stop();
                                boolean cm = WechatRisk.write(true, aggressive);
                                String cmMsg = cm
                                        ? "冷静模式已开启：请彻底杀掉微信后台再重开，环境零注入。\n打卡前回来取消勾选并重启微信。"
                                        : "配置写入失败，请检查存储权限";
                                Toast.makeText(MainActivity.this, cmMsg, Toast.LENGTH_LONG).show();
                                appendLog(cmMsg.replace("\n", " "));
                                TraceLog.inject(MainActivity.this, "微信冷静模式", cm, "clean=true, aggressive=" + aggressive);
                                return;
                            }
                            boolean riskOk = WechatRisk.write(false, aggressive);
                            boolean ok = WechatConfig.writeStatic(w[0], w[1], 5f,
                                    startLat, startLng, approach, 3.0, cellSim);
                            String msg = ok
                                    ? "已启动定位打卡：" + String.format(Locale.getDefault(), "%.6f,%.6f", w[0], w[1])
                                            + "\n基站模拟：" + (cellSim ? "开" : "关")
                                    : "写入失败，请检查存储权限";
                            if (ok && WechatConfig.APPROACH_INSTANT.equals(approach)) {
                                msg += "\n✓ 即时到位：现在打开微信发位置就是教学楼坐标";
                            } else if (ok) {
                                // 渐进：显示与 hook 端一致的真实到位时间（hook 端 clamp 到 180 秒）
                                long sec = Math.min(180, Math.round(dist / 4.2));
                                msg += "\n约 " + Math.max(1, sec) + " 秒后到位（期间位置在移动）";
                            }
                            Toast.makeText(MainActivity.this, msg, Toast.LENGTH_LONG).show();
                            appendLog(msg.replace("\n", " "));
                            TraceLog.inject(MainActivity.this, "微信定位打卡", ok,
                                    String.format(Locale.getDefault(), "%.6f,%.6f / %s / 基站模拟=%s",
                                            w[0], w[1], approach, cellSim ? "开" : "关"));
                        } catch (Throwable t) {
                            CrashLog.saveCrash(MainActivity.this, t);
                            Toast.makeText(MainActivity.this,
                                    "定位写入出错，已记录日志，可通过项目 Issues 反馈", Toast.LENGTH_LONG).show();
                        }
                    }
                })
                .setNeutralButton("停止", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int which) {
                        boolean ok = WechatConfig.stop();
                        Toast.makeText(MainActivity.this, ok ? "已停止" : "停止失败", Toast.LENGTH_SHORT).show();
                        appendLog(ok ? "微信定位接管已停止" : "微信定位停止失败");
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // v3.10：如果上一次是闪退退出，本次强制走安全模式 —— 不自动弹无障碍引导、
        // 不自动启动授权链、不自动拉起乐跑，避免「权限给完就闪退」的死循环。
        boolean safe = RunPilotApp.safeMode(this) || CrashLog.hasRecentCrash(this);
        // root 探测结果要能持久化缓存，否则每次冷启动都要重新 fork su（VMOS 里很慢）
        RootHelper.init(this);
        prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        requestRuntimePermissions();
        buildUi();
        loadSettings();
        spinnerReady = true;
        applyRouteToMap();
        appendLog(safe
                ? "⚠ 安全模式：上次异常退出，已暂停自动步骤。可先导出诊断日志，再手动开始。"
                : "应用已就绪，请先确认已把本应用设为模拟位置应用");
        // 透明日志：记录本次启动的运行环境，便于用户与开发者对照问题，不含任何个人数据
        TraceLog.sys(this, "应用启动", String.format(Locale.getDefault(),
                "Android %s (SDK %d) · %s · %s%s",
                Build.VERSION.RELEASE, Build.VERSION.SDK_INT,
                Build.BRAND + " " + Build.MODEL, RomDetect.label(this),
                safe ? " · 安全模式" : ""));
        if (safe) {
            // 清掉遗留的自动步骤标记，保证这一轮完全手动可控
            prefs.edit().putBoolean("wait_a11y", false).apply();
            AutoPilotHelper.stop(this);
            AutoPilotHelper.setSetup(this, false);
        }

        // 首次进入就自动引导（用户要求「一开始就有」）：
        // 无障碍没开、也从没引导过，就直接弹开启引导，不用他自己在页面里找按钮。
        if (!safe && !AutoPilotHelper.accessibilityOn(this) && !prefs.getBoolean("guide_shown", false)) {
            new android.os.Handler(getMainLooper()).postDelayed(new Runnable() {
                @Override public void run() {
                    prefs.edit().putBoolean("guide_shown", true).apply();
                    onAutoPilotClicked();
                }
            }, 1200);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        // 从地图绘制页返回时，重新载入刚保存的路线
        if (routeEdit != null) {
            spinnerReady = false;
            loadSettings();
            spinnerReady = true;
            applyRouteToMap();
        }
        // 从系统设置页返回时复查定位开关状态
        refreshLocationGate();
        refreshMockBadge();
        refreshRootEnv();
        refreshAutoPilot();
        // 用户刚去开无障碍、回来时开关已生效 → 立刻自动接管授权链，不用他再点一次。
        // 【v3.6 修正】无障碍服务的 onServiceConnected 是异步的：用户从设置页返回时，
        // 开关已经在系统里勾上了，但服务往往还没连上（截图里「服务：未连接」就是这个状态）。
        // 旧版只在这里判一次 connected()，没连上就永远错过，用户以为「授权链没启动」。
        // 现在改成：开关一勾上就启动一个短轮询，最多等 8 秒，服务一连上立刻接管。
        try {
            if (RunPilotApp.safeMode(this)) {
                // 安全模式：不自动推进任何步骤，等用户自己确认
            } else if (prefs.getBoolean("wait_a11y", false)
                    && AutoPilotHelper.accessibilityOn(this)) {
                if (AutoPilotHelper.connected()) {
                    prefs.edit().putBoolean("wait_a11y", false).apply();
                    startSetupChain();
                } else {
                    waitA11yAndConnect(0);
                }
            }
        } catch (Throwable ignored) { }
        // 授权链：从设置页返回 → 检查这一步满没满足 → 满足就自动推进下一步
        advanceSetup();
        // 自动点击的日志要实时滚动，用户在两个界面之间来回切才看得见进度
        if (autoPilotLog != null) {
            autoPilotLog.removeCallbacks(autoTick);
            autoPilotLog.postDelayed(autoTick, 600);
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (autoPilotLog != null) autoPilotLog.removeCallbacks(autoTick);
    }

    /** 前台期间每 1.5 秒刷一次无障碍日志。 */
    private final Runnable autoTick = new Runnable() {
        @Override public void run() {
            refreshAutoPilot();
            if (autoPilotLog != null) autoPilotLog.postDelayed(this, 1500);
        }
    };

    /**
     * 空闲态把「模拟位置授权」摆在最显眼的位置。
     * 这是唯一必须手动做一次的步骤，藏起来就等于让用户反复失败。
     */
    private void refreshMockBadge() {
        if (mockStatusText == null) return;
        boolean ok = MockGate.allowed(this);
        mockStatusText.setText(ok
                ? "✓ 模拟位置授权：已通过，注入可以直接生效\n（点「一键自检」可实测系统是否真的在广播路线坐标）"
                : "✗ 模拟位置授权：未通过 —— 不做这一步，注入会被系统直接丢弃，乐跑永远显示真实位置\n点下面「去授权模拟位置（必做一次）」");
        mockStatusText.setTextColor(ok ? C_GREEN_T : C_RED_T);
    }

    @Override
    protected void onStart() {
        super.onStart();
        // v3.21：启动后台静默检查在线资源，命中后下次进页面生效，不阻塞界面。
        StepProfile.init(this);
        HotAssets.refreshAsync(this);
        // v3.22：像正常软件一样，发现新版本弹窗问「是否更新」（静默，失败不打扰）。
        AppUpdater.checkAsync(this);
        try {
            IntentFilter filter = new IntentFilter(RunService.ACTION_STATUS);
            if (Build.VERSION.SDK_INT >= 33) {
                // Android 13+ 强制要求显式导出标记；不写会在 K90 / Android 17 上直接 SecurityException 闪退。
                registerReceiver(statusReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
            } else {
                registerReceiver(statusReceiver, filter);
            }
        } catch (Throwable t) {
            CrashLog.saveCrash(this, t);
        }
    }

    @Override
    protected void onStop() {
        try {
            unregisterReceiver(statusReceiver);
        } catch (Exception ignored) {
            // receiver may not be registered
        }
        super.onStop();
    }

    private void requestRuntimePermissions() {
        if (Build.VERSION.SDK_INT >= 23) {
            if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
                TraceLog.perm(this, "申请精确定位", false, "用于地图定位与起点校准，等待用户确认");
                requestPermissions(new String[]{
                        Manifest.permission.ACCESS_FINE_LOCATION,
                        Manifest.permission.ACCESS_COARSE_LOCATION
                }, REQ_PERMISSIONS);
            } else {
                TraceLog.perm(this, "精确定位", true, "已授予，用于地图定位与起点校准");
            }
            if (Build.VERSION.SDK_INT >= 33 &&
                    checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_PERMISSIONS + 1);
            }
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        // 把用户的选择如实记入透明日志（授权与否都记录，方便用户核对系统「权限使用记录」）
        try {
            String name = (permissions != null && permissions.length > 0) ? permissions[0] : "权限";
            boolean granted = grantResults != null && grantResults.length > 0
                    && grantResults[0] == PackageManager.PERMISSION_GRANTED;
            TraceLog.perm(this, "权限结果：" + name, granted, granted ? "用户已允许" : "用户已拒绝（功能可能受限）");
        } catch (Throwable ignored) { }
        // 授权链发起的权限请求：无论给没给都让状态机重新判一次
        if (requestCode == 0x501 || requestCode == 0x502) {
            advanceSetup();
            refreshAutoPilot();
            return;
        }
        Toast.makeText(this, "权限已处理，如被拒绝请在系统设置中开启", Toast.LENGTH_SHORT).show();
    }

    // ---------- 统一视觉规范（首页所有卡片/按钮共用，避免颜色与间距各处漂移） ----------
    private static final int C_BG       = 0xFFF5F7FA; // 页面底色
    private static final int C_INK      = 0xFF101828; // 主文字/深色按钮
    private static final int C_TITLE    = 0xFF344054; // 卡片标题
    private static final int C_SUB      = 0xFF667085; // 次要说明
    private static final int C_MUTED    = 0xFF98A2B3; // 弱化信息
    private static final int C_GREEN    = 0xFF12B76A; // 主操作绿
    private static final int C_GREEN_D  = 0xFF0E9F5E; // 主操作深绿
    private static final int C_GREEN_L  = 0xFFEFF8F3; // 浅绿底
    private static final int C_GREEN_T  = 0xFF067647; // 绿字
    private static final int C_RED      = 0xFFF04438; // 停止/危险
    private static final int C_RED_L    = 0xFFFEF3F2; // 浅红底
    private static final int C_RED_T    = 0xFFB42318; // 红字
    private static final int C_GRAY_L   = 0xFFF2F4F7; // 浅灰底
    private static final int C_GRAY_T   = 0xFF475467; // 灰字
    private static final int C_BLUE_L   = 0xFFEFF8FF; // 浅蓝底
    private static final int C_BLUE_T   = 0xFF175CD3; // 蓝字
    private static final int C_ORANGE_L = 0xFFFEF6E7; // 浅橙底
    private static final int C_ORANGE_T = 0xFFB54708; // 橙字
    private static final int C_WHITE    = 0xFFFFFFFF;

    private int dp(float value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private GradientDrawable rounded(int color, int strokeColor) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(16));
        d.setStroke(1, strokeColor);
        return d;
    }

    private TextView label(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(Color.parseColor("#344054"));
        tv.setTextSize(13);
        tv.setPadding(0, dp(10), 0, dp(4));
        return tv;
    }

    private LinearLayout card() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(rounded(Color.WHITE, Color.parseColor("#EAECF0")));
        card.setPadding(dp(16), dp(14), dp(16), dp(14));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(12);
        card.setLayoutParams(lp);
        return card;
    }

    private EditText field(String hint, String value, int inputType) {
        EditText edit = new EditText(this);
        edit.setHint(hint);
        edit.setText(value);
        edit.setInputType(inputType);
        edit.setTextSize(14);
        edit.setTextColor(Color.parseColor("#101828"));
        edit.setPadding(dp(12), dp(10), dp(12), dp(10));
        edit.setBackground(rounded(Color.parseColor("#F9FAFB"), Color.parseColor("#D0D5DD")));
        return edit;
    }

    private Button button(String text, int bgColor, int textColor) {
        return button(text, bgColor, textColor, 0);
    }

    private Button button(String text, int bgColor, int textColor, int iconRes) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextColor(textColor);
        b.setTextSize(14);
        b.setAllCaps(false);
        b.setBackground(rounded(bgColor, bgColor));
        b.setPadding(dp(12), dp(10), dp(12), dp(10));
        if (iconRes != 0) {
            Drawable icon;
            if (Build.VERSION.SDK_INT >= 21) {
                icon = getResources().getDrawable(iconRes, getTheme());
            } else {
                icon = getResources().getDrawable(iconRes);
            }
            if (icon != null) {
                icon.setBounds(0, 0, dp(17), dp(17));
                b.setCompoundDrawables(icon, null, null, null);
                b.setCompoundDrawablePadding(dp(7));
            }
        }
        return b;
    }

    /** 分区标题条：把首页从「一堆平铺卡片」变成清晰的 4 个区块。 */
    private TextView sectionHeader(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(C_TITLE);
        tv.setTextSize(14);
        tv.setTypeface(null, android.graphics.Typeface.BOLD);
        tv.setPadding(dp(4), dp(18), dp(4), dp(2));
        return tv;
    }

    /** 卡片标题：统一的字号/颜色/图标，省掉每张卡 7 行样板。 */
    private TextView cardTitle(LinearLayout card, String text, int iconRes) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(C_TITLE);
        tv.setTextSize(15);
        tv.setTypeface(null, android.graphics.Typeface.BOLD);
        if (iconRes != 0) {
            tv.setCompoundDrawablesWithIntrinsicBounds(iconRes, 0, 0, 0);
            tv.setCompoundDrawablePadding(dp(7));
        }
        card.addView(tv);
        return tv;
    }

    /** 卡片内说明文字。 */
    private TextView hint(LinearLayout card, String text, int color, float size) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(color);
        tv.setTextSize(size);
        tv.setLineSpacing(dp(2), 1f);
        tv.setPadding(0, dp(8), 0, 0);
        card.addView(tv);
        return tv;
    }

    /** 整行按钮（自动 MATCH_PARENT + 顶部间距），返回按钮便于后续接线。 */
    private Button fullButton(LinearLayout card, String text, int bg, int fg, int iconRes, int topDp) {
        Button b = button(text, bg, fg, iconRes);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(topDp);
        b.setLayoutParams(lp);
        card.addView(b);
        return b;
    }

    private void buildUi() {
        ScrollView scroll = new ScrollView(this);
        // VMOS 等虚拟容器的窗口合成不吃主题 windowBackground，必须给根布局显式设不透明底色，
        // 否则卡片之间会透出后面桌面的内容（用户实测截图已确认）。
        scroll.setBackgroundColor(Color.parseColor("#F5F7FA"));
        LinearLayout root = new LinearLayout(this);
        root.setBackgroundColor(Color.parseColor("#F5F7FA"));
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(18), dp(20), dp(18), dp(28));

        GradientDrawable heroBg = new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                new int[]{Color.parseColor("#12B76A"), Color.parseColor("#0E9F5E")});
        heroBg.setCornerRadius(dp(20));
        LinearLayout hero = new LinearLayout(this);
        hero.setOrientation(LinearLayout.HORIZONTAL);
        hero.setGravity(android.view.Gravity.CENTER_VERTICAL);
        hero.setBackground(heroBg);
        hero.setPadding(dp(18), dp(16), dp(18), dp(16));
        LinearLayout.LayoutParams heroLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        hero.setLayoutParams(heroLp);

        LinearLayout heroText = new LinearLayout(this);
        heroText.setOrientation(LinearLayout.VERTICAL);
        heroText.setLayoutParams(new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        TextView title = new TextView(this);
        title.setText("步道智跑");
        title.setTextColor(Color.WHITE);
        title.setTextSize(23);
        title.setTypeface(null, android.graphics.Typeface.BOLD);
        heroText.addView(title);
        TextView subtitle = new TextView(this);
        subtitle.setText("福建师范大学步道乐跑 · 轨迹配速 + 微信定位打卡");
        subtitle.setTextColor(Color.parseColor("#D8F5E6"));
        subtitle.setTextSize(11);
        subtitle.setPadding(0, dp(3), 0, 0);
        heroText.addView(subtitle);
        TextView tagline = new TextView(this);
        tagline.setText("以福师大本校路线为主 · 外校可自画路线 · 免 root 本机步数仿真（马达+声学）");
        tagline.setTextColor(Color.parseColor("#C6EED6"));
        tagline.setTextSize(10);
        tagline.setPadding(0, dp(2), 0, 0);
        heroText.addView(tagline);
        hero.addView(heroText);

        android.widget.ImageView heroIcon = new android.widget.ImageView(this);
        heroIcon.setImageResource(R.drawable.ic_route);
        heroIcon.setColorFilter(Color.WHITE);
        heroIcon.setLayoutParams(new LinearLayout.LayoutParams(dp(52), dp(52)));
        hero.addView(heroIcon);

        LinearLayout statusCard = card();
        statusText = new TextView(this);
        statusText.setText("● 已停止");
        statusText.setTextColor(Color.parseColor("#98A2B3"));
        statusText.setTextSize(20);
        statusText.setTypeface(null, android.graphics.Typeface.BOLD);
        statusText.setCompoundDrawablesWithIntrinsicBounds(R.drawable.ic_route, 0, 0, 0);
        statusText.setCompoundDrawablePadding(dp(8));
        statusCard.addView(statusText);
        distanceText = new TextView(this);
        distanceText.setText("已模拟 0.00 km");
        distanceText.setTextColor(Color.parseColor("#667085"));
        distanceText.setTextSize(13);
        statusCard.addView(distanceText);
        speedText = new TextView(this);
        speedText.setText("当前 -- m/s · 平均 -- m/s");
        speedText.setTextColor(Color.parseColor("#0E9F5E"));
        speedText.setTextSize(13);
        speedText.setTypeface(null, android.graphics.Typeface.BOLD);
        statusCard.addView(speedText);

        LinearLayout guideRow = new LinearLayout(this);
        guideRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams guideHalf = new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        guideHalf.topMargin = dp(10);

        Button guideButton = button("完整教程", Color.parseColor("#101828"), Color.WHITE, R.drawable.ic_book);
        guideButton.setLayoutParams(guideHalf);
        guideButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                startActivity(new Intent(MainActivity.this, TutorialActivity.class));
            }
        });
        guideRow.addView(guideButton);

        Button devButton = button("开发者选项", Color.parseColor("#F2F4F7"), Color.parseColor("#344054"), R.drawable.ic_settings);
        devButton.setLayoutParams(guideHalf);
        devButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                try {
                    startActivity(new Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS));
                } catch (Exception e) {
                    Toast.makeText(MainActivity.this, "未能打开开发者选项，请手动进入系统设置", Toast.LENGTH_SHORT).show();
                }
            }
        });
        guideRow.addView(devButton);
        statusCard.addView(guideRow);

        // ---------------- 全自动（VMOS Pro） ----------------
        // 这是首页第一张需要用户操作的卡片：装好 VMOS Pro → 开一次无障碍 →
        // 之后所有「点安装、点允许、点开始跑步」的机械动作都由无障碍接管。
        LinearLayout autoCard = card();
        cardTitle(autoCard, "全自动 · 只需要开一次无障碍", R.drawable.ic_check);

        autoPilotText = new TextView(this);
        autoPilotText.setText("正在检测无障碍状态…");
        autoPilotText.setTextColor(Color.parseColor("#667085"));
        autoPilotText.setTextSize(12);
        autoPilotText.setLineSpacing(dp(2), 1f);
        autoPilotText.setPadding(0, dp(8), 0, 0);
        autoCard.addView(autoPilotText);

        autoPilotMainButton = button("① 开启无障碍（只需一次）",
                Color.parseColor("#12B76A"), Color.WHITE, R.drawable.ic_check);
        LinearLayout.LayoutParams apLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        apLp.topMargin = dp(10);
        autoPilotMainButton.setLayoutParams(apLp);
        autoPilotMainButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { onAutoPilotClicked(); }
        });
        autoCard.addView(autoPilotMainButton);

        Button autoRunButton = button("② 一键全自动（安装 + 授权 + 开始跑步）",
                Color.parseColor("#0E9F5E"), Color.WHITE, R.drawable.ic_play);
        LinearLayout.LayoutParams arLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        arLp.topMargin = dp(8);
        autoRunButton.setLayoutParams(arLp);
        autoRunButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { startAutoMode(AutoActivateService.MODE_GENERAL); }
        });
        autoCard.addView(autoRunButton);

        Button autoFrameButton = button("③ 自动挂模块（太极 / Xposed 界面）",
                Color.parseColor("#F2F4F7"), Color.parseColor("#344054"), R.drawable.ic_check);
        LinearLayout.LayoutParams afLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        afLp.topMargin = dp(8);
        autoFrameButton.setLayoutParams(afLp);
        autoFrameButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { startAutoMode(AutoActivateService.MODE_FRAMEWORK); }
        });
        autoCard.addView(autoFrameButton);

        Button vmosButton = button("获取 VMOS Pro（打开下载页）",
                Color.parseColor("#F2F4F7"), Color.parseColor("#344054"), R.drawable.ic_map);
        LinearLayout.LayoutParams vm_ = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        vm_.topMargin = dp(8);
        vmosButton.setLayoutParams(vm_);
        vmosButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (AutoPilotHelper.launchVmos(MainActivity.this)) {
                    Toast.makeText(MainActivity.this, "已打开 VMOS Pro", Toast.LENGTH_SHORT).show();
                } else {
                    AutoPilotHelper.openVmosUrl(MainActivity.this);
                    Toast.makeText(MainActivity.this,
                            "未装 VMOS Pro，已打开下载页（免费云游戏 → 网盘 → VMOS Pro）",
                            Toast.LENGTH_LONG).show();
                }
            }
        });
        autoCard.addView(vmosButton);

        // v3.6：环境识别兜底。VMOS 各版本差异极大，自动判定偶尔会落空，
        // 给用户一个手动修正入口，避免「明明在 VMOS 里却显示真机」的误导。
        final Button envFixButton = button("环境识别不对？点这里切换（当前："
                + envLabel() + "）",
                Color.parseColor("#F2F4F7"), Color.parseColor("#475467"), R.drawable.ic_settings);
        LinearLayout.LayoutParams efLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        efLp.topMargin = dp(8);
        envFixButton.setLayoutParams(efLp);
        envFixButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                int now = EnvProbe.manual(MainActivity.this);
                boolean vm = now == 1 ? false : (now == 0 ? true : !EnvProbe.inVirtualMachine());
                EnvProbe.setManual(MainActivity.this, vm ? 1 : 0);
                envFixButton.setText("环境识别不对？点这里切换（当前：" + envLabel() + "）");
                refreshAutoPilot();
                Toast.makeText(MainActivity.this,
                        vm ? "已标记为：虚拟机内" : "已标记为：真机", Toast.LENGTH_SHORT).show();
            }
        });
        autoCard.addView(envFixButton);

        autoPilotLog = new TextView(this);
        autoPilotLog.setText("自动点击日志会显示在这里。");
        autoPilotLog.setTextColor(Color.parseColor("#98A2B3"));
        autoPilotLog.setTextSize(11);
        autoPilotLog.setLineSpacing(dp(2), 1f);
        autoPilotLog.setPadding(0, dp(10), 0, 0);
        autoCard.addView(autoPilotLog);

        LinearLayout checkCard = card();
        cardTitle(checkCard, "模拟位置自检", R.drawable.ic_check);
        mockStatusText = new TextView(this);
        mockStatusText.setText("尚未检测。开始轨迹前建议先点下面的按钮确认系统授权与定位来源。");
        mockStatusText.setTextColor(C_SUB);
        mockStatusText.setTextSize(12);
        mockStatusText.setLineSpacing(dp(2), 1f);
        mockStatusText.setPadding(0, dp(8), 0, 0);
        checkCard.addView(mockStatusText);
        Button checkButton = button("一键自检（授权 + 注入链路）", Color.parseColor("#EFF8F3"), Color.parseColor("#0E9F5E"), R.drawable.ic_check);
        LinearLayout.LayoutParams checkLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        checkLp.topMargin = dp(10);
        checkButton.setLayoutParams(checkLp);
        checkButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                checkMockLocation();
            }
        });
        checkCard.addView(checkButton);

        // v3.21：H5 / 数据热更新入口。改引导文案、路线、教学楼坐标不用再重装 APK。
        final TextView hotStatusText = new TextView(this);
        hotStatusText.setText(HotAssets.describe(this)
                + "\n· 步数参数：" + StepProfile.describe());
        hotStatusText.setTextSize(11);
        hotStatusText.setTextColor(Color.parseColor("#667085"));
        hotStatusText.setPadding(0, dp(10), 0, 0);
        checkCard.addView(hotStatusText);
        Button hotButton = button("检查在线更新（H5 / 路线 / 步数参数）",
                Color.parseColor("#EFF4FF"), Color.parseColor("#3538CD"), R.drawable.ic_check);
        LinearLayout.LayoutParams hotLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        hotLp.topMargin = dp(8);
        hotButton.setLayoutParams(hotLp);
        hotButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                hotStatusText.setText("正在检查在线更新…");
                final String result = HotAssets.refreshNow(MainActivity.this);
                StepProfile.reload(MainActivity.this);
                hotStatusText.setText(result + "\n" + HotAssets.describe(MainActivity.this)
                        + "\n· 步数参数：" + StepProfile.describe());
                Toast.makeText(MainActivity.this,
                        result.startsWith("✓") ? "更新成功" : "请看自检卡片说明",
                        Toast.LENGTH_SHORT).show();
            }
        });
        checkCard.addView(hotButton);

        // v3.22：应用内升级（像正常软件一样提示新版本 → 下载 → 安装）
        Button verButton = button("检查新版本（App 升级）",
                Color.parseColor("#FEF6E7"), Color.parseColor("#B54708"), R.drawable.ic_check);
        LinearLayout.LayoutParams verLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        verLp.topMargin = dp(8);
        verButton.setLayoutParams(verLp);
        verButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                AppUpdater.checkAsyncManual(MainActivity.this);
            }
        });
        checkCard.addView(verButton);

        // 唯一必须手动做的一步：把本应用选成「模拟位置信息应用」。
        // 没有这一步，addTestProvider 一定抛 SecurityException，注入等于没做。
        Button grantButton = button("去授权模拟位置（必做一次）", Color.parseColor("#FEF3F2"), Color.parseColor("#B42318"), R.drawable.ic_check);
        LinearLayout.LayoutParams grantLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        grantLp.topMargin = dp(8);
        grantButton.setLayoutParams(grantLp);
        grantButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (MockGate.allowed(MainActivity.this)) {
                    Toast.makeText(MainActivity.this, "已经授权过了，可以直接开始", Toast.LENGTH_SHORT).show();
                    return;
                }
                new AlertDialog.Builder(MainActivity.this)
                        .setTitle("把「步道智跑」设为模拟位置应用")
                        .setMessage("1. 点「打开开发者选项」\n"
                                + "2. 找到「选择模拟位置信息应用」\n"
                                + "3. 选中「步道智跑」\n\n"
                                + "如果开发者选项里根本没有这一项，说明系统把它藏起来了："
                                + "连续点 7 次「版本号」先解锁开发者选项。\n\n"
                                + "这一步只需要做一次，之后不用再管。")
                        .setPositiveButton("打开开发者选项", new DialogInterface.OnClickListener() {
                            @Override public void onClick(DialogInterface d, int w) {
                                MockGate.openMockSettings(MainActivity.this);
                            }
                        })
                        .setNeutralButton("用 root 自动授权", new DialogInterface.OnClickListener() {
                            @Override public void onClick(DialogInterface d, int w) {
                                new Thread(new Runnable() {
                                    @Override public void run() {
                                        final boolean ok = MockGate.grantByRoot();
                                        runOnUiThread(new Runnable() {
                                            @Override public void run() {
                                                Toast.makeText(MainActivity.this,
                                                        ok ? "已通过 root 授权，点自检确认" : "没有 root 或命令被拒绝，请手动设置",
                                                        Toast.LENGTH_LONG).show();
                                                checkMockLocation();
                                            }
                                        });
                                    }
                                }).start();
                            }
                        })
                        .setNegativeButton("取消", null)
                        .show();
            }
        });
        checkCard.addView(grantButton);

        // root + LSPosed 路线专用卡片。
        // 虚拟机里最省事的顺序是：装 Magisk → 装 LSPosed → 勾选模块 → 回来点这里一键授权，
        // 用户不需要进开发者选项、不需要记命令。
        LinearLayout rootCard = card();
        cardTitle(rootCard, "Root / LSPosed 环境", R.drawable.ic_check);

        rootEnvText = new TextView(this);
        rootEnvText.setText("正在检测 root 与 LSPosed…");
        rootEnvText.setTextColor(Color.parseColor("#667085"));
        rootEnvText.setTextSize(12);
        rootEnvText.setLineSpacing(dp(2), 1f);
        rootEnvText.setPadding(0, dp(8), 0, 0);
        rootCard.addView(rootEnvText);

        Button rootGrantButton = button("root 一键授权（模拟位置 + 强制开定位）",
                Color.parseColor("#FEF3F2"), Color.parseColor("#B42318"), R.drawable.ic_check);
        LinearLayout.LayoutParams rootGrantLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        rootGrantLp.topMargin = dp(10);
        rootGrantButton.setLayoutParams(rootGrantLp);
        rootGrantButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { doRootGrant(); }
        });
        rootCard.addView(rootGrantButton);

        Button rootRefreshButton = button("刷新环境状态",
                Color.parseColor("#EFF8FF"), Color.parseColor("#175CD3"), R.drawable.ic_check);
        LinearLayout.LayoutParams rootRefreshLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        rootRefreshLp.topMargin = dp(8);
        rootRefreshButton.setLayoutParams(rootRefreshLp);
        rootRefreshButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { refreshRootEnv(); }
        });
        rootCard.addView(rootRefreshButton);

        // 微信「秒应」小程序定位打卡：静态定点，走 Xposed hook 微信进程
        LinearLayout wechatCard = card();
        cardTitle(wechatCard, "微信定位打卡（配套功能）", R.drawable.ic_map);

        TextView wechatDesc = new TextView(this);
        wechatDesc.setText("选教学楼 → 启动，30 分钟自动失效。需 Xposed 框架（LSPosed / 太极 / VMOS 自带 Xposed）把模块挂进微信才生效。点下方按钮看激活向导。");
        wechatDesc.setTextColor(Color.parseColor("#667085"));
        wechatDesc.setTextSize(12);
        wechatDesc.setLineSpacing(dp(2), 1f);
        wechatDesc.setPadding(0, dp(8), 0, 0);
        wechatCard.addView(wechatDesc);

        Button wechatButton = button("选择教学楼 / 启动",
                Color.parseColor("#EFF8F3"), Color.parseColor("#0E9F5E"), R.drawable.ic_map);
        LinearLayout.LayoutParams wechatLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        wechatLp.topMargin = dp(10);
        wechatButton.setLayoutParams(wechatLp);
        wechatButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showWechatDialog(); }
        });
        wechatCard.addView(wechatButton);

        Button activateButton = button("一键激活自检 / 环境检测",
                Color.parseColor("#101828"), Color.WHITE, R.drawable.ic_check);
        LinearLayout.LayoutParams actLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        actLp.topMargin = dp(8);
        activateButton.setLayoutParams(actLp);
        activateButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                startActivity(new Intent(MainActivity.this, ActivationGuideActivity.class));
            }
        });
        wechatCard.addView(activateButton);

        // 设备指纹伪装：默认关闭，仅新号/多号隔离场景需要，避免误触发"换设备登录"
        Button fpButton = button("设备指纹伪装（可选 · 多号场景）",
                Color.parseColor("#F2F4F7"), Color.parseColor("#344054"), R.drawable.ic_settings);
        LinearLayout.LayoutParams fpLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        fpLp.topMargin = dp(8);
        fpButton.setLayoutParams(fpLp);
        fpButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showDeviceFingerprintDialog(); }
        });
        wechatCard.addView(fpButton);

        // 系统定位开关：乐跑（高德 SDK）在 native 层直接问系统，
        // 关了 GPS 会弹「系统检测到您关闭了GPS」并拒绝出点，hook 拦不住。
        // 所以必须先真的把定位打开，再让模块接管坐标。
        LinearLayout gateCard = card();
        cardTitle(gateCard, "系统定位开关", 0);
        locationGateText = new TextView(this);
        locationGateText.setTextColor(Color.parseColor("#667085"));
        locationGateText.setTextSize(13);
        locationGateText.setPadding(0, dp(6), 0, 0);
        gateCard.addView(locationGateText);
        locationGateButton = button("去打开高精度定位", Color.parseColor("#EFF8FF"),
                Color.parseColor("#175CD3"), R.drawable.ic_settings);
        LinearLayout.LayoutParams gateLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        gateLp.topMargin = dp(10);
        locationGateButton.setLayoutParams(gateLp);
        locationGateButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                onLocationGateClicked();
            }
        });
        gateCard.addView(locationGateButton);

        LinearLayout configCard = card();
        configCard.addView(label("目标距离（公里）"));
        targetEdit = field("例如 3.0", "3.0", android.text.InputType.TYPE_CLASS_NUMBER | android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL);
        configCard.addView(targetEdit);

        configCard.addView(label("运动模式"));
        modeSpinner = new Spinner(this);
        ArrayAdapter<String> adapter = new ArrayAdapter<String>(this,
                android.R.layout.simple_spinner_item,
                new String[]{"步行 1.2 m/s（13'53\"/km）", "跑步 3.6 m/s（4'38\"/km）", "骑行 10.0 m/s（1'40\"/km）"});
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        modeSpinner.setAdapter(adapter);
        configCard.addView(modeSpinner);

        configCard.addView(label("速度模式"));
        paceSpinner = new Spinner(this);
        ArrayAdapter<String> paceAdapter = new ArrayAdapter<String>(this,
                android.R.layout.simple_spinner_item,
                new String[]{"恒定速度", "轻微变速", "真实变速（推荐）", "间歇跑"});
        paceAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        paceSpinner.setAdapter(paceAdapter);
        configCard.addView(paceSpinner);

        configCard.addView(label("速度（米/秒）· 乐跑显示配速以实际注入里程计算"));
        speedEdit = field("例如 3.6", "3.6", android.text.InputType.TYPE_CLASS_NUMBER | android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL);
        configCard.addView(speedEdit);
        TextView paceHint = new TextView(this);
        paceHint.setTextSize(11);
        paceHint.setTextColor(Color.parseColor("#667085"));
        paceHint.setText("配速换算：3.6 m/s ≈ 4'38\"/km · 5'00\"/km ≈ 3.33 m/s");
        configCard.addView(paceHint);

        reverseCheck = new CheckBox(this);
        reverseCheck.setText("跑到终点后自动折返");
        reverseCheck.setTextColor(Color.parseColor("#344054"));
        reverseCheck.setTextSize(13);
        reverseCheck.setChecked(true);
        configCard.addView(reverseCheck);

        // v3.27：步数/传感器仿真开关（默认开）。让系统计步器与已跑里程同步，
        // 加速度/陀螺仪与步频同源，过掉乐跑「GPS 在跑但步数/IMU 恒定」校验。
        stepSimCheck = new CheckBox(this);
        stepSimCheck.setText("步数+陀螺仪仿真（推荐开·与里程同步）");
        stepSimCheck.setTextColor(Color.parseColor("#344054"));
        stepSimCheck.setTextSize(13);
        stepSimCheck.setChecked(prefs.getBoolean("stepSim", true));
        configCard.addView(stepSimCheck);

        // v3.37：无 root 本机步数仿真主通道（马达 + 扬声器声学，默认开）。
        // 真机无 root 时这是唯一可软件驱动、且会被硬件 IMU 真实拾取的执行器组合。
        stepVibrateCheck = new CheckBox(this);
        stepVibrateCheck.setText("本机步数仿真（马达+声学·免 root，默认开）");
        stepVibrateCheck.setTextColor(Color.parseColor("#344054"));
        stepVibrateCheck.setTextSize(13);
        stepVibrateCheck.setChecked(prefs.getBoolean("stepVibrate", true));
        configCard.addView(stepVibrateCheck);

        Button drawButton = button("在地图上画路线（推荐）", Color.parseColor("#12B76A"), Color.WHITE, R.drawable.ic_map);
        LinearLayout.LayoutParams drawLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        drawLp.topMargin = dp(10);
        drawButton.setLayoutParams(drawLp);
        drawButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                startActivity(new Intent(MainActivity.this, DrawRouteActivity.class));
            }
        });
        configCard.addView(drawButton);

        // 内置标准跑道内道：西田 / 南田，一键载入，无需手绘
        LinearLayout presetRow = new LinearLayout(this);
        presetRow.setOrientation(LinearLayout.HORIZONTAL);
        Button xitianButton = button("西田内道 400m", Color.parseColor("#ECFDF3"), Color.parseColor("#067647"), R.drawable.ic_route);
        Button nantianButton = button("南田内道 400m", Color.parseColor("#ECFDF3"), Color.parseColor("#067647"), R.drawable.ic_route);
        LinearLayout.LayoutParams presetLp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        presetLp.topMargin = dp(6);
        xitianButton.setLayoutParams(presetLp);
        nantianButton.setLayoutParams(presetLp);
        xitianButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { applyBuiltinRoute("xitian", "西田内道"); }
        });
        nantianButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { applyBuiltinRoute("nantian", "南田内道"); }
        });
        presetRow.addView(xitianButton);
        presetRow.addView(nantianButton);
        configCard.addView(presetRow);

        configCard.addView(label("路线点（每行一个：纬度,经度，也可手改）"));
        // 内置路线有 484 个点，全部铺在输入框里会把页面撑到好几屏。
        // 默认折叠，只给点数/周长/起点摘要，需要改坐标时再展开。
        routeSummary = new TextView(this);
        routeSummary.setTextColor(Color.parseColor("#344054"));
        routeSummary.setTextSize(12);
        routeSummary.setLineSpacing(dp(2), 1f);
        routeSummary.setPadding(0, dp(6), 0, 0);
        configCard.addView(routeSummary);

        routeEdit = field("纬度,经度", RouteUtils.DEFAULT_ROUTE,
                android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        routeEdit.setMinLines(7);
        routeEdit.setGravity(android.view.Gravity.TOP);
        routeEdit.setVisibility(View.GONE);
        configCard.addView(routeEdit);
        routeEdit.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int st, int c, int a) { }
            @Override public void onTextChanged(CharSequence s, int st, int b, int c) { }
            @Override public void afterTextChanged(android.text.Editable s) { updateRouteSummary(); }
        });

        routeToggle = button("展开编辑路线点", Color.parseColor("#F2F4F7"),
                Color.parseColor("#344054"), R.drawable.ic_route);
        LinearLayout.LayoutParams toggleLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        toggleLp.topMargin = dp(8);
        routeToggle.setLayoutParams(toggleLp);
        routeToggle.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                boolean show = routeEdit.getVisibility() != View.VISIBLE;
                routeEdit.setVisibility(show ? View.VISIBLE : View.GONE);
                routeToggle.setText(show ? "收起路线点" : "展开编辑路线点");
            }
        });
        configCard.addView(routeToggle);

        LinearLayout buttonRow = new LinearLayout(this);
        buttonRow.setOrientation(LinearLayout.HORIZONTAL);
        startButton = button("开始", Color.parseColor("#12B76A"), Color.WHITE, R.drawable.ic_play);
        stopButton = button("停止", Color.parseColor("#FEF3F2"), Color.parseColor("#F04438"), R.drawable.ic_stop);
        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        startButton.setLayoutParams(rowLp);
        stopButton.setLayoutParams(rowLp);
        stopButton.setEnabled(false);
        buttonRow.addView(startButton);
        buttonRow.addView(stopButton);
        LinearLayout.LayoutParams btnRowParent = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        btnRowParent.topMargin = dp(12);
        buttonRow.setLayoutParams(btnRowParent);
        configCard.addView(buttonRow);

        Button saveButton = button("保存设置", Color.parseColor("#101828"), Color.WHITE, R.drawable.ic_save);
        Button resetButton = button("恢复示例路线", Color.parseColor("#F2F4F7"), Color.parseColor("#344054"), R.drawable.ic_reset);
        LinearLayout.LayoutParams saveLp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        saveLp.topMargin = dp(8);
        saveButton.setLayoutParams(saveLp);
        resetButton.setLayoutParams(saveLp);
        LinearLayout saveRow = new LinearLayout(this);
        saveRow.setOrientation(LinearLayout.HORIZONTAL);
        saveRow.addView(saveButton);
        saveRow.addView(resetButton);
        configCard.addView(saveRow);

        LinearLayout mapCard = card();
        cardTitle(mapCard, "路线预览", 0);
        mapView = new RouteMapView(this);
        LinearLayout.LayoutParams mapLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(220));
        mapLp.topMargin = dp(10);
        mapView.setLayoutParams(mapLp);
        mapCard.addView(mapView);

        LinearLayout logCard = card();
        cardTitle(logCard, "运行日志", 0);
        logText = new TextView(this);
        logText.setTextColor(Color.parseColor("#667085"));
        logText.setTextSize(12);
        logText.setPadding(0, dp(8), 0, 0);
        logCard.addView(logText);
        // 透明度中心：把权限清单、运行日志、开发声明全部摊开，避免黑箱
        Button transparencyButton = button("透明度中心（权限清单 + 运行日志）",
                Color.parseColor("#EFF8F3"), Color.parseColor("#0E9F5E"), R.drawable.ic_shield);
        transparencyButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                startActivity(new Intent(MainActivity.this, TransparencyActivity.class));
            }
        });
        logCard.addView(transparencyButton);
        // v3.10：把「导出诊断日志」放到首页。K90 闪退时用户不用进引导页也能拿到堆栈。
        Button exportLogButton = button("导出诊断日志（闪退排查）",
                Color.parseColor("#F2F4F7"), Color.parseColor("#344054"));
        exportLogButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { exportDiagnostic(); }
        });
        logCard.addView(exportLogButton);
        Button exitSafeButton = button("退出安全模式（恢复正常自动步骤）",
                Color.parseColor("#F2F4F7"), Color.parseColor("#344054"));
        exitSafeButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                RunPilotApp.clearSafeMode(MainActivity.this);
                Toast.makeText(MainActivity.this, "已退出安全模式，重启应用后自动步骤恢复", Toast.LENGTH_SHORT).show();
            }
        });
        logCard.addView(exitSafeButton);

        modeSpinner.setOnItemSelectedListener(new android.widget.AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(android.widget.AdapterView<?> parent, View view, int position, long id) {
                if (!spinnerReady) return;
                String[] speeds = {"1.2", "3.6", "10.0"};
                speedEdit.setText(speeds[position]);
            }

            @Override
            public void onNothingSelected(android.widget.AdapterView<?> parent) { }
        });

        startButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (!applySettings()) return;
                // 乐跑（高德 SDK）在 native 层直接查系统定位开关，关着就不出点、
                // 不计里程，Java hook 拦不住。所以这里必须先真的把定位打开。
                if (!LocationGate.readyFor(MainActivity.this, LEPAO_PKG)) {
                    refreshLocationGate();
                    boolean permOnly = LocationGate.ready(MainActivity.this);
                    new AlertDialog.Builder(MainActivity.this)
                            .setTitle(permOnly ? "步道乐跑没有「精确位置」权限" : "系统定位没打开")
                            .setMessage(permOnly
                                    ? "乐跑现在只能拿到「大致位置」，高德会以定位失败收场，"
                                      + "界面就提示「GPS信号弱 / 系统检测到您关闭了GPS」。\n\n"
                                      + "请在乐跑的应用权限里把位置改成「精确位置」。"
                                    : "步道乐跑底层是高德定位 SDK。定位开关关闭时，它会弹"
                                      + "「系统检测到您关闭了GPS」并拒绝出点、不计里程。\n\n"
                                      + "请打开「位置信息」并选择「高精度」，再回来点开始。")
                            .setPositiveButton("去设置", new DialogInterface.OnClickListener() {
                                @Override public void onClick(DialogInterface d, int w) {
                                    onLocationGateClicked();
                                }
                            })
                            .setNeutralButton("仍要试一次", new DialogInterface.OnClickListener() {
                                @Override public void onClick(DialogInterface d, int w) {
                                    startRunNow();
                                }
                            })
                            .setNegativeButton("取消", null)
                            .show();
                    return;
                }
                startRunNow();
            }
        });

        stopButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                TrackConfig.stop();
                StepVibrator.stop();
                LepaoStepObserver.reset();
                Intent i = new Intent(MainActivity.this, RunService.class);
                i.setAction(RunService.ACTION_STOP);
                startService(i);
                appendLog("已停止，模块配置已置为关闭");
                TraceLog.run(MainActivity.this, "停止轨迹", "已关闭容器配置并通知 RunService 停止注入");
            }
        });

        saveButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (applySettings()) Toast.makeText(MainActivity.this, "设置已保存", Toast.LENGTH_SHORT).show();
            }
        });

        resetButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                routeEdit.setText(RouteUtils.DEFAULT_ROUTE);
                if (applySettings()) Toast.makeText(MainActivity.this, "已恢复示例路线", Toast.LENGTH_SHORT).show();
            }
        });

        // ===== 首页四区：核心操作 → 环境准备 → 微信打卡 → 诊断透明 =====
        // 用户 90% 的时间在「开始跑步」，所以状态 + 参数 + 开始/停止 + 地图放最前，
        // 一眼可见、一屏可达；一次性的环境准备与低频诊断收进分区标题之下。
        root.addView(hero);
        root.addView(statusCard);
        root.addView(configCard);
        root.addView(mapCard);

        root.addView(sectionHeader("① 环境与授权 · 首次使用按这里"));
        root.addView(autoCard);
        root.addView(gateCard);
        root.addView(checkCard);
        root.addView(rootCard);

        root.addView(sectionHeader("② 微信定位打卡 · 配套功能"));
        root.addView(wechatCard);

        root.addView(sectionHeader("③ 诊断 · 日志 · 透明"));
        root.addView(logCard);

        scroll.addView(root);
        setContentView(scroll);
    }

    /** 载入内置标准跑道内道（WGS84），直接写入路线框并保存。 */
    // ---------------- 全自动（VMOS Pro） ----------------

    /** 环境按钮上显示的标签。 */
    private String envLabel() {
        int m = EnvProbe.manual(this);
        if (m == 1) return "虚拟机";
        if (m == 0) return "真机";
        return EnvProbe.inVirtualMachine() ? "虚拟机(自动)" : "真机(自动)";
    }

    /** 刷新全自动卡片：无障碍状态、运行环境、必要权限进度、运行状态、点击日志。 */
    private void refreshAutoPilot() {
        if (autoPilotText == null) return;
        boolean acc = AutoPilotHelper.accessibilityOn(this);
        boolean conn = AutoPilotHelper.connected();
        boolean running = AutoPilotHelper.running(this);
        boolean setup = AutoPilotHelper.setupOn(this);
        int done = SetupRunner.doneCount(this);

        StringBuilder sb = new StringBuilder();
        sb.append(acc ? "✓ 无障碍：已开启\n" : "✗ 无障碍：未开启（点下面按钮，勾选「步道智跑」）\n");
        sb.append(conn ? "✓ 服务：已连接\n" : "· 服务：未连接（勾选后回本页会自动连上）\n");
        // 这里原来查宿主 VMOS 包名，在虚拟机内部永远查不到，已改为判定「是否身处虚拟机」
        sb.append(EnvProbe.describe(this));
        sb.append("· 必要权限：").append(done).append('/').append(SetupRunner.STEPS);
        if (done >= SetupRunner.STEPS) {
            sb.append(" 已全部就绪\n");
        } else {
            int p = SetupRunner.pending(this);
            sb.append("  下一个：").append(p >= 0 ? SetupRunner.label(p) : "-").append('\n');
        }
        sb.append(running || setup ? "● 全自动：正在接管" : "○ 全自动：待机");
        autoPilotText.setText(sb.toString());
        autoPilotText.setTextColor(Color.parseColor("#475467"));

        if (autoPilotMainButton != null) {
            autoPilotMainButton.setText(acc ? "✓ 无障碍已就绪 · 点此自动开全部权限"
                                            : "① 开启无障碍（只需一次）");
        }
        if (autoPilotLog != null) {
            String log = AutoPilotHelper.log(this);
            autoPilotLog.setText(log == null || log.trim().isEmpty()
                    ? "自动点击日志会显示在这里。" : log);
            autoPilotLog.setTextColor(Color.parseColor(
                    log == null || log.trim().isEmpty() ? "#98A2B3" : "#475467"));
        }
    }

    /** 无障碍卡片主按钮：没开就跳设置；开了就直接开始跑授权链。 */
    private void onAutoPilotClicked() {
        if (AutoPilotHelper.accessibilityOn(this)) {
            startSetupChain();
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("开启无障碍（全流程只做这一次）")
                .setMessage("开完之后，下面这些都自动做完，不用你自己点：\n"
                        + "· 定位权限、后台定位\n"
                        + "· 系统定位开关\n"
                        + "· 允许安装应用\n"
                        + "· 后台不被冻结\n"
                        + "· 模拟位置授权（root 下直接命令行开掉）\n\n"
                        + "步骤：点「去开启」→ 找到「步道智跑 · 全自动助手」→ 打开开关 → 允许。\n\n"
                        + "找不到就在设置顶栏搜「无障碍」；不同品牌入口不同。\n"
                        + "真机已实测；VMOS / 云手机未实测，不保证可用。")
                .setPositiveButton("去开启", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        // 记住「用户是去开无障碍了」，回来时自动接管授权链
                        prefs.edit().putBoolean("wait_a11y", true).apply();
                        if (!AutoPilotHelper.openServiceDetail(MainActivity.this)) {
                            AutoPilotHelper.openAccessibilitySettings(MainActivity.this);
                        }
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /**
     * 【v3.6】等待无障碍服务连上（从系统设置页返回时服务连接是异步的）。
     * 每 500ms 查一次，最多 16 次（8 秒）；一连上就自动开始授权链。
     */
    private void waitA11yAndConnect(final int attempt) {
        if (!prefs.getBoolean("wait_a11y", false)) return;
        final android.os.Handler h = new android.os.Handler(getMainLooper());
        if (AutoPilotHelper.connected()) {
            prefs.edit().putBoolean("wait_a11y", false).apply();
            startSetupChain();
            return;
        }
        if (attempt >= 16) {
            // 超时仍未连上：提示用户重启无障碍开关，别让流程静默卡死
            appendLog("无障碍开关已开，但服务未连接：请关掉再打开一次无障碍开关");
            prefs.edit().putBoolean("wait_a11y", false).apply();
            refreshAutoPilot();
            return;
        }
        h.postDelayed(new Runnable() {
            @Override public void run() { waitA11yAndConnect(attempt + 1); }
        }, 500);
    }

    /**
     * 启动授权链：打开 setup 标志，然后立刻处理第一个未完成的步骤。
     * 之后每次从系统设置页返回（onResume）都会自动推进，不需要用户再点任何东西。
     */
    private void startSetupChain() {
        if (!AutoPilotHelper.connected()) {
            Toast.makeText(this, "无障碍开关开了但服务没连上：回桌面再点进本应用一次",
                    Toast.LENGTH_LONG).show();
            refreshAutoPilot();
            return;
        }
        SetupRunner.reset(this);
        AutoPilotHelper.setSetup(this, true);
        appendLog("授权链已启动：接下来会自动把必要权限开完");
        advanceSetup();
    }

    /**
     * 推进授权链：每次 onResume 调用。
     * 当前步骤已满足 → 自动跳下一步；否则跳该步的系统页面并记录一次尝试。
     */
    private void advanceSetup() {
        if (!AutoPilotHelper.setupOn(this)) return;
        int step = SetupRunner.pending(this);
        if (step < 0) {
            AutoPilotHelper.setSetup(this, false);
            refreshAutoPilot();
            refreshMockBadge();
            refreshLocationGate();
            Toast.makeText(this, "必要权限已全部就绪，可以点「开始」了", Toast.LENGTH_LONG).show();
            return;
        }
        // 运行时权限必须由 Activity 发起
        if (step == 0 || step == 1) {
            requestNextPermission(step);
            return;
        }
        if (SetupRunner.isSkipped(this, step)) return;
        SetupRunner.noteAttempt(this, step);
        appendLog("正在处理：" + SetupRunner.label(step));
        if (!SetupRunner.open(this, step)) {
            appendLog("无法自动跳转：" + SetupRunner.label(step) + "，请手动开一下");
        }
        refreshAutoPilot();
    }

    /** 申请定位权限；已经给过就直接推进，不弹空白弹窗。 */
    private void requestNextPermission(int step) {
        String[] perms;
        if (step == 0) {
            perms = new String[]{Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION};
        } else {
            perms = new String[]{Manifest.permission.ACCESS_BACKGROUND_LOCATION};
        }
        boolean need = false;
        for (String p : perms) {
            if (checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) need = true;
        }
        if (!need) return;
        // 系统弹窗出来后，无障碍会自动点「允许」
        try {
            requestPermissions(perms, 0x501 + step);
        } catch (Throwable t) {
            appendLog("权限弹窗打开失败：" + t.getMessage());
        }
    }

    /** 启动某个模式的全自动。 */
    private void startAutoMode(int mode) {
        if (!AutoPilotHelper.accessibilityOn(this)) {
            onAutoPilotClicked();
            return;
        }
        if (!AutoPilotHelper.connected()) {
            Toast.makeText(this, "无障碍开关开了但服务还没连上：回桌面再点进本应用一次",
                    Toast.LENGTH_LONG).show();
            return;
        }
        AutoPilotHelper.start(this, mode);
        appendLog(mode == AutoActivateService.MODE_FRAMEWORK
                ? "已开启「自动挂模块」：请在太极里点「模块管理」，剩下的会自动点"
                : "已开启「一键全自动」：接下来装包 / 权限 / 开始跑步都会自动点");
        Toast.makeText(this, mode == AutoActivateService.MODE_FRAMEWORK
                        ? "自动挂模块已开启，去太极点「模块管理」" : "全自动已开启",
                Toast.LENGTH_LONG).show();

        // 通用模式下顺手把目标拉起来，省一次手动找图标
        if (mode == AutoActivateService.MODE_GENERAL) {
            new android.os.Handler(getMainLooper()).postDelayed(new Runnable() {
                @Override public void run() {
                    if (!MockGate.launch(MainActivity.this, LEPAO_PKG)) {
                        AutoPilotHelper.launchVmos(MainActivity.this);
                    }
                }
            }, 700);
        }
        refreshAutoPilot();
    }

    /** 刷新首页「系统定位开关」卡片。 */
    private void refreshLocationGate() {
        if (locationGateText == null) return;
        boolean installed = LocationGate.isInstalled(this, LEPAO_PKG);
        boolean sysOk = LocationGate.ready(this);
        boolean permOk = !installed || LocationGate.targetHasFineLocation(this, LEPAO_PKG);
        boolean ready = sysOk && permOk;
        locationGateText.setText(LocationGate.describeTarget(this, LEPAO_PKG, "步道乐跑")
                + (ready ? "\n乐跑可以正常出点。"
                         : "\n乐跑会提示「系统检测到您关闭了GPS / GPS信号弱」并拒绝计里程。"));
        locationGateText.setTextColor(Color.parseColor(ready ? "#067647" : "#B42318"));
        if (locationGateButton != null) {
            if (ready) {
                locationGateButton.setText("定位已就绪 · 点此复查");
            } else if (!sysOk) {
                locationGateButton.setText("去打开高精度定位");
            } else {
                locationGateButton.setText("去给步道乐跑开「精确位置」");
            }
        }
    }

    private void onLocationGateClicked() {
        if (LocationGate.readyFor(this, LEPAO_PKG)) {
            refreshLocationGate();
            Toast.makeText(this, "定位已就绪", Toast.LENGTH_SHORT).show();
            return;
        }
        // 系统开关没开：有 root 先试直接改设置，失败再让用户手动点
        if (!LocationGate.ready(this)) {
            new Thread(new Runnable() {
                @Override public void run() {
                    final boolean ok = LocationGate.tryEnableByShell();
                    runOnUiThread(new Runnable() {
                        @Override public void run() {
                            refreshLocationGate();
                            if (ok && LocationGate.ready(MainActivity.this)) {
                                Toast.makeText(MainActivity.this, "已通过 root 打开高精度定位",
                                        Toast.LENGTH_SHORT).show();
                            } else {
                                Toast.makeText(MainActivity.this,
                                        "请在系统设置里打开「位置信息」并选「高精度」",
                                        Toast.LENGTH_LONG).show();
                                LocationGate.openSettings(MainActivity.this);
                            }
                        }
                    });
                }
            }).start();
            return;
        }
        // 系统定位正常，是乐跑只拿到「大致位置」
        Toast.makeText(this, "在「权限 → 位置信息」里选择「精确位置」", Toast.LENGTH_LONG).show();
        LocationGate.openAppDetails(this, LEPAO_PKG);
    }

    /**
     * 检测 root / LSPosed / appops 三项状态，结果直接写进卡片。
     *
     * 这三项是 root 路线上唯一会「静默失败」的地方：
     * 没有 appops 授权 → addTestProvider 抛异常 → 注入一帧都没有，表面看就是「软件没用」。
     * 所以必须显式显示，不让用户猜。
     */
    /** 上次真正探测 root 的时间：onResume 很频繁，不节流就会反复 fork su 造成卡顿。 */
    private long lastRootProbeAt = 0;
    private boolean rootProbing = false;

    private void refreshRootEnv() {
        refreshRootEnv(false);
    }

    /**
     * @param force true = 用户主动点「重新检测」，清缓存后重查
     */
    private void refreshRootEnv(boolean force) {
        if (rootEnvText == null) return;
        long now = System.currentTimeMillis();
        // 20 秒内不重复探测；正在探测中也直接跳过（避免线程堆积）
        if (!force && (rootProbing || now - lastRootProbeAt < 20000)) return;
        if (force) RootHelper.invalidate();
        lastRootProbeAt = now;
        rootProbing = true;
        rootEnvText.setText("正在检测 root 与框架…");
        rootEnvText.setTextColor(Color.parseColor("#667085"));
        final String self = getPackageName();
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    final boolean root = RootHelper.hasRoot();
                    final String ls = RootHelper.lsposedState();
                    final String ops = root ? RootHelper.mockAppopsState(self) : "-";
                    final boolean scoped = root && RootHelper.moduleScopedTo(LEPAO_PKG);
                    final boolean lepao = LocationGate.isInstalled(MainActivity.this, LEPAO_PKG);
                    final boolean hookOk;
                    try {
                        hookOk = new java.io.File("/sdcard/Download/runpilot_lepao_hook.ok").exists();
                    } catch (Throwable t) {
                        return;
                    }
                    final StringBuilder sb = new StringBuilder();
                    Object vib = getSystemService(android.content.Context.VIBRATOR_SERVICE);
                    boolean motor = vib instanceof android.os.Vibrator
                            && ((android.os.Vibrator) vib).hasVibrator();
                    boolean amp = motor && Build.VERSION.SDK_INT >= 30
                            && ((android.os.Vibrator) vib).hasAmplitudeControl();
                    boolean acoustic = StepAcoustic.supported(MainActivity.this);
                    boolean a11y = AutoActivateService.connected();
                    sb.append(root ? "✓ root：已获取（su 可用，可选 Xposed 通道）\n"
                                   : "✓ 无 root 本机模式：可用（模拟位置 + 马达/声学物理步数）\n");
                    sb.append("· 振动马达：").append(motor ? "有" : "无")
                      .append(amp ? "（满幅 255 可调）" : "").append('\n');
                    sb.append("· 声学/低频激励：").append(acoustic ? "可用" : "不可用").append('\n');
                    sb.append("· 无障碍步数观测：").append(a11y ? "已开启" : "未开启（开启后可直读乐跑步数）")
                      .append(LepaoStepObserver.lastSteps() >= 0
                              ? " · 当前 " + LepaoStepObserver.lastSteps() + " 步" : "")
                      .append('\n');
                    sb.append("· 自检诊断：/sdcard/Download/runpilot_vibe_diag.txt\n");
                    sb.append("· 乐跑步数：/sdcard/Download/runpilot_lepao_steps.txt\n");
                    sb.append("· 步数参数热更：").append(StepProfile.describe()).append('\n');
                    sb.append("· 风控状态：").append(StepRisk.describe()).append('\n');
                    if (root) {
                        if (ls.startsWith("installed:")) {
                            sb.append("✓ 框架：已安装（LSPosed / EdXposed）\n");
                        } else if (ls.startsWith("taichi:")) {
                            sb.append("✓ 框架：太极·阳 已安装\n");
                        } else if ("magisk-only".equals(ls)) {
                            sb.append("! 框架：只有 Magisk，还需刷 LSPosed，或改用「太极·阳」\n");
                        } else if ("root-only".equals(ls)) {
                            sb.append("· 框架：没有 Magisk/LSPosed → 装「太极·阳」，它只要 root\n");
                        } else {
                            sb.append("· 框架：未检测到（不影响无 root 本机模式）\n");
                        }
                        sb.append("· 模拟位置 appops：").append(ops).append('\n');
                        sb.append(scoped ? "· 框架已初始化（作用域请在框架里确认已勾选「步道乐跑」）\n"
                                         : "· 框架未初始化：如需 Xposed 通道，先启用模块并勾选「步道乐跑」\n");
                        sb.append(hookOk ? "✓ 模块已注入乐跑进程（有回执）\n"
                                         : "· 乐跑还没启动过，注入回执未生成\n");
                    }
                    if (!lepao) sb.append("! 未检测到步道乐跑（先装它）\n");
                    sb.append("\n本机步骤：勾选「本机步数仿真」→ 点开始 → 手机握紧或贴硬桌面 → "
                            + "看 vibe_diag 是否 verdict=OK → 开乐跑对照 lepao_steps 是否增长");
                    final boolean allOk = motor || acoustic;
                    runOnUiThread(new Runnable() {
                        @Override public void run() {
                            rootProbing = false;
                            if (rootEnvText == null) return;
                            rootEnvText.setText(sb.toString());
                            rootEnvText.setTextColor(allOk ? C_GREEN_T : C_RED_T);
                        }
                    });
                } catch (Throwable t) {
                    runOnUiThread(new Runnable() {
                        @Override public void run() { rootProbing = false; }
                    });
                }
            }
        }, "runpilot-root-env").start();
    }

    /** root 一键授权：appops 放开模拟位置 + 强制打开高精度定位 + 复查。 */
    private void doRootGrant() {
        new Thread(new Runnable() {
            @Override public void run() {
                if (!RootHelper.hasRoot()) {
                    runOnUiThread(new Runnable() {
                        @Override public void run() {
                            Toast.makeText(MainActivity.this,
                                    "没有 root。虚拟机里需要先在设置里打开「超级用户 / Root 权限」给本应用授权",
                                    Toast.LENGTH_LONG).show();
                        }
                    });
                    return;
                }
                final String self = getPackageName();
                RootHelper.grantAll(self);
                MockGate.invalidate();
                final String ops = RootHelper.mockAppopsState(self);
                final boolean ok = MockGate.allowedNow(MainActivity.this);
                runOnUiThread(new Runnable() {
                    @Override public void run() {
                        Toast.makeText(MainActivity.this,
                                ok ? "已授权：appops=mock_location allow，定位已强制打开"
                                   : "命令执行了但 appops 仍是 " + ops + "，请在 root 管理里确认已给本应用授权",
                                Toast.LENGTH_LONG).show();
                        refreshRootEnv(true);
                        refreshLocationGate();
                        refreshMockBadge();
                        checkMockLocation();
                    }
                });
            }
        }, "runpilot-root-grant").start();
    }

    /** 真正发出启动指令：写容器配置 + 启动前台定位服务 + 直接把乐跑拉到前台。 */
    private void startRunNow() {
        try {
            float km = Float.parseFloat(targetEdit.getText().toString().trim());
            float sp = Float.parseFloat(speedEdit.getText().toString().trim());
            boolean stepSim = stepSimCheck != null && stepSimCheck.isChecked();
            boolean stepVibrate = stepVibrateCheck != null && stepVibrateCheck.isChecked();
            prefs.edit().putBoolean("stepSim", stepSim)
                    .putBoolean("stepVibrate", stepVibrate).apply();
            boolean ok = TrackConfig.write(true, currentRoute, km, sp,
                    paceSpinner.getSelectedItemPosition(), reverseCheck.isChecked(), 0, stepSim);
            if (stepVibrate) {
                LepaoStepObserver.reset();
                boolean vibe = StepVibrator.start(this, sp);
                appendLog(vibe ? "已启动本机步数仿真（" + StepVibrator.state()
                               + "，诊断见 runpilot_vibe_diag.txt）"
                               : "本机无可用的马达/声学执行器，已跳过步数仿真");
            } else {
                StepVibrator.stop();
            }
            appendLog(ok ? "已写入容器模块配置（com.lptiyu.tanke）"
                         : "配置写入失败：请检查 Download 目录写权限");
            TraceLog.run(this, "开始轨迹", String.format(Locale.getDefault(),
                    "目标 %.2f km · 速度 %.2f m/s · 配置写入%s", km, sp, ok ? "成功" : "失败"));

            Intent i = new Intent(MainActivity.this, RunService.class);
            i.setAction(RunService.ACTION_START);
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(i); else startService(i);
            appendLog("已发送启动指令");
            TraceLog.run(this, "拉起前台定位服务", "RunService.ACTION_START");

            if (!MockGate.allowed(this)) {
                appendLog("⚠ 模拟位置未授权：注入会被系统拒绝（点上面的「去授权模拟位置」）");
                TraceLog.perm(this, "模拟位置", false, "启动时检测：未授权，注入可能被系统拒绝");
                Toast.makeText(this, "还没授权模拟位置，注入不会生效", Toast.LENGTH_LONG).show();
            } else {
                TraceLog.perm(this, "模拟位置", true, "启动时检测：已授权，注入可生效");
            }

            // 等 RunService 完成「起点预热」（2.8s，把坐标钉在路线起点）后再拉起乐跑。
            // 否则乐跑第一次定位会读到真机真实位置，之后跳到我们路线，地图上就是穿河直线。
            new android.os.Handler(getMainLooper()).postDelayed(new Runnable() {
                @Override public void run() {
                    boolean launched = MockGate.launch(MainActivity.this, LEPAO_PKG);
                    appendLog(launched ? "起点已锁定，已切到步道乐跑：请在里面点「开始乐跑」"
                                       : "没找到步道乐跑，请手动打开");
                }
            }, 3200);
        } catch (Throwable t) {
            appendLog("启动失败：" + t.getMessage());
        }
    }

    /** 路线点摘要：只显示点数/周长/起终点，避免 484 行把页面撑爆。 */
    private void updateRouteSummary() {
        if (routeSummary == null || routeEdit == null) return;
        String text = routeEdit.getText().toString().trim();
        if (text.isEmpty()) {
            routeSummary.setText("未设置路线");
            return;
        }
        int points = 0;
        String first = null, last = null;
        for (String line : text.split("\n")) {
            String t = line.trim();
            if (t.isEmpty()) continue;
            points++;
            if (first == null) first = t;
            last = t;
        }
        double meters = 0.0;
        try {
            List<GeoPoint> pts = RouteUtils.parse(text);
            if (pts.size() > 1) meters = RouteUtils.length(pts);
        } catch (Throwable ignored) { }
        StringBuilder sb = new StringBuilder();
        sb.append("共 ").append(points).append(" 个点");
        if (meters > 0) sb.append(String.format(Locale.US, " · 周长约 %.0f 米", meters));
        sb.append('\n').append("起点 ").append(first == null ? "-" : first);
        if (last != null && !last.equals(first)) sb.append('\n').append("终点 ").append(last);
        routeSummary.setText(sb.toString());
    }

    private void applyBuiltinRoute(String id, String label) {
        String route = BuiltinRoutes.get(id);
        if (route == null || route.isEmpty()) {
            Toast.makeText(this, "内置路线数据缺失", Toast.LENGTH_SHORT).show();
            return;
        }
        routeEdit.setText(route);
        // 标准跑道两圈约 800m，把目标距离设为 0.8km 起步，用户可再改
        targetEdit.setText("0.8");
        if (applySettings()) {
            Toast.makeText(this, label + " 已载入（约 800m 内道，2 圈）", Toast.LENGTH_LONG).show();
        }
    }

    private void loadSettings() {
        targetEdit.setText(String.valueOf(prefs.getFloat("target_km", 3.0f)));
        speedEdit.setText(String.valueOf(prefs.getFloat("speed", 3.6f)));
        routeEdit.setText(prefs.getString("route", RouteUtils.DEFAULT_ROUTE));
        reverseCheck.setChecked(prefs.getBoolean("reverse", true));
        float speed = prefs.getFloat("speed", 3.6f);
        int position = speed < 2 ? 0 : (speed < 6 ? 1 : 2);
        modeSpinner.setSelection(position);
        paceSpinner.setSelection(prefs.getInt("pace_mode", PaceModel.MODE_REAL));
    }

    private boolean applySettings() {
        try {
            float target = Float.parseFloat(targetEdit.getText().toString().trim());
            float speed = Float.parseFloat(speedEdit.getText().toString().trim());
            if (target <= 0 || speed <= 0) throw new NumberFormatException();
            List<GeoPoint> route = RouteUtils.parse(routeEdit.getText().toString());
            prefs.edit()
                    .putFloat("target_km", target)
                    .putFloat("speed", speed)
                    .putString("route", routeEdit.getText().toString())
                    .putBoolean("reverse", reverseCheck.isChecked())
                    .putInt("pace_mode", paceSpinner.getSelectedItemPosition())
                    .apply();
            currentRoute = route;
            mapView.setRoute(route);
            return true;
        } catch (Exception e) {
            Toast.makeText(this, "参数错误：" + e.getMessage(), Toast.LENGTH_LONG).show();
            return false;
        }
    }

    private void applyRouteToMap() {
        try {
            currentRoute = RouteUtils.parse(routeEdit.getText().toString());
            mapView.setRoute(currentRoute);
        } catch (Exception e) {
            appendLog("路线预览失败：" + e.getMessage());
        }
    }

    /**
     * 一键自检：授权 → 注册 provider → 写一帧 → 回读对比。
     *
     * 关键在于「回读」这一步：注入到系统之后，再读 LocationManager 的
     * lastKnownLocation。偏差小于 60 米说明系统对外广播的就是我们的坐标，
     * 乐跑只要读系统定位就一定拿得到；偏差很大说明链路根本没通。
     */
    private void checkMockLocation() {
        StringBuilder sb = new StringBuilder();

        // 1) 授权态
        sb.append(MockGate.describe(this)).append("\n");

        // 2) 本应用定位权限
        if (Build.VERSION.SDK_INT >= 23
                && checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            sb.append("✗ 本应用定位权限：未授予（自检需要它来回读）\n");
            mockStatusText.setText(sb.toString());
            mockStatusText.setTextColor(C_RED_T);
            requestRuntimePermissions();
            return;
        }

        // 3) 选一个探针坐标：优先路线起点，没有路线就用真实位置往北 200 米
        Location real = currentRealGps();
        double lat, lng;
        List<GeoPoint> route = currentRoute;
        if (route == null && routeEdit != null) {
            try { route = RouteUtils.parse(routeEdit.getText().toString()); } catch (Throwable ignored) { }
        }
        if (route != null && !route.isEmpty()) {
            lat = route.get(0).lat;
            lng = route.get(0).lng;
            sb.append(String.format(Locale.getDefault(), "· 探针坐标：路线起点 %.6f, %.6f\n", lat, lng));
        } else if (real != null) {
            lat = real.getLatitude() + 0.0018;
            lng = real.getLongitude();
            sb.append(String.format(Locale.getDefault(), "· 探针坐标：真实位置北侧约 200 米 %.6f, %.6f\n", lat, lng));
        } else {
            lat = 26.05080;
            lng = 119.20010;
            sb.append(String.format(Locale.getDefault(), "· 探针坐标：默认旗山校区 %.6f, %.6f\n", lat, lng));
        }

        // 4) 注入 + 回读
        sb.append(Injector.probeReport(this, lat, lng));

        // 5) 真机直跑兼容性预判（v3.21）：不同 Android 版本高德对 mock 的采信度不同
        sb.append("\n── 设备兼容性预判 ──\n").append(EnvProbe.realMachineAdvice());

        // 6) 剩下的交给用户判断
        sb.append("\n提示：开始轨迹后指针会持续落在路线上。")
          .append("\n若这里全绿，乐跑仍显示 0.00 公里 +「GPS信号弱」，")
          .append("那就是乐跑的高德定位 SDK 在拒收模拟位置，真机无解，")
          .append("只能靠 VMOS / 太极 等 Xposed 容器加载模块洗白 mock 标记，或换 Android 13+ 设备。");

        mockStatusText.setText(sb.toString());
        boolean green = sb.indexOf("✗") < 0;
        mockStatusText.setTextColor(green ? C_GREEN_T : C_RED_T);
    }

    private void exportDiagnostic() {
        try {
            String path = CrashLog.export(this);
            appendLog("诊断日志：" + path);
            TraceLog.sys(this, "导出诊断日志", path);
            Toast.makeText(this, "诊断日志已保存：" + path + "，可通过项目 Issues 反馈", Toast.LENGTH_LONG).show();
        } catch (Throwable t) {
            appendLog("导出日志失败：" + t.getMessage());
            TraceLog.sys(this, "导出诊断日志失败", t.getMessage());
            CrashLog.saveCrash(this, t);
        }
    }

    private void appendLog(String message) {
        if (logText == null) return;
        String line = "[" + timeFormat.format(new Date()) + "] " + message;
        CharSequence existing = logText.getText();
        if (existing.length() > 3000) {
            logText.setText(line);
        } else {
            logText.setText(existing + "\n" + line);
        }
    }
}
