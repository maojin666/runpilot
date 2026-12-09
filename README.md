# 步道智跑（RunPilot）

一个面向安卓真机的轨迹模拟与配速控制 App，纯系统模拟位置接口实现，不需要 root、不需要 Shizuku、不需要一直连电脑。

> 本项目用于 Android 定位机制学习与本地调试。请仅在合法授权、允许测试的环境中使用。

## 功能

- 在地图上画路线，或载入西田/南田内道预设
- 设定目标距离、速度/配速，支持恒定 / 轻微变速 / 真实变速 / 间歇跑
- 起点预热、蛇形抖动、卫星与 Cn0 参数增强，轨迹更接近真实跑步
- 按实际注入里程闭环校准配速，App 同时显示 `m/s` 与 `X'YY"/km`
- 无障碍自动助手：开一次无障碍后自动推进权限与拉起乐跑
- 全机型引导：小米/红米、华为、荣耀、OPPO/一加/realme、vivo/iQOO、三星、魅族、中兴/努比亚、联想/摩托、Pixel/原生；带通用搜索法兜底
- 微信秒应定位页：选择教学楼 → 启动 / 停止
- 崩溃落盘 + 安全模式 + 首页一键导出诊断日志

## 实测范围

- **真机已实测可跑通步道乐跑**
- **VMOS / 云手机 / 模拟器未实测，不保证可用**

## 目录结构

```text
app/src/main/java/com/runpilot/app/   源码
app/src/main/assets/                  引导页、地图页、教程、内置路线、教学楼预设
xposed-api/                           Xposed 编译期桩（不进 dex）
build.sh                              不依赖 Gradle 的打包脚本
signing/                              本地签名材料（不入库）
output/                               构建产物（不入库）
远程代操作/                             ADB 一键脚本（二进制工具不入库）
tools/upload_to_github.py              可选：通过 GitHub REST API 上传仓库
一键上传到GitHub.bat                    Windows 下一键建仓并上传（会提示输入 PAT）
*.md                                  使用与适配文档
```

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

产物：`output/RunPilot-v3.11.apk`。详见 `signing/README.md`。

## 首次配置要点

```bash
adb install -r output/RunPilot-v3.11.apk
adb shell settings put secure mock_location_app com.runpilot.app
adb shell settings put secure mock_location_app_pkg com.runpilot.app
adb shell appops set com.runpilot.app android:mock_location allow
adb shell pm grant com.runpilot.app android.permission.ACCESS_FINE_LOCATION
adb shell pm grant com.runpilot.app android.permission.ACCESS_BACKGROUND_LOCATION
```

完整步骤见 `真机成功教程_不用Shizuku.md` 与 `全品牌系统适配与无障碍设置手册.md`。

## 版本

v3.11 · versionCode 30 · 2026-12-09

## 反馈

闪退或功能异常时，在首页点「导出诊断日志」，把 `runpilot_diag.txt` 发到 **QQ ***REDACTED*****。

