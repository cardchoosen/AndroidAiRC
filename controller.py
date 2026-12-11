"""AndroidAiRC CLI and stdio MCP server."""
import argparse
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import zipfile
from urllib.error import HTTPError
from urllib.parse import urlsplit
from urllib.request import HTTPRedirectHandler, Request, build_opener

from adb_tunnel import AdbTunnel

ROOT_ACTIONS = (
    "device_info", "battery", "storage", "network", "list_apps", "list_user_apps", "app_info",
    "launch", "force_stop", "uninstall", "clear_app_data", "home", "back", "recents",
    "wake_screen", "sleep_screen", "volume_up", "volume_down", "media_volume",
    "wifi_status", "wifi_on", "wifi_off", "downloads", "download_info",
)
ROOT_TARGETS = {"app_info", "launch", "force_stop", "uninstall", "clear_app_data", "download_info"}
COORD = {"type": "number", "minimum": 0, "maximum": 1}
OBS = {"type": "string", "description": "Observation ID returned by phone_observe or phone_ui."}
TOOLS = {
    "phone_status": ("Check whether the paired Android is connected and has allowed remote assistance.", {}),
    "phone_observe": ("Get a fresh screenshot and an observation ID.", {}),
    "phone_tap": ("Tap using coordinates normalized from the screenshot's top-left (0,0) to bottom-right (1,1).",
                  {"observation": OBS, "x": COORD, "y": COORD}),
    "phone_swipe": ("Swipe between two normalized points in the observed screenshot.",
                    {"observation": OBS, "x": COORD, "y": COORD, "end_x": COORD, "end_y": COORD}),
    "phone_back": ("Press Android Back.", {"observation": OBS}),
    "phone_text": ("Replace text in the focused editable field, up to 2,000 characters.",
                   {"observation": OBS, "text": {"type": "string", "maxLength": 2000}}),
    "phone_home": ("Return to the Android launcher.", {}),
    "phone_ui": ("Read the current Android accessibility elements and get fresh node references. Password fields are omitted.", {}),
    "phone_tap_node": ("Activate a clickable element returned by phone_ui.",
                       {"observation": OBS, "node": {"type": "integer", "minimum": 0}}),
    "phone_apps": ("List apps with a launcher entry. Supply an optional search string, or an empty string to list all.",
                   {"query": {"type": "string", "maxLength": 100}}),
    "phone_open_app": ("Open a launcher app by the package identifier returned by phone_apps.",
                       {"package": {"type": "string", "maxLength": 250}}),
    "phone_long_press": ("Long-press normalized coordinates from the latest screenshot.",
                         {"observation": OBS, "x": COORD, "y": COORD}),
    "phone_install_apk": ("Install a user-authorized APK from the Mac through the separately enabled ADB tunnel.",
                          {"path": {"type": "string"}}),
    "phone_root_status": ("Check the phone's separate Root access and superuser authorization.", {}),
    "phone_root_action": ("Run a named Root operation. Supply target for package or file operations, and value for media_volume.",
                          {"action": {"type": "string", "enum": list(ROOT_ACTIONS)},
                           "target": {"type": "string", "maxLength": 250},
                           "value": {"type": "integer", "minimum": 0, "maximum": 30}}),
    "phone_root_install_apk": ("Install a user-authorized local APK over the HTTPS relay using phone-side Root, without ADB.",
                               {"path": {"type": "string"}}),
    "phone_disconnect": ("End this interaction. The phone stays available when the owner has enabled standing access.", {}),
}


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


class Client:
    def __init__(self, url, token):
        parts = urlsplit(url)
        if (parts.scheme != "https" or not parts.hostname or parts.username or parts.password
                or parts.query or parts.fragment):
            raise ValueError("Configure an HTTPS relay address without embedded credentials.")
        if len(token) < 32:
            raise ValueError("Configure the relay operator token.")
        self.url = url.rstrip("/")
        self.token = token
        self.opener = build_opener(NoRedirect())

    def request(self, path, data=None):
        request = Request(self.url + path, data=json.dumps(data or {}).encode(), headers={
            "Content-Type": "application/json", "Authorization": "Bearer " + self.token,
        })
        timeout = 230 if path == "/operator/root/install" else 17
        return self.send(request, timeout)

    def upload_apk(self, apk):
        with apk.open("rb") as stream:
            request = Request(self.url + "/operator/root/upload", data=stream, headers={
                "Authorization": "Bearer " + self.token, "Content-Type": "application/vnd.android.package-archive",
                "Content-Length": str(os.fstat(stream.fileno()).st_size),
            })
            return self.send(request, 125)

    def send(self, request, timeout):
        try:
            with self.opener.open(request, timeout=timeout) as response:
                result = json.load(response)
        except HTTPError as error:
            try:
                reason = json.load(error).get("error", "HTTP " + str(error.code))
            except (ValueError, AttributeError):
                reason = "HTTP " + str(error.code)
            raise ValueError(reason) from None
        if result.get("ok") is False:
            reason = result.get("error", "android_action_failed")
            detail = result.get("output")
            if isinstance(detail, str) and detail:
                reason += ": " + detail[:2000]
            raise ValueError(reason)
        return result


def required_arguments(name, properties):
    return {"action"} if name == "phone_root_action" else set(properties)


def definitions():
    return [{"name": name, "description": description, "inputSchema": {
        "type": "object", "properties": props, "required": sorted(required_arguments(name, props)),
        "additionalProperties": False,
    }, "annotations": {"readOnlyHint": name in {"phone_status", "phone_observe", "phone_ui", "phone_apps",
                                               "phone_root_status"}}}
            for name, (description, props) in TOOLS.items()]


def tool_call(client, name, args):
    if not isinstance(name, str) or name not in TOOLS or not isinstance(args, dict):
        raise ValueError("Unknown tool or invalid arguments.")
    props = TOOLS[name][1]
    if not required_arguments(name, props) <= set(args) <= set(props):
        raise ValueError("Unknown tool or invalid arguments.")
    if name == "phone_status":
        result = client.request("/operator/status")
    elif name == "phone_install_apk":
        result = install_apk(client, args["path"])
    elif name == "phone_root_install_apk":
        result = root_install_apk(client, args["path"])
    elif name == "phone_root_action":
        result = root_action(client, args)
    else:
        result = client.request("/operator/action", {**args, "op": name.removeprefix("phone_")})
    image = result.pop("image", None)
    content = [{"type": "text", "text": json.dumps(result)}]
    if image:
        content.append({"type": "image", "data": image, "mimeType": "image/jpeg"})
    return {"content": content}


def checked_apk(source):
    if not isinstance(source, str):
        raise ValueError("Provide the path to the authorized APK.")
    apk = Path(source).expanduser().resolve(strict=True)
    if apk.suffix.lower() != ".apk" or not apk.is_file():
        raise ValueError("Provide an APK file on the Mac.")
    try:
        with zipfile.ZipFile(apk) as archive:
            if "AndroidManifest.xml" not in archive.namelist():
                raise ValueError("The APK is missing its Android manifest.")
    except zipfile.BadZipFile:
        raise ValueError("The file is not a valid APK archive.") from None
    return apk


def root_action(client, args):
    action = args.get("action")
    if action not in ROOT_ACTIONS:
        raise ValueError("Unknown Root action.")
    target = args.get("target")
    value = args.get("value")
    if action in ROOT_TARGETS and (not isinstance(target, str) or not 1 <= len(target) <= 250):
        raise ValueError("Provide a target package or filename.")
    if action == "media_volume" and (type(value) is not int or not 0 <= value <= 30):
        raise ValueError("Provide an integer media volume from 0 to 30.")
    return client.request("/operator/action", {"op": "root_action", **args})


def root_install_apk(client, source):
    apk = checked_apk(source)
    if not 0 < apk.stat().st_size <= 128 * 1024 * 1024:
        raise ValueError("Use an APK up to 128 MiB.")
    root = client.request("/operator/action", {"op": "root_status"})
    if not root.get("available"):
        raise ValueError("Enable Root access on the phone and grant AndroidAiRC in the root manager.")
    artifact = client.upload_apk(apk)
    result = client.request("/operator/root/install", {"artifact": artifact["artifact"]})
    result["apk"] = apk.name
    return result


def install_apk(client, source):
    apk = checked_apk(source)
    adb = shutil.which("adb") or "/opt/homebrew/bin/adb"

    def call(*arguments, timeout=20):
        try:
            return subprocess.run([adb, *arguments], timeout=timeout, capture_output=True, text=True)
        except subprocess.TimeoutExpired:
            raise ValueError("ADB did not finish. Check the phone before retrying.") from None

    with AdbTunnel(client) as tunnel:
        try:
            connected = call("connect", tunnel.address)
            if tunnel.failure:
                raise ValueError(tunnel.failure)
            state = call("-s", tunnel.address, "get-state")
            if state.returncode != 0 or state.stdout.strip() != "device":
                detail = (state.stderr or connected.stderr or connected.stdout).strip()
                raise ValueError(detail or "Android has not authorized this ADB host.")
            installed = call("-s", tunnel.address, "install", "-r", str(apk), timeout=180)
            if installed.returncode or "Success" not in installed.stdout:
                raise ValueError((installed.stderr or installed.stdout).strip() or "APK installation failed.")
            return {"ok": True, "apk": apk.name}
        finally:
            try:
                call("disconnect", tunnel.address, timeout=4)
            except (ValueError, OSError):
                pass


def mcp(client):
    supported = {"2024-11-05", "2025-03-26", "2025-06-18", "2025-11-25"}
    for line in sys.stdin:
        message = {}
        try:
            message = json.loads(line)
            if not isinstance(message, dict):
                message = {}
                raise ValueError("Invalid JSON-RPC request.")
            if "id" not in message:
                continue
            params = message.get("params") or {}
            method = message.get("method")
            if method == "initialize":
                version = params.get("protocolVersion")
                result = {"protocolVersion": version if version in supported else "2025-06-18",
                          "capabilities": {"tools": {}},
                          "serverInfo": {"name": "AndroidAiRC", "version": "0.4.1"}}
            elif method == "ping":
                result = {}
            elif method == "tools/list":
                result = {"tools": definitions()}
            elif method == "tools/call":
                try:
                    result = tool_call(client, params.get("name"), params.get("arguments", {}))
                except (ValueError, OSError) as error:
                    result = {"isError": True, "content": [{"type": "text", "text": str(error)}]}
            else:
                print(json.dumps({"jsonrpc": "2.0", "id": message["id"],
                                  "error": {"code": -32601, "message": "Unknown method"}}), flush=True)
                continue
            print(json.dumps({"jsonrpc": "2.0", "id": message["id"], "result": result}), flush=True)
        except (ValueError, AttributeError, TypeError):
            print(json.dumps({"jsonrpc": "2.0", "id": message.get("id"),
                              "error": {"code": -32600, "message": "Invalid request"}}), flush=True)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("command", choices=["pair", "revoke", "status", "apk", "mcp", "adb-tunnel",
                                           "root-status", "root-action", "root-install"])
    parser.add_argument("--config", type=Path, default=Path.home() / ".config/android-assist/config.json")
    parser.add_argument("--action", choices=ROOT_ACTIONS, help="Named Root action")
    parser.add_argument("--target", help="Target package name or filename")
    parser.add_argument("--value", type=int, help="Numeric argument for the named Root action")
    parser.add_argument("--apk", type=Path, help="Path to the local APK for Root installation")
    parser.add_argument("--port", type=int, default=15555, help="ADB tunnel loopback port")
    args = parser.parse_args()
    try:
        if args.config.stat().st_mode & 0o077:
            raise ValueError("Set the config file permissions to 0600.")
        config = json.loads(args.config.read_text())
        client = Client(config["url"], config["token"])
        if args.command == "mcp":
            mcp(client)
        elif args.command == "adb-tunnel":
            with AdbTunnel(client, args.port) as tunnel:
                print(f"Run adb connect {tunnel.address}", flush=True)
                try:
                    tunnel.stopped.wait()
                except KeyboardInterrupt:
                    return
                if tunnel.failure:
                    raise ValueError(tunnel.failure)
        elif args.command == "root-status":
            print(json.dumps(client.request("/operator/action", {"op": "root_status"})))
        elif args.command == "root-action":
            parameters = {"action": args.action}
            if args.target is not None:
                parameters["target"] = args.target
            if args.value is not None:
                parameters["value"] = args.value
            print(json.dumps(root_action(client, parameters), ensure_ascii=False))
        elif args.command == "root-install":
            if args.apk is None:
                raise ValueError("Provide --apk with a local APK path.")
            print(json.dumps(root_install_apk(client, str(args.apk)), ensure_ascii=False))
        else:
            result = client.request("/operator/" + args.command)
            if args.command == "apk":
                result["url"] = client.url + result["path"]
            print(json.dumps(result, ensure_ascii=False))
    except (ValueError, OSError, KeyError) as error:
        parser.exit(1, f"{error}\n")


if __name__ == "__main__":
    main()
