#!/usr/bin/env python3
"""把 com.runpilot.inject.StepInject 静态注入步道乐跑 4.3.3 脱壳版 APK。

流程：
  1. baksmali 解 classes.dex（空壳，含 2 个类）与 classes6.dex（含 z9/a）；
  2. 在 z9/a.onSensorChanged 的 TYPE_GYROSCOPE / TYPE_ACCELEROMETER 分支
     插入 StepInject.fillGyro / fillAccel 调用；
  3. StepInject.smali 并入 classes.dex（避开 classes6.dex 65529 字段上限）；
  4. smali 汇编两个 dex，替换进原 APK，去除旧签名；
  5. zipalign + apksigner v1/v2/v3 重签名。

全程免 root / 免 Xposed / 免 Frida，注入代码运行在乐跑进程内。
"""
import os, shutil, subprocess, sys, zipfile

HERE = os.path.dirname(os.path.abspath(__file__))
WORK = os.path.join(HERE, 'work')
TOOLS = os.path.join(HERE, 'tools')
SRC_APK = os.path.join(WORK, 'Lepao_4.3.3_repacked.apk')
OUT_APK = os.path.join(WORK, 'Lepao_4.3.3_injected_signed.apk')
UNSIGNED = os.path.join(WORK, 'Lepao_4.3.3_injected.apk')
ALIGNED = os.path.join(WORK, 'Lepao_4.3.3_aligned.apk')
ANDROID_JAR = 'D:/Android/Sdk/platforms/android-35/android.jar'
BUILD_TOOLS = 'D:/Android/Sdk/build-tools/35.0.0'
JBR = 'E:/AndroidStudio/android-studio/jbr'
KEYSTORE = os.path.join(os.path.dirname(HERE), 'signing', 'runpilot-release.jks')
LOCAL_ENV = os.path.join(os.path.dirname(HERE), 'signing', 'local.env')
CP = os.path.join(TOOLS, 'maven', '*')
KEY_PASS = None

OLD_ACC = '    if-ne v2, v8, :cond_114\n\n    invoke-virtual/range {p0 .. p1}, Lz9/a;->h(Landroid/hardware/SensorEvent;)V'
NEW_ACC = ('    if-ne v2, v8, :cond_114\n\n'
           '    # v3.39: in-process accel waveform injection\n'
           '    invoke-static {v1}, Lcom/runpilot/inject/StepInject;->fillAccel(Landroid/hardware/SensorEvent;)V\n\n'
           '    invoke-virtual/range {p0 .. p1}, Lz9/a;->h(Landroid/hardware/SensorEvent;)V')
OLD_GYRO = '    if-ne v2, v4, :cond_51\n\n    iget-object v2, v0, Lz9/a;->a:Lr9/r;'
NEW_GYRO = ('    if-ne v2, v4, :cond_51\n\n'
            '    # v3.39: in-process gyro waveform injection\n'
            '    invoke-static {v1}, Lcom/runpilot/inject/StepInject;->fillGyro(Landroid/hardware/SensorEvent;)V\n\n'
            '    iget-object v2, v0, Lz9/a;->a:Lr9/r;')

def run(cmd, **kw):
    safe = [c.replace('pass:' + KEY_PASS, 'pass:***') if isinstance(c, str) and KEY_PASS else c for c in cmd]
    print('+', ' '.join(safe), flush=True)
    subprocess.run(cmd, check=True, **kw)

def java(main, *args):
    run(['java', '-cp', CP, main] + list(args), cwd=WORK)

def main():
    if not os.path.isfile(SRC_APK):
        import urllib.request
        url = ('https://github.com/guiheng123/budaolepao/releases/download/4.3.3/'
               'Lepao_4.3.3_repacked_debugSigned.apk')
        print('[+] 下载脱壳版原包 ...', flush=True)
        os.makedirs(WORK, exist_ok=True)
        urllib.request.urlretrieve(url, SRC_APK)
    for p in (KEYSTORE, LOCAL_ENV):
        if not os.path.isfile(p):
            raise SystemExit('缺少文件: ' + p)
    pass_ = ''
    for line in open(LOCAL_ENV, encoding='utf-8'):
        if line.strip().startswith('RUNPILOT_KEY_PASS='):
            pass_ = line.strip().split('=', 1)[1].strip()
            break
    if not pass_:
        raise SystemExit('缺少 RUNPILOT_KEY_PASS')
    global KEY_PASS
    KEY_PASS = pass_

    # 提取原始 dex
    with zipfile.ZipFile(SRC_APK) as z:
        for name in ('classes.dex', 'classes6.dex'):
            with open(os.path.join(WORK, name), 'wb') as f:
                f.write(z.read(name))

    # 补丁 z9/a.smali
    z9 = os.path.join(WORK, 'smali6', 'z9', 'a.smali')
    if not os.path.isfile(z9):
        java('org.jf.baksmali.Main', 'd', '-o', 'smali6', 'classes6.dex')
    text = open(z9, encoding='utf-8').read()
    if 'StepInject' in text:
        print('[i] z9/a.smali 已打补丁')
    else:
        assert OLD_GYRO in text and OLD_ACC in text, '原始指令未匹配，版本可能变化'
        text = text.replace(OLD_GYRO, NEW_GYRO, 1).replace(OLD_ACC, NEW_ACC, 1)
        open(z9 + '.orig', 'w', encoding='utf-8').write(
            open(z9, encoding='utf-8').read())
        open(z9, 'w', encoding='utf-8').write(text)
        print('[+] z9/a.smali 已插入 fillGyro / fillAccel')

    # 汇编 classes6.dex（不新增任何字段，避免 65535 上限）
    c6 = os.path.join(WORK, 'classes6_patched.dex')
    if not os.path.isfile(c6) or os.path.getmtime(c6) < os.path.getmtime(z9):
        java('org.jf.smali.Main', 'a', '-o', 'classes6_patched.dex', 'smali6')

    # 把 StepInject 并入 classes.dex
    inject_smali = os.path.join(HERE, 'smali_inject', 'com', 'runpilot', 'inject', 'StepInject.smali')
    s0 = os.path.join(WORK, 'smali0')
    if not os.path.isdir(s0):
        java('org.jf.baksmali.Main', 'd', '-o', 'smali0', 'classes.dex')
    dst = os.path.join(s0, 'com', 'runpilot', 'inject', 'StepInject.smali')
    os.makedirs(os.path.dirname(dst), exist_ok=True)
    shutil.copyfile(inject_smali, dst)
    java('org.jf.smali.Main', 'a', '-o', 'classes0_patched.dex', 'smali0')

    # 合成 APK：只替换 classes.dex / classes6.dex，删除旧签名
    with zipfile.ZipFile(SRC_APK) as zin, zipfile.ZipFile(UNSIGNED, 'w') as zout:
        for info in zin.infolist():
            n = info.filename
            if n.upper().startswith('META-INF/') and n.upper().endswith(('.SF', '.RSA', '.DSA')):
                continue
            data = zin.read(n)
            if n == 'classes.dex':
                data = open(os.path.join(WORK, 'classes0_patched.dex'), 'rb').read()
            elif n == 'classes6.dex':
                data = open(c6, 'rb').read()
            zi = zipfile.ZipInfo(n, date_time=info.date_time)
            zi.compress_type = info.compress_type
            zi.external_attr = info.external_attr
            zout.writestr(zi, data)
    print('[+] 合成未签名 APK:', os.path.getsize(UNSIGNED))

    env = dict(os.environ, JAVA_HOME=JBR)
    run([os.path.join(BUILD_TOOLS, 'zipalign.exe'), '-f', '4', UNSIGNED, ALIGNED])
    run([os.path.join(BUILD_TOOLS, 'apksigner.bat'), 'sign',
         '--ks', KEYSTORE, '--ks-key-alias', 'runpilot',
         '--ks-pass', 'pass:' + pass_, '--key-pass', 'pass:' + pass_,
         '--v1-signing-enabled', 'true', '--v2-signing-enabled', 'true',
         '--v3-signing-enabled', 'true', '--out', OUT_APK, ALIGNED], env=env)
    out = subprocess.run([os.path.join(BUILD_TOOLS, 'apksigner.bat'),
                          'verify', '--print-certs', OUT_APK],
                         capture_output=True, text=True, env=env)
    for line in (out.stdout + out.stderr).splitlines():
        if 'SHA-256 digest' in line:
            print('[+]', line.strip())
    print('[+] 成品:', OUT_APK, os.path.getsize(OUT_APK))

if __name__ == '__main__':
    main()
