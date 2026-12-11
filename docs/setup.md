# Set up AndroidAiRC

AndroidAiRC uses one paired Android device, a Python relay, and a controller on the computer that runs your MCP client. Keep the relay behind HTTPS. These commands run from the repository root.

## Build the phone app

Install JDK 17 or newer and Android SDK 36.

```sh
./android/gradlew -p android assembleRelease
python3 -m unittest discover -s tests -v
```

Sign the release APK with your signing key before installing it. Keep that key for future updates.

## Deploy the relay

1. Copy `relay.py`, `adb_stream.py`, and `root_apk.py` to the relay directory. The [systemd example](../deploy/android-assist.service) uses `/opt/android-assist` and stores pairing state in the systemd state directory. Optionally place your signed APK at the path passed to `--apk` for temporary download links.
2. Set a strong random `ANDROID_ASSIST_OPERATOR` token in the service environment. The systemd example reads it from `/etc/android-assist/operator.env`. Restrict access to this file and to the token on the controller.
3. Include the [Nginx example](../deploy/nginx-phone-control.conf) in your HTTPS server block. The relay listens on `127.0.0.1:8886`. Check `/phone-control/healthz` through HTTPS after starting it.

## Pair the phone and configure Codex

1. Create `~/.config/android-assist/config.json` on the controller with `{"url":"https://example.com/phone-control","token":"YOUR_OPERATOR_TOKEN"}`. Set file permissions to `0600`.
2. Run `python3 controller.py pair` for a short-lived pairing code. Install the signed APK, enter your relay URL and pairing code, enable AndroidAiRC under Accessibility, and turn on **允许远程协助**. The phone remembers its pairing across restarts and opens the control page automatically. Keep the screen on and unlocked during UI control.
3. Register the MCP server and link the skill. Open a new Codex session to load them.

```sh
codex mcp add android-airc -- python3 "$PWD/controller.py" mcp
mkdir -p "$HOME/.codex/skills"
ln -s "$PWD/skills/android-airc" "$HOME/.codex/skills/android-airc"
python3 controller.py status
```

To switch phones or relays, select **重新配对** from the control page. A confirmed reset frees the old relay's pairing slot and returns the phone to the pairing page. If the relay is unavailable, the app can clear its local record. Use `python3 controller.py revoke` on the controller before reusing that relay, then generate a new pairing code.

## Optional device administration

Open **高级设置** on the phone for ADB and Root.

- **ADB.** Authorize the controller through Android's developer options. Enter the active debugging connection port in the app and enable **允许 ADB 隧道**. To connect from a terminal, start `python3 controller.py adb-tunnel`, then run `adb connect 127.0.0.1:15555` in another shell. Wireless debugging availability depends on the phone and network.
- **Root.** On an already rooted phone, enable **允许 Root 操作** and grant AndroidAiRC access in the root manager. Run `python3 controller.py root-status` to verify.

Use the [AndroidAiRC skill](../skills/android-airc/SKILL.md) for the agent's operation workflow. The owner can turn off each capability independently on the phone.
