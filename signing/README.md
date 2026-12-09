# 签名材料（本地）

本目录只存放本地签名材料，以下文件都已加入 `.gitignore`，不会入库：

- `runpilot-release.jks`：发布 keystore
- `local.env`：仅一行 `RUNPILOT_KEY_PASS=你的口令`

构建脚本按以下优先级取签名口令：

1. 环境变量 `RUNPILOT_KEY_PASS`
2. `signing/local.env` 中的 `RUNPILOT_KEY_PASS=`

如需从零生成自己的签名：

```bash
keytool -genkeypair -v -keystore signing/runpilot-release.jks \
  -alias runpilot -keyalg RSA -keysize 2048 -validity 10000
```

并把别名 / keystore 路径通过 `RUNPILOT_KEY_ALIAS` / `RUNPILOT_KEYSTORE` 传给 `build.sh`。
