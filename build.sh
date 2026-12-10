#!/usr/bin/env bash
# RunPilot 快速打包脚本（不依赖 Gradle，直接 aapt2 → javac → d8 → apksigner）
# 在 Android Studio 的 Terminal 里或 Git Bash 里执行： bash build.sh
set -euo pipefail

# 本地路径可用环境变量覆盖；开源仓库内不保存任何签名口令
PROJ="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# JDK/JBR 路径（v3.21）：原 /d/AndroidStudio/jbr 已被删除，改指向实际位置。
# 可用环境变量 JAVA_HOME 覆盖；两个默认路径都存在时优先 AS 自带 JBR。
if [ -z "${JAVA_HOME:-}" ]; then
  if [ -x "/e/AndroidStudio/android-studio/jbr/bin/javac" ]; then
    export JAVA_HOME="/e/AndroidStudio/android-studio/jbr"
  elif [ -x "/e/JDK/jdk-17.0.2/bin/javac" ]; then
    export JAVA_HOME="/e/JDK/jdk-17.0.2"
  else
    export JAVA_HOME="/d/AndroidStudio/jbr"
  fi
fi
export PATH="$JAVA_HOME/bin:$PATH"

BUILD="$PROJ/build"
OUT_APK="$PROJ/output/RunPilot-v3.22.apk"
KEYSTORE="${RUNPILOT_KEYSTORE:-$PROJ/signing/runpilot-release.jks}"
KS_ALIAS="${RUNPILOT_KEY_ALIAS:-runpilot}"
KS_PASS="${RUNPILOT_KEY_PASS:-}"

# 口令优先级：环境变量 > signing/local.env（该文件不入库）
if [ -z "$KS_PASS" ] && [ -f "$PROJ/signing/local.env" ]; then
  KS_PASS="$(sed -n 's/^[[:space:]]*RUNPILOT_KEY_PASS[[:space:]]*=[[:space:]]*//p' "$PROJ/signing/local.env" | head -n 1)"
fi
if [ -z "$KS_PASS" ]; then
  echo "缺少签名口令：请设置 RUNPILOT_KEY_PASS，或在 signing/local.env 中写入 RUNPILOT_KEY_PASS=你的口令（该文件不入库）" >&2
  exit 1
fi

SDK_ROOT="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-/d/Android/Sdk}}"
BUILD_TOOLS_DIR="${BUILD_TOOLS_DIR:-$SDK_ROOT/build-tools/35.0.0}"
AAPT2="${AAPT2:-$BUILD_TOOLS_DIR/aapt2.exe}"
AAPT="${AAPT:-$BUILD_TOOLS_DIR/aapt.exe}"
ZIPALIGN="${ZIPALIGN:-$BUILD_TOOLS_DIR/zipalign.exe}"
D8="${D8:-$BUILD_TOOLS_DIR/d8.bat}"
APKSIGNER="${APKSIGNER:-$BUILD_TOOLS_DIR/apksigner.bat}"
JAVAC="${JAVAC:-$JAVA_HOME/bin/javac.exe}"
KEYTOOL="${KEYTOOL:-$JAVA_HOME/bin/keytool.exe}"
ANDROID_JAR="${ANDROID_JAR:-$SDK_ROOT/platforms/android-35/android.jar}"

mkdir -p "$BUILD/gen" "$BUILD/classes" "$BUILD/dex" "$(dirname "$OUT_APK")"

echo "[1/7] 编译资源..."
"$AAPT2" compile --dir "$PROJ/app/src/main/res" -o "$BUILD/res.zip"
"$AAPT2" link \
  -o "$BUILD/base.apk" \
  -I "$ANDROID_JAR" \
  --manifest "$PROJ/app/src/main/AndroidManifest.xml" \
  --java "$BUILD/gen" \
  -R "$BUILD/res.zip" \
  --min-sdk-version 24 \
  --target-sdk-version 35 \
  --version-code 41 \
  --version-name 3.22 \
  --auto-add-overlay

echo "[2/7] 生成源文件列表（业务代码 + Xposed 编译期桩）..."
python - "$PROJ" "$BUILD" <<'PY'
import os, sys
proj, build = sys.argv[1], sys.argv[2]
java_files = []
for root, dirs, files in os.walk(os.path.join(proj, 'app', 'src', 'main', 'java')):
    for name in files:
        if name.endswith('.java'):
            java_files.append(os.path.join(root, name))
for root, dirs, files in os.walk(os.path.join(proj, 'xposed-api')):
    for name in files:
        if name.endswith('.java'):
            java_files.append(os.path.join(root, name))
java_files.append(os.path.join(build, 'gen', 'com', 'runpilot', 'app', 'R.java'))
with open(os.path.join(build, 'sources.txt'), 'w', encoding='utf-8') as f:
    f.write('\n'.join(java_files) + '\n')
print('java sources:', len(java_files))
PY

echo "[3/7] 编译 Java..."
"$JAVAC" -encoding UTF-8 -source 8 -target 8 \
  -bootclasspath "$ANDROID_JAR" \
  -cp "$ANDROID_JAR" \
  -d "$BUILD/classes" \
  @"$BUILD/sources.txt"

echo "[4/7] 生成 DEX（桩类移出，运行时由容器提供）..."
python - "$BUILD" <<'PY'
import os, sys, shutil
build = sys.argv[1]
classes_root = os.path.join(build, 'classes')
stub_root = os.path.join(build, 'stub-classes')
src_stub = os.path.join(classes_root, 'de', 'robv')
moved = 0
if os.path.isdir(src_stub):
    for r, ds, fs in os.walk(src_stub):
        for name in fs:
            if not name.endswith('.class'):
                continue
            full = os.path.join(r, name)
            rel = os.path.relpath(full, classes_root)
            dst = os.path.join(stub_root, rel)
            parent = os.path.dirname(dst)
            if not os.path.isdir(parent):
                os.makedirs(parent)
            shutil.move(full, dst)
            moved += 1
    for r, ds, fs in os.walk(os.path.join(classes_root, 'de'), topdown=False):
        try: os.rmdir(r)
        except OSError: pass
classes = []
for root, dirs, files in os.walk(classes_root):
    for name in files:
        if name.endswith('.class'):
            classes.append(os.path.join(root, name))
with open(os.path.join(build, 'classes.list'), 'w', encoding='utf-8') as f:
    f.write('\n'.join(classes) + '\n')
print('stub classes moved out:', moved)
print('class files (dex):', len(classes))
PY
"$D8" --lib "$ANDROID_JAR" --min-api 24 --output "$BUILD/dex" @"$BUILD/classes.list"

echo "[5/7] 打包 classes.dex + assets + xposed 作用域..."
python - "$BUILD" "$PROJ" <<'PY'
import os, shutil, sys, zipfile
build, proj = sys.argv[1], sys.argv[2]
unsigned = os.path.join(build, 'unsigned.apk')
shutil.copyfile(os.path.join(build, 'base.apk'), unsigned)
dex = os.path.join(build, 'dex', 'classes.dex')
if not os.path.exists(dex):
    raise SystemExit('classes.dex not found')
assets = os.path.join(proj, 'app', 'src', 'main', 'assets')
with zipfile.ZipFile(unsigned, 'a', zipfile.ZIP_DEFLATED) as z:
    z.write(dex, 'classes.dex')
    if os.path.isdir(assets):
        for root, dirs, files in os.walk(assets):
            for name in files:
                full = os.path.join(root, name)
                arc = 'assets/' + os.path.relpath(full, assets).replace(os.sep, '/')
                z.write(full, arc)
    res = os.path.join(proj, 'app', 'src', 'main', 'resources')
    if os.path.isdir(res):
        for root, dirs, files in os.walk(res):
            for name in files:
                full = os.path.join(root, name)
                arc = os.path.relpath(full, res).replace(os.sep, '/')
                z.write(full, arc)
                print('meta:', arc)
print('classes.dex added')
PY

echo "[6/7] 对齐与正式签名..."
"$ZIPALIGN" -f 4 "$BUILD/unsigned.apk" "$BUILD/aligned.apk"
"$APKSIGNER" sign \
  --ks "$KEYSTORE" \
  --ks-key-alias "$KS_ALIAS" \
  --ks-pass "pass:$KS_PASS" \
  --key-pass "pass:$KS_PASS" \
  --v1-signing-enabled true \
  --v2-signing-enabled true \
  --v3-signing-enabled true \
  --out "$OUT_APK" \
  "$BUILD/aligned.apk"

echo "[7/7] 验证..."
"$APKSIGNER" verify --verbose --print-certs "$OUT_APK"
"$AAPT" dump badging "$OUT_APK" | head -30
echo "APK 输出：$OUT_APK"
