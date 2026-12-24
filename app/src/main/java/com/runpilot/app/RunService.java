package com.runpilot.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.location.LocationManager;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.PowerManager;
import android.os.SystemClock;

import java.util.List;
import java.util.Locale;

public class RunService extends Service {
    public static final String ACTION_START = "com.runpilot.app.START";
    public static final String ACTION_STOP = "com.runpilot.app.STOP";
    public static final String ACTION_STATUS = "com.runpilot.app.STATUS";

    public static final String EXTRA_MESSAGE = "message";
    public static final String EXTRA_DISTANCE = "distance";
    public static final String EXTRA_SPEED = "speed";
    public static final String EXTRA_AVG_SPEED = "avg_speed";
    public static final String EXTRA_LAT = "lat";
    public static final String EXTRA_LNG = "lng";
    public static final String EXTRA_RUNNING = "running";
    public static final String EXTRA_ERROR = "error";
    /** 本帧注入是否被系统接受（false 多半是没授「模拟位置信息应用」）。 */
    public static final String EXTRA_MOCK_OK = "mock_ok";
    /** 累计成功写入的帧数，用来一眼看出注入是不是真的在跑。 */
    public static final String EXTRA_POINTS = "points";

    private static final String CHANNEL_ID = "runpilot_channel";
    private static final String PREFS = "runpilot";

    /* v3.8 断点续跑状态：服务被系统回收后重启时，不能从路线起点重新画一条直线。 */
    private static final String P_RUN_ACTIVE = "run_active";
    private static final String P_RUN_TRAVELED = "run_traveled";
    private static final String P_RUN_ELAPSED = "run_elapsed_ms";
    private static final String P_RUN_LAT = "run_lat";
    private static final String P_RUN_LNG = "run_lng";
    private static final String P_RUN_HOLDING = "run_holding";
    /** v3.10：实际注入点之间的累计里程（乐跑真正拿到的距离），用于配速闭环校准。 */
    private static final String P_RUN_GPS_METERS = "run_gps_meters";

    private HandlerThread thread;
    private Handler handler;
    private LocationManager locationManager;
    private PowerManager.WakeLock wakeLock;
    private List<GeoPoint> route;
    private double targetMeters;
    private double baseSpeed;
    private int paceMode;
    private boolean autoReverse;
    private boolean running;
    private double traveled;
    private long lastTick;
    private long startElapsed;
    private PaceModel pace;
    private double instantSpeed;
    private long injected;
    private boolean mockOk = true;
    private boolean warming = false;
    private boolean holding = false;
    private boolean resumeLock = false;
    private long resumeLockUntil;
    private GeoPoint lastInjectPoint;
    /** 实际注入点之间累计的球面距离（米）——乐跑看到的里程按这个走。 */
    private double gpsMeters;

    /** 起点预热时长：先在起点静止注入，让乐跑第一次定位就锁在路线起点。
     *  否则它会先记到真机真实位置，再跳到我们的路线，地图上就是一条穿河直线。 */
    private static final long WARMUP_MS = 2800L;

    /** 服务被系统回收后重启：先在断点静止钉 1.5 秒，再继续跑，防止恢复瞬间跳线。 */
    private static final long RESUME_LOCK_MS = 1500L;

    private final Runnable tickRunnable = new Runnable() {
        @Override
        public void run() {
            if (!running) return;
            long now = SystemClock.elapsedRealtime();
            double dt = (now - lastTick) / 1000.0;
            lastTick = now;
            if (dt <= 0 || dt > 5) dt = 1.0;
            acquireWakeLock();

            // ---- 首次启动：把坐标钉在起点，速度 0，持续注入 ----
            if (warming) {
                long w = now - startElapsed;
                if (w < WARMUP_MS) {
                    RouteUtils.Position st = RouteUtils.positionAt(route, 0, autoReverse);
                    boolean wok = pushWithRetry(st.point.lat, st.point.lng, st.bearing, 0, 4.0f);
                    lastInjectPoint = st.point;
                    handlePushResult(wok);
                    if (mockOk) {
                        broadcast(String.format(Locale.getDefault(),
                                "正在锁定起点位置 %.1f 秒（防止乐跑记到真实位置）…",
                                (WARMUP_MS - w) / 1000.0), true);
                    }
                    saveState();
                    handler.postDelayed(this, 200);
                    return;
                }
                warming = false;
                startElapsed = now;   // 配速与平均速度从正式开跑重新计时
                lastTick = now;
            }

            // ---- 服务被系统回收后重启：先钉在上次断点，再继续 ----
            if (resumeLock) {
                if (now < resumeLockUntil) {
                    GeoPoint p = lastInjectPoint != null
                            ? lastInjectPoint
                            : RouteUtils.positionAt(route, traveled, autoReverse).point;
                    boolean rok = pushWithRetry(p.lat, p.lng, 0, 0, 4.0f);
                    handlePushResult(rok);
                    broadcast("服务已恢复，正在重新锁定断点…", true);
                    handler.postDelayed(this, 200);
                    return;
                }
                resumeLock = false;
                broadcast("✓ 已从断点恢复注入，继续原轨迹", true);
            }

            // ---- v3.8 达标保持：绝不撤掉模拟位置，否则乐跑会立刻跳回真实 GPS ----
            if (holding) {
                GeoPoint p = lastInjectPoint != null
                        ? lastInjectPoint
                        : RouteUtils.positionAt(route, Math.max(0, traveled - 0.1), autoReverse).point;
                StepVibrator.updateSpeed(0);
                boolean hok = pushWithRetry(p.lat, p.lng, 0, 0, 4.0f);
                handlePushResult(hok);
                broadcast("已跑满目标距离，正在锁定终点。请在乐跑里点「结束」，再回来点「停止」", true);
                saveState();
                handler.postDelayed(this, 1000);
                return;
            }

            long elapsedSec = Math.max(0, (now - startElapsed) / 1000);
            double curveFactor = curveFactorAt(traveled);
            instantSpeed = pace.speedAt(elapsedSec, traveled, targetMeters, curveFactor);

            // ---- v3.10 配速闭环 ----
            // 旧版把「路线弧长 traveled」当成乐跑里程，但注入点带抖动，实际两点间球面距离
            // 比弧长多约 2%~6%；再加上 PaceModel 的 1.02 补偿，设定 3.6 m/s 时乐跑会显示
            // 3.8 m/s 左右（配速偏快 10~20 秒）。这里按真实注入里程反算比例，逐帧收敛：
            //   偏差 = 设定速度 × 已跑时间 - 实际注入里程
            //   修正系数 = 1 + 偏差 / (设定速度 × 已跑时间)，限幅 ±12%，避免瞬跳。
            if (elapsedSec >= 2 && gpsMeters > 1.0) {
                double expect = baseSpeed * elapsedSec;
                if (expect > 1.0) {
                    double corr = 1.0 + (expect - gpsMeters) / expect;
                    if (corr < 0.88) corr = 0.88;
                    if (corr > 1.12) corr = 1.12;
                    instantSpeed *= corr;
                }
            }
            traveled += instantSpeed * dt;

            if (traveled >= targetMeters) {
                traveled = targetMeters;
                holding = true;
                instantSpeed = 0;
                RouteUtils.Position end = RouteUtils.positionAt(route, targetMeters, autoReverse);
                lastInjectPoint = end.point;
                StepVibrator.updateSpeed(0);
                boolean eok = pushWithRetry(end.point.lat, end.point.lng, end.bearing, 0, 4.0f);
                handlePushResult(eok);
                saveState();
                updateNotification("已达标，正在锁定终点位置");
                broadcast("已跑满目标距离，正在锁定终点。请在乐跑里点「结束」，再回来点「停止」", true);
                handler.postDelayed(this, 1000);
                return;
            }

            RouteUtils.Position pos = RouteUtils.positionAt(route, traveled, autoReverse);
            boolean ok = injectLocation(pos, instantSpeed);
            if (!ok) {
                // 不立刻停服：用户可能正要去授权，授权后下一帧会自动恢复。
                handlePushResult(false);
                handler.postDelayed(this, 1000);
                return;
            }
            handlePushResult(true);
            injected++;
            // 展示用「实际注入里程」算平均配速，和乐跑界面看到的保持一致
            double avgSpeed = elapsedSec > 0 ? (gpsMeters > 0 ? gpsMeters : traveled) / elapsedSec : instantSpeed;
            broadcast(String.format(Locale.getDefault(),
                    "已运行 %.2f km · 当前 %.2f m/s · 平均 %.2f m/s（配速 %s）/km · 已推送 %d 帧",
                    (gpsMeters > 0 ? gpsMeters : traveled) / 1000.0,
                    instantSpeed, avgSpeed, paceText(avgSpeed), injected), true);
            saveState();
            // 真实 GPS 大约 1 秒一个点，按秒注入更自然
            handler.postDelayed(this, Injector.INTERVAL_MS);
        }
    };

    /** 注入失败时重建 provider 再试一次，防止 provider 被系统/其它软件移除后永久卡住。 */
    private boolean pushWithRetry(double lat, double lng, double bearing, double speed, float accuracy) {
        boolean ok = Injector.push(locationManager, lat, lng, bearing, speed, accuracy);
        if (!ok) {
            Injector.prepare(locationManager);
            ok = Injector.push(locationManager, lat, lng, bearing, speed, accuracy);
        }
        return ok;
    }

    /** 只在状态变化时播报，避免每秒刷同一句错误。 */
    private void handlePushResult(boolean ok) {
        if (ok && !mockOk) {
            mockOk = true;
            broadcast("✓ 模拟位置授权已恢复，继续注入", true);
        } else if (!ok && mockOk) {
            mockOk = false;
            broadcast("✗ 系统拒绝模拟位置：开发者选项 → 选择模拟位置信息应用 → 勾选「步道智跑」", true);
        }
    }

    /**
     * 取当前位置前后各一段的方位差，估算弯道系数。
     * 折返点附近会出现 180° 掉头，这里单独排除，避免误判成急弯。
     */
    private double curveFactorAt(double atDistance) {
        if (route == null || route.size() < 3) return 1.0;
        double total = RouteUtils.length(route);
        if (total <= 0) return 1.0;
        double cycle = autoReverse ? total * 2 : total;
        double phase = atDistance % cycle;
        if (autoReverse && Math.abs(phase - total) < 12) return 1.0;

        try {
            RouteUtils.Position a = RouteUtils.positionAt(route, atDistance, autoReverse);
            RouteUtils.Position b = RouteUtils.positionAt(route, atDistance + 8, autoReverse);
            double diff = Math.abs(b.bearing - a.bearing);
            if (diff > 180) diff = 360 - diff;
            if (diff > 120) return 1.0;   // 掉头，不算弯道
            return 1 - Math.min(0.30, diff / 90.0 * 0.30);
        } catch (Exception e) {
            return 1.0;
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        locationManager = (LocationManager) getSystemService(Context.LOCATION_SERVICE);
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        if (pm != null) {
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "RunPilot:TrackWakeLock");
            wakeLock.setReferenceCounted(false);
        }
        createChannel();
        thread = new HandlerThread("RunPilot-Worker");
        thread.start();
        handler = new Handler(thread.getLooper());
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        if (ACTION_STOP.equals(action)) {
            clearState();
            stopRun("已手动停止");
            TraceLog.run(this, "注入服务停止", "收到手动停止指令，已撤下 test provider");
            return START_NOT_STICKY;
        }
        if (running) return START_STICKY;

        if (!loadSettings()) {
            stopForeground(true);
            stopSelf();
            return START_NOT_STICKY;
        }

        boolean freshStart = ACTION_START.equals(action);
        running = true;
        traveled = 0;
        gpsMeters = 0;
        injected = 0;
        mockOk = true;
        instantSpeed = baseSpeed;
        warming = false;
        holding = false;
        resumeLock = false;
        lastInjectPoint = null;
        startElapsed = SystemClock.elapsedRealtime();
        lastTick = startElapsed;
        pace = new PaceModel(baseSpeed, paceMode);
        acquireWakeLock();

        if (freshStart) {
            clearState();
            warming = true;
        } else if (restoreState()) {
            resumeLock = true;
            resumeLockUntil = SystemClock.elapsedRealtime() + RESUME_LOCK_MS;
        } else {
            warming = true;
        }

        try {
            startForegroundInternal();
        } catch (Throwable t) {
            // Android 14+ 对前台服务类型权限校验很严，某些 ROM 会在此抛 SecurityException。
            // 不能让它变成闪退：记录状态后继续尝试注入，用户能从首页日志看到原因。
            mockOk = false;
            broadcast("✗ 前台服务启动被系统拒绝：" + t.getMessage(), true);
            CrashLog.saveCrash(this, t);
        }

        if (!MockGate.allowed(this)) {
            mockOk = false;
            broadcast("✗ 还没有「模拟位置」授权：开发者选项 → 选择模拟位置信息应用 → 勾选「步道智跑」。授权后本服务会自动接上", true);
            TraceLog.perm(this, "模拟位置", false, "注入前检测：未授权，provider 注册被拒");
        } else if (!Injector.prepare(locationManager)) {
            mockOk = false;
            broadcast("✗ provider 注册被拒绝，请重启一次开发者选项后再试", true);
            TraceLog.inject(this, "注册 test provider", false, "系统拒绝 addTestProvider，建议重启开发者选项");
        } else {
            broadcast(freshStart ? "✓ 前台服务已启动，开始注入轨迹"
                                 : "✓ 前台服务已恢复，正在接回原轨迹", true);
            TraceLog.perm(this, "模拟位置", true, "注入前检测：已授权");
            TraceLog.inject(this, "注册 test provider", true, "gps + network 已接管，开始注入轨迹");
        }
        handler.post(tickRunnable);
        return START_STICKY;
    }

    private boolean loadSettings() {
        SharedPreferences p = getSharedPreferences(PREFS, MODE_PRIVATE);
        try {
            route = RouteUtils.parse(p.getString("route", RouteUtils.DEFAULT_ROUTE));
            // 与 TrackConfig 写配置时用同一套边界：乐跑对配速区间（3'00"~10'00"/km）
            // 和单次里程（≤21km）有硬性判定，超出直接不计成绩。
            double km = Math.max(1.0, Math.min(21.0, (double) p.getFloat("target_km", 3.0f)));
            targetMeters = km * 1000.0;
            baseSpeed = Math.max(1.7, Math.min(5.0, (double) p.getFloat("speed", 3.6f)));
            paceMode = p.getInt("pace_mode", PaceModel.MODE_REAL);
            autoReverse = p.getBoolean("reverse", true);
            return true;
        } catch (Exception e) {
            broadcast("路线解析失败：" + e.getMessage(), false);
            return false;
        }
    }

    /** 把断点状态写进 SharedPreferences；用 commit 保证被系统回收前落盘。 */
    private void saveState() {
        try {
            SharedPreferences.Editor e = getSharedPreferences(PREFS, MODE_PRIVATE).edit();
            e.putBoolean(P_RUN_ACTIVE, true);
            e.putFloat(P_RUN_TRAVELED, (float) traveled);
            e.putFloat(P_RUN_GPS_METERS, (float) gpsMeters);
            e.putLong(P_RUN_ELAPSED, Math.max(0, SystemClock.elapsedRealtime() - startElapsed));
            e.putBoolean(P_RUN_HOLDING, holding);
            if (lastInjectPoint != null) {
                e.putString(P_RUN_LAT, String.valueOf(lastInjectPoint.lat));
                e.putString(P_RUN_LNG, String.valueOf(lastInjectPoint.lng));
            }
            e.commit();
        } catch (Throwable ignored) { }
    }

    private void clearState() {
        try {
            SharedPreferences.Editor e = getSharedPreferences(PREFS, MODE_PRIVATE).edit();
            e.putBoolean(P_RUN_ACTIVE, false);
            e.remove(P_RUN_TRAVELED);
            e.remove(P_RUN_GPS_METERS);
            e.remove(P_RUN_ELAPSED);
            e.remove(P_RUN_LAT);
            e.remove(P_RUN_LNG);
            e.remove(P_RUN_HOLDING);
            e.commit();
        } catch (Throwable ignored) { }
    }

    private boolean restoreState() {
        try {
            SharedPreferences p = getSharedPreferences(PREFS, MODE_PRIVATE);
            if (!p.getBoolean(P_RUN_ACTIVE, false)) return false;
            float saved = p.getFloat(P_RUN_TRAVELED, -1f);
            if (saved < 0) return false;
            traveled = saved;
            gpsMeters = p.getFloat(P_RUN_GPS_METERS, (float) saved);
            holding = p.getBoolean(P_RUN_HOLDING, false);
            long elapsedMs = p.getLong(P_RUN_ELAPSED, 0);
            startElapsed = SystemClock.elapsedRealtime() - elapsedMs;
            String lat = p.getString(P_RUN_LAT, null);
            String lng = p.getString(P_RUN_LNG, null);
            if (lat != null && lng != null) {
                lastInjectPoint = new GeoPoint(Double.parseDouble(lat), Double.parseDouble(lng));
            }
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private void acquireWakeLock() {
        if (wakeLock != null && !wakeLock.isHeld()) wakeLock.acquire();
    }

    private void releaseWakeLock() {
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null && nm.getNotificationChannel(CHANNEL_ID) == null) {
                NotificationChannel channel = new NotificationChannel(CHANNEL_ID, "步道智跑", NotificationManager.IMPORTANCE_LOW);
                channel.setDescription("后台轨迹运行状态");
                nm.createNotificationChannel(channel);
            }
        }
    }

    private PendingIntent openIntent() {
        Intent open = new Intent(this, MainActivity.class);
        return PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0));
    }

    private Notification.Builder notificationBuilder() {
        Notification.Builder builder;
        if (Build.VERSION.SDK_INT >= 26) {
            builder = new Notification.Builder(this, CHANNEL_ID);
        } else {
            builder = new Notification.Builder(this);
        }
        return builder
                .setContentTitle("步道智跑运行中")
                .setContentText("正在按真实配速模拟轨迹")
                .setSmallIcon(android.R.drawable.ic_menu_mylocation)
                .setContentIntent(openIntent())
                .setOngoing(true);
    }

    private void startForegroundInternal() {
        Notification notification = notificationBuilder().build();
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION);
        } else {
            startForeground(1, notification);
        }
    }

    private void updateNotification(String text) {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.notify(1, notificationBuilder().setContentText(text).build());
        } catch (Throwable ignored) { }
    }

    /**
     * 注入一帧带真实抖动的位置。
     *
     * 真机没装 Xposed 框架，TrackState 里那套抖动逻辑根本不会执行，
     * 所以必须在这里（真正写坐标的地方）做。用 traveled 驱动低频正弦叠加，
     * 保证轨迹连续、可复现，不是逐帧乱跳。横向峰值约 5m、纵向约 2.5m：
     * 地图上能看出 naturally 的蛇形摆动，但不会跑出内道。
     */
    private boolean injectLocation(RouteUtils.Position pos, double speedNow) {
        GeoPoint point = pos.point;
        double jt = traveled / 9.0;
        double lateralM = 4.2 * (0.62 * Math.sin(jt) + 0.30 * Math.sin(jt * 2.3 + 0.7));
        double forwardM = 2.0 * (0.34 * Math.sin(jt * 1.3 + 1.2) + 0.16 * Math.cos(jt * 2.7));
        double br = Math.toRadians(pos.bearing);
        double dEast = forwardM * Math.sin(br) + lateralM * Math.cos(br);
        double dNorth = forwardM * Math.cos(br) - lateralM * Math.sin(br);
        double dLat = dNorth / 111320.0;
        double dLng = dEast / (111320.0 * Math.max(0.05, Math.cos(Math.toRadians(point.lat))));
        double jLat = point.lat + dLat;
        double jLng = point.lng + dLng;
        // 累计「系统实际收到」的点间距离，作为配速闭环的真实里程。
        // 上限 50m 是防瞬移保护：异常跳变不计入，避免一次脏数据把配速拉飞。
        if (lastInjectPoint != null) {
            double step = Injector.distanceMeters(lastInjectPoint.lat, lastInjectPoint.lng, jLat, jLng);
            if (step > 0 && step < 50) gpsMeters += step;
        }
        lastInjectPoint = new GeoPoint(jLat, jLng);
        // v3.38：配速-步频实时同步；低速/达标静默，避免终点继续产生步数
        StepRisk.observeSpeed(speedNow);
        StepVibrator.updateSpeed(speedNow);
        return pushWithRetry(jLat, jLng, pos.bearing, speedNow, 4.0f);
    }

    /** 把 m/s 转成中文跑步 App 常用的「X'YY\" /km」配速文本。 */
    public static String paceText(double speed) {
        if (!(speed > 0.01)) return "--'--\"";
        double secPerKm = 1000.0 / speed;
        long mm = (long) Math.floor(secPerKm / 60.0);
        long ss = Math.round(secPerKm - mm * 60.0);
        if (ss >= 60) { mm++; ss -= 60; }
        return String.format(Locale.getDefault(), "%d'%02d\"", mm, ss);
    }

    private void removeTestProviders() {
        Injector.clear(locationManager);
    }

    private void stopRun(String message) {
        running = false;
        holding = false;
        StepVibrator.stop();
        resumeLock = false;
        clearState();
        if (handler != null) handler.removeCallbacks(tickRunnable);
        broadcast(message, false);
        removeTestProviders();
        releaseWakeLock();
        stopForeground(true);
        stopSelf();
    }

    private void broadcast(String message, boolean isRunning) {
        Intent intent = new Intent(ACTION_STATUS);
        intent.setPackage(getPackageName());
        intent.putExtra(EXTRA_MESSAGE, message);
        intent.putExtra(EXTRA_RUNNING, isRunning);
        intent.putExtra(EXTRA_MOCK_OK, mockOk && isRunning);
        intent.putExtra(EXTRA_POINTS, injected);
        intent.putExtra(EXTRA_DISTANCE, traveled);
        intent.putExtra(EXTRA_SPEED, instantSpeed);
        long elapsedSec = Math.max(0, (SystemClock.elapsedRealtime() - startElapsed) / 1000);
        intent.putExtra(EXTRA_AVG_SPEED, elapsedSec > 0
                ? ((gpsMeters > 0 ? gpsMeters : traveled) / elapsedSec) : instantSpeed);
        if (lastInjectPoint != null) {
            intent.putExtra(EXTRA_LAT, lastInjectPoint.lat);
            intent.putExtra(EXTRA_LNG, lastInjectPoint.lng);
        } else if (route != null && !route.isEmpty()) {
            RouteUtils.Position pos = RouteUtils.positionAt(route, traveled, autoReverse);
            intent.putExtra(EXTRA_LAT, pos.point.lat);
            intent.putExtra(EXTRA_LNG, pos.point.lng);
        }
        sendBroadcast(intent);
    }

    @Override
    public void onDestroy() {
        boolean wasRunning = running;
        running = false;
        StepVibrator.stop();
        if (handler != null) handler.removeCallbacks(tickRunnable);
        // v3.8：异常销毁时不要主动撤掉 test provider；否则乐跑马上回落到真实 GPS。
        // 只有用户明确点「停止」时才在 stopRun() 里清掉。
        if (wasRunning) saveState();
        releaseWakeLock();
        if (thread != null) thread.quit();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
