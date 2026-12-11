# AndroidAiRC

**English** · [简体中文](README.zh-CN.md)

AndroidAiRC is a self-hosted remote control toolkit for AI agents. It connects Codex or another MCP client to one paired Android device through your HTTPS relay. It supports Android 11 and later.

| Mode | Capabilities | Requires |
| --- | --- | --- |
| Standard | Find and open apps, inspect screen or accessibility elements, tap, swipe, type, and navigate | One-time pairing and Android accessibility permission |
| ADB | Standard ADB commands and APK installation | Android debugging authorization and the app's ADB tunnel switch |
| Root | APK installation, package management, and named device commands | An already rooted phone and separate owner approval |

## Quick start

1. **Server:** Run the Python relay on loopback behind HTTPS. [Systemd and Nginx examples](deploy/) are included. Install the Python modules alongside `relay.py`, and set a strong random `ANDROID_ASSIST_OPERATOR` token in the service environment.
2. **Controller:** Create `~/.config/android-assist/config.json` with `{"url":"https://example.com/phone-control","token":"YOUR_OPERATOR_TOKEN"}` and set the file permissions to `0600`.
3. **Phone:** Install your signed APK. Run `python3 controller.py pair` on the controller, enter its short-lived pairing code and relay URL in AndroidAiRC, enable the accessibility service, and turn on **允许远程协助**.
4. **Codex:** Register MCP and install the [AndroidAiRC skill](skills/android-airc/SKILL.md). Restart the Codex session to discover them.

```sh
codex mcp add android-airc -- python3 "$PWD/controller.py" mcp
mkdir -p "$HOME/.codex/skills"
ln -s "$PWD/skills/android-airc" "$HOME/.codex/skills/android-airc"
python3 controller.py status
```

Standard control works when the phone is unlocked and its screen is on. Standing access stays enabled until the owner turns it off. For ADB, first authorize your computer in Android's developer options, enable the tunnel in AndroidAiRC, and enter the current debugging connection port. For Root, grant AndroidAiRC access in the phone's root manager and turn on **允许 Root 操作**. Both modes use separate phone-side controls.

## Build and test

Install JDK 17+ and Android SDK 36. Build and sign the release APK with your own signing key.

```sh
./android/gradlew -p android assembleRelease
python3 -m unittest discover -s tests -v
```

Licensed under [Apache 2.0](LICENSE).
