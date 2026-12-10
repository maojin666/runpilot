@echo off
chcp 65001 >nul
title 同步 RunPilot 到 GitHub
cd /d D:\RunPilot
echo.
echo ============================================
echo   同步 RunPilot 到 GitHub
echo ============================================
echo.
echo 用法：
echo   1. 先在下面这行设置你的 GitHub Token（classic token，勾选 repo 权限）
echo      set GITHUB_TOKEN=你的token
echo   2. 保存后双击本文件运行
echo.
echo 当前 token 状态：
if defined GITHUB_TOKEN (echo   已设置（长度 %~a0）) else (echo   未设置 —— 请编辑本文件第 10 行)
echo.

REM ===== 在这里填入 token（等号后面不要加空格）=====
set GITHUB_TOKEN=

if "%GITHUB_TOKEN%"=="" (
  echo [错误] 请先在本文件第 10 行填入 GITHUB_TOKEN
  echo.
  pause
  exit /b 1
)

python tools/upload_to_github.py --sync --replace --message "v3.21: H5/JSON在线热更新 + 设备兼容性预判 + CHANGELOG"
echo.
pause
