package com.runpilot.app;

import android.location.Location;
import android.location.LocationManager;
import android.telephony.CellInfo;
import android.telephony.CellLocation;
import android.telephony.gsm.GsmCellLocation;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * 基站模拟层（v3.24，参照 FakeLocation 的「多层一致性」思路）。
 *
 * 为什么需要：微信/腾讯定位风控不只读 GPS，还会交叉验证基站。当 GPS 被接管到
 * 打卡点、基站却仍报告真实位置（如宿舍）时，二者地理位置矛盾，就会被判为模拟。
 * 本层在微信进程内把 TelephonyManager 的基站信息也改写到目标点附近，
 * 让「GPS + 基站」指向同一位置，消除矛盾。
 *
 * 与 GPS 层的关系：只在 {@link LocSource#isActive()} 为真时接管；坐标一律取自
 * 同一个 LocSource，因此基站与 GPS 天然同源、不会各说各话。
 *
 * 兼容策略（重要）：
 *  - Android 各版本 CellInfo/CellIdentity 的字段与构造器差异很大，全部走反射，
 *    编译期不引用隐藏 API；
 *  - 每一条 hook 单独 try/catch，某机型上某一项失败不影响其它项与定位主流程；
 *  - getCellLocation() 走公开稳定的 GsmCellLocation，作为所有版本都成立的保底；
 *  - 同一打卡点的 LAC/CID 由坐标确定性派生，避免跳变被识别为假数据。
 *
 * 能力边界（如实说明）：本层只改「本进程读到的基站信息」，不改运营商网络的真实注册，
 * 也不联网查真实基站库。小程序服务端若用自有的基站指纹库二次核验，仍可能不通过。
 */
public final class CellTowerSpoof {

    private static final String TAG = "[RunPilot] CellTower";

    // 中国移动：MCC=460 MNC=00；LAC/CID 由坐标派生
    private static final int MCC = 460;
    private static final int MNC = 0;

    private CellTowerSpoof() { }

    /**
     * 安装基站 hook。仅对微信进程调用。
     * @param state 定位源（与 GPS 层共用，保证同源）
     * @param lp    Xposed 包加载参数
     */
    public static void install(final LocSource state, XC_LoadPackage.LoadPackageParam lp) {
        if (lp == null || lp.classLoader == null) return;

        final Class<?> tm;
        try {
            tm = XposedHelpers.findClass("android.telephony.TelephonyManager", lp.classLoader);
        } catch (Throwable t) {
            XposedBridge.log(TAG + " TelephonyManager not found: " + t.getMessage());
            return;
        }

        // 1) getCellLocation —— 公开 API，最稳，保底项
        hookCellLocation(state, tm);

        // 2) getAllCellInfo —— SDK 主流入口（腾讯/高德都读）
        hookAllCellInfo(state, tm);

        // 3) getNeighboringCellInfo —— 部分 SDK 用它做交叉校验
        hookNeighboring(state, tm);

        // 4) 运营商 / 网络标识 —— 让 MCC/MNC 与伪造基站一致
        hookOperator(state, tm);

        XposedBridge.log(TAG + " installed for " + lp.packageName);
    }

    /** 派生当前应上报的基站参数；非激活返回 null。 */
    private static CellParams params(LocSource state) {
        if (state == null || !state.isActive()) return null;
        TrackState.Fix f = state.current();
        if (f == null) return null;

        // 微信全链路吐 GCJ-02，基站落点也用 GCJ-02 保持一致
        double[] gcj = GeoUtils.wgs84ToGcj02(f.lat, f.lng);
        double lat = gcj[0];
        double lng = gcj[1];

        // 由坐标量化派生稳定的 LAC/CID：同一打卡点每次值一致，不同点也不同，
        // 且幅度落在真实网络的常见区间内，避免「恒定值」和「乱跳」两种假数据特征。
        int qLat = (int) Math.floor(lat * 100.0);   // ~1km 网格
        int qLng = (int) Math.floor(lng * 100.0);
        int lac = 4000 + Math.abs((qLat * 73 + qLng * 131) % 20000);      // 4000..23999
        int cid = 100000 + Math.abs((qLat * 9173 + qLng * 3571) % 900000); // 100000..999999
        return new CellParams(MCC, MNC, lac, cid, lat, lng);
    }

    // ---------------- 1) getCellLocation ----------------
    private static void hookCellLocation(final LocSource state, Class<?> tm) {
        try {
            XposedHelpers.findAndHookMethod(tm, "getCellLocation", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    CellParams c = params(state);
                    if (c == null) return;
                    try {
                        // 构造器与 setLac/setCid 在新 SDK 均被隐藏，全部走反射，
                        // 运行时由真机框架提供实现，不依赖编译期可见性。
                        Class<?> gcl = XposedHelpers.findClass(
                                "android.telephony.gsm.GsmCellLocation", null);
                        Object g;
                        try {
                            g = XposedHelpers.newInstance(gcl,
                                    Integer.valueOf(c.lac), Integer.valueOf(c.cid));
                        } catch (Throwable e) {
                            g = XposedHelpers.newInstance(gcl);
                            XposedHelpers.callMethod(g, "setLac", Integer.valueOf(c.lac));
                            XposedHelpers.callMethod(g, "setCid", Integer.valueOf(c.cid));
                        }
                        p.setResult(g);
                    } catch (Throwable ignored) { }
                }
            });
        } catch (Throwable t) {
            XposedBridge.log(TAG + " getCellLocation skipped: " + t.getMessage());
        }
    }

    // ---------------- 2) getAllCellInfo ----------------
    private static void hookAllCellInfo(final LocSource state, Class<?> tm) {
        try {
            XposedHelpers.findAndHookMethod(tm, "getAllCellInfo", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    CellParams c = params(state);
                    if (c == null) return;
                    List<CellInfo> out = new ArrayList<CellInfo>();
                    CellInfo gsm = buildCellInfo("CellInfoGsm", "CellIdentityGsm", c,
                            c.mcc, c.mnc, c.lac, c.cid, 0, 0);
                    if (gsm != null) out.add(gsm);
                    // LTE：ci 直接用 cid，tac 用 lac 的低 16 位，构造更贴近现网
                    CellInfo lte = buildCellInfo("CellInfoLte", "CellIdentityLte", c,
                            c.mcc, c.mnc, c.cid, 0, 0, 0);
                    if (lte != null) out.add(lte);
                    if (!out.isEmpty()) p.setResult(out);
                }
            });
        } catch (Throwable t) {
            XposedBridge.log(TAG + " getAllCellInfo skipped: " + t.getMessage());
        }
    }

    /**
     * 反射构造一个 CellInfo 并写入 identity 字段与基站落点。
     * 字段名/构造器在各 Android 版本间有差异，全部软失败。
     */
    private static CellInfo buildCellInfo(String infoCls, String idCls,
                                          CellParams c, Object... idArgs) {
        try {
            Object identity = XposedHelpers.newInstance(
                    XposedHelpers.findClass("android.telephony." + idCls, null), idArgs);
            // 基站落点（CellIdentity.mLocation）—— 让「按基站算位置」的 SDK 也落在目标点
            try {
                Location loc = new Location(LocationManager.GPS_PROVIDER);
                loc.setLatitude(c.lat);
                loc.setLongitude(c.lng);
                loc.setAccuracy(20f);
                XposedHelpers.setObjectField(identity, "mLocation", loc);
            } catch (Throwable ignored) { }
            // 部分版本字段是 mCellIdentity / cellIdentity
            Object info;
            try {
                info = XposedHelpers.newInstance(
                        XposedHelpers.findClass("android.telephony." + infoCls, null));
            } catch (Throwable e) {
                return null;
            }
            boolean set = false;
            for (String f : new String[]{"mCellIdentity", "cellIdentity"}) {
                try { XposedHelpers.setObjectField(info, f, identity); set = true; break; }
                catch (Throwable ignored) { }
            }
            if (!set) {
                try { XposedHelpers.callMethod(info, "setCellIdentity", identity); set = true; }
                catch (Throwable ignored) { }
            }
            return set ? (CellInfo) info : null;
        } catch (Throwable t) {
            return null;
        }
    }

    // ---------------- 3) getNeighboringCellInfo ----------------
    private static void hookNeighboring(final LocSource state, Class<?> tm) {
        try {
            XposedHelpers.findAndHookMethod(tm, "getNeighboringCellInfo", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    CellParams c = params(state);
                    if (c == null) return;
                    List<Object> out = new ArrayList<Object>();
                    try {
                        Class<?> nci = XposedHelpers.findClass(
                                "android.telephony.NeighboringCellInfo", null);
                        // 3 个邻区，CID 有小偏移，信号强度递减，模拟真实邻区形态
                        int[] off = {17, 42, 91};
                        int[] rssi = {18, 24, 29};
                        for (int i = 0; i < off.length; i++) {
                            Object cell = XposedHelpers.newInstance(nci,
                                    Integer.valueOf(rssi[i]), Integer.valueOf(c.mcc),
                                    Integer.valueOf(c.mnc), Integer.valueOf(c.lac),
                                    Integer.valueOf(c.cid + off[i]));
                            out.add(cell);
                        }
                        p.setResult(out);
                    } catch (Throwable ignored) { }
                }
            });
        } catch (Throwable t) {
            XposedBridge.log(TAG + " getNeighboringCellInfo skipped: " + t.getMessage());
        }
    }

    // ---------------- 4) 运营商 / 网络标识 ----------------
    private static void hookOperator(final LocSource state, Class<?> tm) {
        final String opNum = String.format(Locale.US, "%03d%02d", MCC, MNC); // "46000"
        String[] numMethods = {"getNetworkOperator", "getSimOperator"};
        for (final String m : numMethods) {
            try {
                XposedHelpers.findAndHookMethod(tm, m, new XC_MethodHook() {
                    @Override protected void afterHookedMethod(MethodHookParam p) {
                        if (params(state) != null) p.setResult(opNum);
                    }
                });
            } catch (Throwable t) {
                XposedBridge.log(TAG + " " + m + " skipped: " + t.getMessage());
            }
        }
        String[] nameMethods = {"getNetworkOperatorName", "getSimOperatorName"};
        for (final String m : nameMethods) {
            try {
                XposedHelpers.findAndHookMethod(tm, m, new XC_MethodHook() {
                    @Override protected void afterHookedMethod(MethodHookParam p) {
                        if (params(state) != null) p.setResult("CHINA MOBILE");
                    }
                });
            } catch (Throwable t) {
                XposedBridge.log(TAG + " " + m + " skipped: " + t.getMessage());
            }
        }
    }

    /** 一次派生结果的不可变容器。 */
    private static final class CellParams {
        final int mcc, mnc, lac, cid;
        final double lat, lng;
        CellParams(int mcc, int mnc, int lac, int cid, double lat, double lng) {
            this.mcc = mcc; this.mnc = mnc; this.lac = lac; this.cid = cid;
            this.lat = lat; this.lng = lng;
        }
    }
}
