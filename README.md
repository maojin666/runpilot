# 步道智跑（RunPilot）

一个面向安卓真机的运动轨迹模拟与定位打卡辅助 App。**主要服务福建师范大学本校**的步道乐跑场景（内置西田 / 南田内道等本校路线），**外校用户也可以在地图上自行绘制任意路线**。App 内含两大配套功能：

1. **步道乐跑轨迹模拟**：用 Android 官方模拟位置接口注入坐标，控制路线与配速，无需 root、无需 Shizuku、无需一直连电脑。
2. **微信定位打卡（配套功能）**：选择教学楼或手动输入经纬度，配合 Xposed 框架把定位注入微信进程，用于微信侧的位置打卡。此功能需要额外框架环境（见下）。

> 本项目用于 Android 定位机制学习与本地调试。请仅在合法授权、允许测试的环境中使用。

## 透明度（不做黑箱）

本应用内置 **「透明度中心」**（首页一键进入），把「申请了什么权限、用来做什么、当前有没有给、哪些是可选的」逐条摊开，并实时展示权限使用与运行日志。所有日志**只存本地、不上传、不含账号**，可一键导出或清空。

**权限清单（与 `AndroidManifest.xml` 一一对应）：**

| 权限 | 用途 | 是否必需 |
| --- | --- | --- |
| 位置（精确/粗略） | 地图定位到所在操场、校准起点 | 必需 |
| 位置（后台） | 锁屏/切后台仍持续注入 | 可选 |
| 模拟位置 | 开发者选项里「选择模拟位置信息应用」，注入生效的开关 | 必需 |
| 前台服务（位置） | 轨迹在前台服务运行，状态栏常驻通知可随时停 | 必需 |
| 通知 | 显示「正在模拟」常驻通知与状态 | 可选 |
| 保持唤醒 WAKE_LOCK | 长距离运行防止息屏中断 | 运行时持有 |
| 忽略电池优化 | 防后台冻结，跳转由你手动确认 | 可选 |
| 网络 INTERNET | 仅检查版本、拉取公开教程/路线，不传用户数据 | 可选 |
| 安装未知应用 | 应用内升级时交给系统安装器 | 可选 |
| 无障碍服务 | 自动点「允许/安装/开始」等按钮，只识别按钮文字 | 可选 |

**明确不做**：不采集通讯录、短信、照片、剪贴板、账号密码；不上传真实位置；无广告 SDK、无第三方统计埋点；不在后台偷偷联网。

## 关于本项目

这是一个用于 Android 定位机制学习与调试的个人作品，源码完全公开在本仓库，任何人都可以对照代码核验上面所说的权限用途与实际行为是否一致。开发过程中使用了大语言模型作为辅助工具，所有代码、文档与界面均由开发者审阅、编译并在真机上调试后发布，功能与稳定性以实测机型为准。

使用须知：

1. 本项目仅供学习与本地调试，请遵守所在学校、平台规则及当地法律法规，使用后果由使用者自行承担。
2. 作者不对账号异常、数据丢失、设备问题或其它直接/间接损失负责。
3. 模拟位置可能被目标应用识别，效果取决于机型、系统版本与目标策略，不作保证。
4. 请仅在你有权测试的设备与环境中使用；涉及他人设备或账号须先取得明确授权。
5. 本项目与步道乐跑、微信及其运营方无任何隶属或合作关系，相关商标归各自所有者。

## 功能

### 一、步道乐跑轨迹模拟（主功能，免 root）

- 在地图上画路线，或载入福建师范大学西田 / 南田内道等本校预设路线；外校可自画任意路线
- 设定目标距离、速度/配速，支持恒定 / 轻微变速 / 真实变速 / 间歇跑
- 起点预热、蛇形抖动、卫星与 Cn0 参数增强，轨迹更接近真实跑步
- 按实际注入里程闭环校准配速，App 同时显示 `m/s` 与 `X'YY"/km`
- 无障碍自动助手：开一次无障碍后自动推进权限与拉起乐跑
- 全机型引导：小米/红米、华为、荣耀、OPPO/一加/realme、vivo/iQOO、三星、魅族、中兴/努比亚、联想/摩托、Pixel/原生；带通用搜索法兜底
- 崩溃落盘 + 安全模式 + 首页一键导出诊断日志

### 二、微信定位打卡（配套功能，需框架）

- 教学楼下拉选择 / 手动输入经纬度，GCJ-02 自动转 WGS84
- 近距离渐进移动、远距离即时到位，30 分钟自动失效
- 防风控：平滑移动 + 自然漂移 + 速度/精度/卫星数仿真 + 清除模拟标记
- **基站模拟（v3.24，v3.26 修正）**：把基站 LAC/CID 与落点改到打卡点附近，MCC/MNC 读取真实 SIM 运营商（不再硬编码），与 GPS 指向同一位置，避免微信「GPS 在打卡点、基站却在别处」的多源一致性风控；默认开启，可在打卡弹窗里关闭。不改变运营商网络的真实注册
- 设备指纹伪装（可选，默认关闭）
- **定位桥接层（v3.30，参考 GitHub 已验证方案）**：补齐三条此前缺失的 hook 链路——①「发送位置/朋友圈签到」的 `onGetLocation` 原生回调；②微信 8.0.72 腾讯定位的 `.sapp` 包路径；③ `ClassLoader` 延迟重试兼容加固包延迟加载。只改回调入参与结果 getter，不碰 system_server / WiFi / 设备身份 / 检测绕过。发位置/朋友圈签到在微信 8.0.72 已由上游方案验证；小程序定位仍属实验性
- **腾讯定位回调适配（v3.31，微信 8.0.79 新经验）**：再补一层——hook `TencentLocationManager` 的定位请求，从 Listener 回调里拿到真实结果对象，对它的具体实现类挂 getter。解决「结果对象在动态 dex 里、hook 接口 getter 挂不上」的问题（上游 8.0.79 fix 的核心）。上游实测 Android 14 + 微信 8.0.79，其它环境需实机验证
- **总代码检查修正（v3.32）**：修复三处实质缺陷——①listener 识别条件恒真（把所有参数都当 listener 反射）已收窄为真实 listener 特征；②`onLocationChanged` hook 签名硬编码导致兜底静默失败，改为标准签名优先、失败退回真实签名；③补齐 `.sapp` 腾讯定位类缺失的速度/精度/海拔/方位/provider/时间 6 个 getter（此前只挂旧包名，8.0.72/8.0.79 挂不上），消除「坐标到了但速度时间还是真值」的多源矛盾
- **冷静模式（v3.26）**：账号被风控 / 需要解锁 / 日常聊天时开启，模块对微信零注入、环境完全干净；打卡弹窗一键切换，关掉并重启微信即恢复全部功能
- **反检测强度（v3.30 起）**：只保留标准档（静态信息伪装）；激进档（Class.forName 等高频 hook）已彻底停用——经 GitHub 已验证方案印证，这类 hook 既无用又是 native 反外挂最爱查的自曝特征，定位成功靠的是精准 hook 对的点而非堆反检测
- **依赖**：必须借助 Xposed 框架（LSPosed / 太极）把本模块挂进微信进程。Shizuku 只是授权工具，不能 hook 微信；免 root 环境可用 VMOS 自带的 Xposed
- **风险须知**：模拟定位可能被目标应用的服务端风控识别，存在账号被限制的可能；效果因机型/系统/版本而异，不作保证

### 三、乐跑步数 + 传感器仿真（v3.34，事件总闸 hook）

- **乐跑真实机制（逆向确认）**：`z9.a.onSensorChanged` 监听加速度计取三轴合成矢量 SVM=`sqrt(x²+y²+z²)`；`z9.a.b` 判定「先升后降 且 (连续下降≥2 或 峰值≥18)」为峰，再要求「距上一步≥250ms 且 峰谷差≥动态阈值(1.3~4.3)」记 1 步；`RunHelper.f43775o1` 用 180 样本 MAD 判运动状态（>5 跑步 / (2,5] 走 / <1.5 静止）；`cheatMonitoringPlan4/5/6` 校验「新增步数 ≤ step_num」累计作弊
- **波形已仿真验证**：当前 9.8→38→26→9.8 梯形脉冲 + 三轴同相，在 10/20/50/100Hz 采样下检出步数都是真实步数的 100%，SVM 峰谷 16.5~58.9（峰值远超 18），MAD 14.4（判「跑步」）。波形本身正确
- **v3.34 结构修复**：此前 v3.27~v3.33.1 一直挂在 `registerListener → listener.onSensorChanged` 链上，依赖 listener 对象身份不被加固校验；改为 hook 唯一的事件总闸 `SystemSensorManager$SensorEventQueue.dispatchSensorEvent`，在 `arraycopy` 之前改写 `values` 数组，不替换 listener 对象、天然覆盖全部 `registerListener` 重载。原 DIRECT/PROXY 路径降级为互斥兜底，仅当总闸未装上时启用
- **生效自检（无需 adb）**：每 3 秒写 `/sdcard/Download/runpilot_sensor_diag.txt`；logcat 过滤 `[RunPilot] spoof diag`。应看 `path=QUEUE`、`calls(+N)>0`、`applied(+N)>0`、`active=true`、`speed>0.25`。`calls(+N)=0` 说明模块未注入乐跑进程或 native 直读传感器；`active=false` 说明配置未驱动
- **陀螺仪与姿态补全**：`TYPE_GYROSCOPE` / `TYPE_GYROSCOPE_UNCALIBRATED` 与加速度同频同相位、摆臂幅度 ~2 rad/s，过「峰值前后 200ms 内角速度 ≥15°/s、相位差 <±80ms、相关 >0.7」的跨轴校验；同步覆盖 `TYPE_ROTATION_VECTOR` / `TYPE_GAME_ROTATION_VECTOR` / `TYPE_LINEAR_ACCELERATION` / 未校准加速度通道
- **静止保护**：起跑前/暂停时恢复真实传感器值，让 MAD 正确判静止，避免锁定在峰值制造新假象
- 跑步配置卡片有「步数+陀螺仪仿真」开关，默认开、可关闭回退；STEP_COUNTER 保留为微信兼容层
- **物理震动脉冲（v3.35，可选实验通道，默认关）**：配置卡片可勾选，按步频节拍驱动马达机械激励本机加速度计，节拍与 `StepEngine.stepHz` 同源（≈324ms/步、占空比 45%，相邻峰间隔 >250ms），有振幅控制时强制满幅；同时自检本机真实加速度，按 `z9.a.b` 判据每 3 秒写 `/sdcard/Download/runpilot_vibe_diag.txt`（`svmMax / mad180 / stepsPerMin / verdict`），不连 adb 即可判定是否达标。注意马达主频 150~200Hz 远高于步频，效果随机型/握持差异大，且有耗电与「摇步器」识别风险，不能替代 Xposed 注入
- **边界**：只在 Xposed/LSPosed/VMOS 确实注入 `com.lptiyu.tanke`（含 `:mult` 子进程）时生效；免框架「模拟位置信息应用」路线不会执行任何 Xposed 代码，Java 层无法凭空写入传感器事件，此时只能靠真实物理晃动或模拟器 shake 网关。native 层直接读 `/dev/sensor` 或服务端步态画像同样无法覆盖，效果以实机验证为准

## 实测范围

- **步道乐跑轨迹模拟：真机已实测可跑通**（免 root，主线功能）
- **微信定位打卡：需要在 Xposed 框架环境中使用**；VMOS Pro 自带 Root + Xposed 开关，可作为免 root 方案，但具体机型/微信版本能否跑通请以实机验证为准，不保证通用
- **云手机 / 模拟器未实测，不保证可用**

## 目录结构

```text
app/src/main/java/com/runpilot/app/   源码
app/src/main/assets/                  引导页、地图页、教程、内置路线、教学楼预设
xposed-api/                           Xposed 编译期桩（不进 dex）
build.sh                              不依赖 Gradle 的打包脚本
signing/                              本地签名材料（不入库）
output/                               构建产物（不入库）
tools/upload_to_github.py              可选：通过 GitHub REST API 上传仓库
CHANGELOG.md                          完整版本演进与开发过程（v1.0 → v3.33）
```

透明度相关源码：`TransparencyActivity.java`（权限清单与日志页）、`TraceLog.java`（本地运行日志）。

## 在线热更新（v3.21+）

原生注入逻辑（定位/无障碍/Xposed）必须随 APK 走，但页面、数据与**步数参数**可在线更新，
改引导文案、地图、内置路线、教学楼坐标、震动占空比/步频/峰谷幅值**不用重装 APK**：

- App 启动后台静默拉取 `assets/hot_manifest.json`，版本变化才下载对应文件；
- 下载内容存本地私有目录，WebView 与 JSON 读取统一走 `HotAssets`，断网自动回落内置 assets；
- 默认源 GitHub raw，备用 jsDelivr CDN；App 自检卡片可手动「检查在线更新」。

维护方法：改完某个 H5/JSON 后，把 `hot_manifest.json` 里对应版本 +1 并同步仓库即可。

**步数参数热更新（v3.36 / v3.37 / v3.38）**：`assets/step_profile.json` 控制 `channel / peak / valley / duty / cadenceBias / minIntervalMs / autoTune / targetSpm / acousticGain / carrierHz / riskGuard / thermalDerate / jitterPct / maxTuneRounds`。
在线调参只改该文件并把 `hot_manifest.json` 中 `"step_profile.json"` 版本 +1，App 点「检查在线更新」即生效，且**正在运行的步数引擎实时重载**，不用重启；
`StepVibrator` 按 `StepProfile` 取值，`autoTune=true` 时按 `/sdcard/Download/runpilot_vibe_diag.txt` 的自检结果自动轮换执行器通道、加大占空比、微调节拍。

## 无 root 本机步数仿真（v3.37 主通道）

真机 `SensorManager` 只读，普通 App 无法注入传感器事件；本机可软件驱动、且会被硬件 IMU 真实拾取的执行器有两类：

1. **振动马达**（`StepVibrator`）：满幅 255 波形，按 `StepEngine.stepHz` 派生步频，相邻峰 ≥280ms。
2. **扬声器声学/低频激励**（`StepAcoustic`）：`AudioTrack` 合成步频 AM 调制的低频脉冲（默认 220Hz + 次谐波），纸盆位移推动机身，被加速度计/陀螺仪拾取；与马达频段、安装位置互补。

`channel=auto` 时每 3 秒按乐跑 `z9.a.b` 判据与 180 样本 MAD 统计真实检出步数，不达标自动轮换 `motor → both → acoustic → both(高占空比)`；达标后锁定并微调步频。

**风控闸门（v3.38 `StepRisk`）**：8 步变周期序列（每步 ±5.5% 抖动 + 43s 慢变节律，步距 299~349ms、std 12ms，消除恒定方波特征）、隐含步幅 0.62~1.35m 生理钳制、12/20/30 分钟热降额、步数突变连续超额自动降额、自适应 12 轮上限；`RunService` 每秒同步配速到步频，低速/终点静默，服务销毁必停执行器。

**双诊断闭环**：
- `/sdcard/Download/runpilot_vibe_diag.txt` — 本机物理执行器自检（最近 10 行：`channel / svmMax / mad180 / motion / gyroMax / stepsPerMin / verdict / risk=... / autoTune`）；
- `/sdcard/Download/runpilot_lepao_steps.txt` — 无障碍只读乐跑界面步数（最近 30 行：`steps / delta / risk=...`），开启无障碍服务即生效，直接确认乐跑是否在数步。

有 root + LSPosed/VMOS 时仍可启用 v3.34 的 `dispatchSensorEvent` 总闸 hook 直接替换传感器事件（诊断 `runpilot_sensor_diag.txt`），两条路线互不冲突。

## 构建

需要 Android SDK（build-tools 35.0.0、platform android-35）与 JDK/JBR。
脚本内的 SDK / JDK 路径可用 `ANDROID_SDK_ROOT`、`BUILD_TOOLS_DIR`、`JAVA_HOME` 覆盖。

签名材料不入库。先在 `signing/` 放入自己的 `runpilot-release.jks`，再用二选一方式提供口令：

```bash
# 方式一：环境变量
RUNPILOT_KEY_PASS='你的口令' bash build.sh

# 方式二：本地文件（已 gitignore）
printf 'RUNPILOT_KEY_PASS=你的口令\n' > signing/local.env
bash build.sh
```

产物：`output/RunPilot-v3.33.apk`。详见 `signing/README.md`。

## 首次配置要点

```bash
adb install -r output/RunPilot-v3.33.apk
adb shell settings put secure mock_location_app com.runpilot.app
adb shell settings put secure mock_location_app_pkg com.runpilot.app
adb shell appops set com.runpilot.app android:mock_location allow
adb shell pm grant com.runpilot.app android.permission.ACCESS_FINE_LOCATION
adb shell pm grant com.runpilot.app android.permission.ACCESS_BACKGROUND_LOCATION
```

完整图文步骤见 App 内置「完整教程」页，覆盖各品牌无障碍、模拟位置、电池白名单入口。

## v3.39 · 进程内 smali 注入版乐跑（免 root / 免 Xposed / 免 Frida）

无 root 真机要真正改写乐跑步数，唯一软件路径是修改乐跑自身计步类并重新签名安装：

- 基底：`guiheng123/budaolepao` 4.3.3（versionCode 233）脱壳明文包，已拆签名校验与 KwProtectSDK 反注入。
- `inject/patches/z9_a.smali` 在 `z9/a.onSensorChanged` 的 `TYPE_GYROSCOPE(4)` / `TYPE_ACCELEROMETER(1)` 分支插入
  `StepInject.fillGyro / fillAccel`，直接改写 `SensorEvent.values`，原计步链 `z9.a.h/b/c/d → z9.a$a.b → z9.b.b/n → RunHelper.b(I)` 完整保留。
- `inject/src/com/runpilot/inject/StepInject.java` 读 `runpilot_active.json`（`running/speed/stepSim`）与可选
  `runpilot_step_cfg.json` 热更新波形，写 `/sdcard/Download/runpilot_inject_diag.txt` 自检。
- 复现：`python inject/patch_apk.py`（下载脱壳原包 → baksmali → 打补丁 → smali 汇编 → zipalign → apksigner v1/v2/v3）。
  注意 `classes6.dex` 已有 65529 个 field，StepInject 必须并入原 672B 的 `classes.dex`。
- 安装：先卸载官方乐跑（签名不同），装 `inject/Lepao_4.3.3_injected.apk` 并登录一次，RunPilot 照常点开始即可。

## 版本

v3.39 · 进程内注入版乐跑；RunPilot 本体 v3.38 · versionCode 57 · 2026-12-25

**v3.15 更新（微信定位激活引导）**：
- 激活自检新增「经典 Xposed Installer」检测（`de.robv.android.xposed.installer` 等），VMOS 内置框架不再被误报为「未安装」
- 删除无用的「安装/打开 Shizuku」按钮（Shizuku 只是授权层，不能 hook 微信）和跳 GitHub 的「获取 LSPosed」按钮
- 首页激活页极简化：只显示「现在该做的这一件事」+ 一个大按钮，一键打开本机已装框架；4 步清单、自检详情、诊断信息折叠收纳
- 智能引导按「微信→无障碍→框架→勾选模块→重启微信→回首页」顺序给出当前唯一操作

**v3.17 更新（VMOS 兼容 + UI + 西田微调）**：
- 修复 VMOS 虚拟机里首页/教程/画路线页窗口背景透明穿透（卡片间透出桌面的问题）：给根布局与 WebView 显式设不透明底色
- 首页 UI 重排：状态区精简（去掉冗长的环境提示），按钮统一为「主操作实心绿 + 次要灰」两级配色
- 画路线页内置西田/南田路线新增「对齐操场」微调条（↑↓←→ 平移、放大/缩小、复位），对着卫星图把圈对准内道后保存，解决"西田出圈"
- 微信定位全流程代码复核：配置写入→状态源→Xposed 替换 Location/TencentLocation→回执链路完整；微信打卡仍需 Xposed 框架加载模块（VMOS 自带 Xposed Installer）

**v3.18 更新（修复经典 Xposed 作用域误导）**：
- 修复激活向导第4步"挂模块"在 VMOS 经典 Xposed 下误提示"作用域勾上微信"——经典 Xposed 是全局注入，没有作用域选项。现在按框架类型自动区分：经典 Xposed 提示"无作用域、勾模块后重启虚拟机"；LSPosed/太极 才提示勾作用域+杀微信重开。

## 反馈

闪退或功能异常时，在首页点「导出诊断日志」，把 `runpilot_diag.txt` 通过项目 Issues 附带反馈。

