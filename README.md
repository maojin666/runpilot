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
- **基站模拟（v3.24）**：把基站 MCC/MNC/LAC/CID 与落点也改到打卡点附近，与 GPS 指向同一位置，避免微信「GPS 在打卡点、基站却在别处」的多源一致性风控；默认开启，可在打卡弹窗里关闭。参数由坐标确定性派生，不改变运营商网络的真实注册
- 设备指纹伪装（可选，默认关闭）
- **依赖**：必须借助 Xposed 框架（LSPosed / 太极）把本模块挂进微信进程。Shizuku 只是授权工具，不能 hook 微信；免 root 环境可用 VMOS 自带的 Xposed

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
CHANGELOG.md                          完整版本演进与开发过程（v1.0 → v3.25）
```

透明度相关源码：`TransparencyActivity.java`（权限清单与日志页）、`TraceLog.java`（本地运行日志）。

## 在线热更新（v3.21+）

原生注入逻辑（定位/无障碍/Xposed）必须随 APK 走，但页面与数据可在线更新，
改引导文案、地图、内置路线、教学楼坐标**不用重装 APK**：

- App 启动后台静默拉取 `assets/hot_manifest.json`，版本变化才下载对应文件；
- 下载内容存本地私有目录，WebView 与 JSON 读取统一走 `HotAssets`，断网自动回落内置 assets；
- 默认源 GitHub raw，备用 jsDelivr CDN；App 自检卡片可手动「检查在线更新」。

维护方法：改完某个 H5/JSON 后，把 `hot_manifest.json` 里对应版本 +1 并同步仓库即可。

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

产物：`output/RunPilot-v3.25.apk`。详见 `signing/README.md`。

## 首次配置要点

```bash
adb install -r output/RunPilot-v3.25.apk
adb shell settings put secure mock_location_app com.runpilot.app
adb shell settings put secure mock_location_app_pkg com.runpilot.app
adb shell appops set com.runpilot.app android:mock_location allow
adb shell pm grant com.runpilot.app android.permission.ACCESS_FINE_LOCATION
adb shell pm grant com.runpilot.app android.permission.ACCESS_BACKGROUND_LOCATION
```

完整图文步骤见 App 内置「完整教程」页，覆盖各品牌无障碍、模拟位置、电池白名单入口。

## 版本

v3.25 · versionCode 44 · 2026-12-10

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

