# AndroidAiRC

[English](README.en.md) · **简体中文**

AndroidAiRC 是面向 AI Agent 的自托管安卓远控工具。Codex 或其他 MCP 客户端通过你自己的 HTTPS 中继操作一台已配对的手机，支持 Android 11 及以上版本。

| 模式 | 能力 | 前置条件 |
| --- | --- | --- |
| 普通远控 | 查找和打开应用、截图、读取界面控件、点击、滑动、输入和导航 | 首次配对，在手机上启用无障碍服务 |
| ADB | 执行标准 ADB 命令和安装 APK | 在 Android 上授权调试，并开启应用内的 ADB 隧道 |
| Root | 安装 APK、管理应用、执行预定义的设备命令 | 手机已 root，且由机主单独授权 |

## 快速开始

1. **部署中继。** 在服务器上运行 Python 中继，使其仅监听回环地址，再通过 HTTPS 反向代理访问。可参考 [systemd 和 Nginx 配置](deploy/)。将 Python 模块与 `relay.py` 放在一起，并为服务环境变量 `ANDROID_ASSIST_OPERATOR` 设置强随机令牌。
2. **配置控制端。** 创建 `~/.config/android-assist/config.json`，写入 `{"url":"https://example.com/phone-control","token":"YOUR_OPERATOR_TOKEN"}`，并将文件权限设为 `0600`。
3. **配对手机。** 安装签名后的 APK，在控制端运行 `python3 controller.py pair`。在 AndroidAiRC 里输入中继地址和临时配对码，启用无障碍服务，再打开「允许远程协助」。
4. **接入 Codex。** 注册 MCP 并安装 [AndroidAiRC Skill](skills/android-airc/SKILL.md)，然后开启新的 Codex 会话。

```sh
codex mcp add android-airc -- python3 "$PWD/controller.py" mcp
mkdir -p "$HOME/.codex/skills"
ln -s "$PWD/skills/android-airc" "$HOME/.codex/skills/android-airc"
python3 controller.py status
```

普通远控需要手机亮屏解锁。「允许远程协助」开启后，控制端可以随时连接，机主可在手机上关闭。使用 ADB 时，先在 Android 开发者选项中授权电脑，再在 AndroidAiRC 中开启「允许 ADB 隧道」并填入当前的调试连接端口。使用 Root 时，在 AndroidAiRC 中开启「允许 Root 操作」，并在手机的 Root 管理器中授权。ADB 和 Root 各有独立开关。

## 构建与测试

安装 JDK 17 或以上版本及 Android SDK 36。构建后使用自己的签名密钥给发布 APK 签名。

```sh
./android/gradlew -p android assembleRelease
python3 -m unittest discover -s tests -v
```

采用 [Apache 2.0 许可证](LICENSE)。
