"""Exercise Hinge's real settings page, public update feed and external browser."""
import os
import re
import subprocess
import time

from transfer.nearby import ACTIVITY, APP, SCREENS, Phone


def check(phone):
    phone.ready()
    phone.wifi()
    state = phone.adb("shell", f"dumpsys package {APP}")
    assert "versionName=3.13.2" in state and "versionCode=255 " in state
    phone.adb("shell", f"pm grant {APP} android.permission.POST_NOTIFICATIONS")
    phone.adb("shell", f"am start -W -n {ACTIVITY} -a android.intent.action.MAIN")
    phone.tap("设置")
    for _ in range(5):
        try:
            phone.find("关于应用", seconds=3)
            break
        except AssertionError:
            phone.adb("shell", "input swipe 440 1590 440 265 260")
    phone.tap("检查更新")
    phone.find(r"3\.13\.2（255）")
    phone.find("下载更新", seconds=45)
    phone.capture("update-available")

    # Test the actual Android launch without downloading or installing another APK.
    browser = phone.adb("shell", "cmd role get-role-holders android.app.role.BROWSER")
    assert re.fullmatch(r"[\w.]+", browser) and browser != APP, browser
    phone.adb("shell", "cmd connectivity airplane-mode enable; svc wifi disable; svc data disable")
    for _ in range(20):
        if "Active default network: none" in phone.adb("shell", "dumpsys connectivity"):
            break
        time.sleep(.5)
    else:
        raise AssertionError("Expected a fully offline browser test")
    phone.tap("下载更新")
    for _ in range(20):
        focus = phone.adb("shell", "dumpsys activity activities | grep -E 'topResumedActivity|mResumedActivity' || true")
        if browser + "/" in focus:
            print("Foreground browser:", browser)
            time.sleep(1)
            phone.capture("browser")
            return
        time.sleep(.75)
    raise AssertionError(f"Expected {browser} after download click, saw {focus}")


if __name__ == "__main__":
    if os.getenv("GITHUB_ACTIONS") != "true" or not os.environ.get("ANDROID_AVD_HOME"):
        raise SystemExit("Use the Android update browser check workflow")
    SCREENS.mkdir(parents=True, exist_ok=True)
    subprocess.run(["adb", "start-server"], check=True)
    assert not subprocess.check_output(["adb", "devices"]).decode().strip().splitlines()[1:]
    phone = Phone(5564)
    try:
        check(phone)
    except Exception:
        if phone.verified:
            phone.capture("last-screen")
        raise
    finally:
        phone.close()
