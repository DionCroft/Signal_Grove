"""Check exported Android manifests from 'apkanalyzer manifest print' before a test-only install."""
import argparse
from pathlib import Path
import xml.etree.ElementTree as ET

from android_usb import APP, RUNNER, TEST

A = "{http://schemas.android.com/apk/res/android}"


def check(root, *, companion=False):
    package = TEST if companion else APP
    if root.tag != "manifest" or root.get("package") != package or A + "sharedUserId" in root.attrib:
        raise ValueError("Unexpected lab package or shared UID")
    app, = root.findall("application")
    if (app.get(A + "testOnly") != "true" or app.get(A + "debuggable") != "true"
            or app.get(A + "allowBackup") != "false" or A + "name" in app.attrib):
        raise ValueError("Expected a debug-only lab with no backup or startup application")
    permissions = {p.get(A + "name") for p in root if p.tag.startswith("uses-permission")}
    expected = set() if companion else {"android.permission.INTERNET", "android.permission.ACCESS_NETWORK_STATE",
                                        APP + ".DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION"}
    if permissions != expected or any(root.findall(".//" + tag) for tag in
                                      ("service", "receiver", "activity-alias", "intent-filter")):
        raise ValueError("Unexpected permission, component or intent handler")
    if companion:
        runner, = root.findall("instrumentation")
        if (runner.get(A + "targetPackage") != APP or runner.get(A + "name") != RUNNER
                or app.findall("activity") or app.findall("provider")):
            raise ValueError("Test companion must contain only the isolated runner")
        return
    activity, = app.findall("activity")
    provider, = app.findall("provider")
    if (root.findall("instrumentation") or activity.get(A + "name") != "androidx.activity.ComponentActivity"
            or activity.get(A + "exported") != "true" or activity.get(A + "permission") != "android.permission.DUMP"
            or activity.get(A + "excludeFromRecents") != "true" or not app.get(A + "networkSecurityConfig")):
        raise ValueError("Expected only the shell-restricted lab window")
    if (provider.get(A + "name") != "androidx.startup.InitializationProvider"
            or provider.get(A + "authorities") != APP + ".androidx-startup"
            or provider.get(A + "exported") != "false"
            or {p.get(A + "name") for p in provider.findall("meta-data")} != {
                "androidx.emoji2.text.EmojiCompatInitializer", "androidx.lifecycle.ProcessLifecycleInitializer",
                "okhttp3.internal.platform.PlatformInitializer"}):
        raise ValueError("Unexpected startup provider or initializer")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("app_manifest", type=Path)
    parser.add_argument("test_manifest", type=Path)
    args = parser.parse_args()
    check(ET.parse(args.app_manifest).getroot())
    check(ET.parse(args.test_manifest).getroot(), companion=True)
    print("Lab manifest checks passed. Verify both APK signatures separately.")
