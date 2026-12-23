# Tailscale Phone Bridge

从 macOS 通过 **Tailscale** 远程控制 Android 手机界面，并**只读同步手机相册原图**（支持同热点 / 局域网自动直连高速传输与双重去重）。

## 核心能力

1. **屏幕远控（Port `5900` · droidVNC-NG）**
   - 手机端由 `TailBridge 助手` 仅在匹配 Tailscale VPN（`tun*` / `100.64.0.0/10`）时通过 Intent 启动 `droidVNC-NG`，支持开机解锁自动恢复。
   - Mac 端 `mac/phonectl` 支持查看状态、截图、点击、滑动、返回 / 主页 / 多任务、卡屏检测与远程重启远控（`restart-vnc`）。
2. **相册原图只读同步（Port `5901` Tailscale + `5902` 热点/局域网加速）**
   - **严格只读**：手机端 `PhotoServer` 仅提供 `GET` 列表、SHA-256 哈希与原图字节流，无任何删除或写入接口，绝不改动手机原文件。
   - **自动直连加速**：Mac 端先通过 Tailscale `5901` 认证并获取手机私网地址；若同处热点或局域网且 `5902` 可达，自动切换直连高速传输，异地时无缝回退 Tailscale。
   - **双重去重**：本地扫描目标目录建立 `SHA-256` 与 `(文件名, 精确字节数)` 索引，手机端预计算 SHA-256 跳过重复项，按 EXIF 拍摄日期自动归档。

## 目录结构

```text
├── config.example.json       # Mac 端配置模板（复制到 ~/.config/tailscale-phone-bridge/config.json）
├── mac/
│   ├── phonectl              # Mac CLI 主程序
│   ├── requirements.txt      # Python 依赖（vncdotool, Pillow）
│   └── adb-pair.command      # 可选：无线 ADB 配对脚本
├── android/
│   ├── AndroidManifest.xml   # Android 助手清单（API 31–35）
│   ├── src/
│   │   ├── Panel.java        # 界面、Tailscale VPN 检测与 droidVNC-NG 启动/重启
│   │   └── PhotoServer.java  # 严格只读媒体同步 HTTP 服务（5901/5902）
│   ├── build.sh              # 构建与签名脚本（读取 gitignored 的 android/local.env）
│   └── local.env.example     # 构建路径模板
├── scripts/
│   └── check-privacy.sh      # 提交前隐私与密钥扫描脚本
├── SECURITY.md               # 安全模型与隐私维护规范
└── LICENSE                   # MIT
```

## 快速开始

### 1. 构建并安装 Android 助手

```bash
cp android/local.env.example android/local.env
# 编辑 android/local.env，填入本机 JDK、Android SDK 和私钥路径（均在仓库外保存）
bash android/build.sh
```

在手机上安装生成的 APK 后：
1. 确保手机与 Mac 均已开启 Tailscale。
2. 打开「TailBridge 助手」→ 点击 **授予相册读取权限** → 点击 **启动照片同步服务**。
3. 如需屏幕远控，在 `droidVNC-NG` 中启用无障碍与 Intent API，将 48 位密钥保存到助手（勿开启 `droidVNC-NG` 自带开机自启）。

### 2. 配置 Mac 端 CLI

```bash
python3 -m venv ~/.local/share/tailscale-phone-bridge/venv
~/.local/share/tailscale-phone-bridge/venv/bin/pip install -r mac/requirements.txt

mkdir -p ~/.config/tailscale-phone-bridge
cp config.example.json ~/.config/tailscale-phone-bridge/config.json
chmod 600 ~/.config/tailscale-phone-bridge/config.json
# 编辑 config.json，填入你手机的 Tailscale IP、主机名和钥匙串项名称
```

保存手机界面显示的同步码到 macOS 钥匙串：

```bash
~/.local/share/tailscale-phone-bridge/venv/bin/python mac/phonectl photos auth XXXXX-XXXXX
```

### 3. 常用命令

```bash
# 照片同步
phonectl photos status
phonectl photos list --since 2026-12-16
phonectl photos sync --since 2026-12-16 --dest "/path/to/photos" --buckets "Camera,WeiXin"

# 屏幕远控
phonectl status
phonectl screen /tmp/phone.png
phonectl tap 300 650
phonectl swipe 300 980 300 300
phonectl restart-vnc
```

## 维护与提交前检查

仓库已内置隐私防泄漏检查脚本，建议每次提交前（或作为 `.git/hooks/pre-commit`）运行：

```bash
bash scripts/check-privacy.sh
```
