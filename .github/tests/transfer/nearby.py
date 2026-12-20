"""Drive only the two disposable AVDs made by the transfer-check job."""
import hashlib
import ipaddress
import os
from pathlib import Path
import re
import shlex
import subprocess as sp
import time
import xml.etree.ElementTree as ET


APP = "com.hinge.office"
ACTIVITY = f"{APP}/.MainActivity"
SCREENS = Path("build/transfer-screens")
APK = "app/build/outputs/apk/debug/app-debug.apk"


def digest(sample):
    return hashlib.sha256(sample.encode()).hexdigest()


class Phone:
    def __init__(self, port):
        self.serial = f"emulator-{port}"
        self.name = f"HingeTest{port}"
        sp.run(["avdmanager", "create", "avd", "-n", self.name, "-k", os.environ["IMAGE"]],
               input=b"no\n", check=True)
        self.process = sp.Popen([
            "emulator", "-avd", self.name, "-port", str(port), "-no-snapshot", "-no-audio",
            "-no-window", "-no-boot-anim", "-no-metrics", "-gpu", "swiftshader", "-accel", "on",
            "-cores", "2", "-memory", "2048", "-skin", "900x2000",
            "-camera-front", "none", "-camera-back", "none",
        ], stdout=sp.DEVNULL)
        self.verified = False
        self.samples = set()

    def adb(self, *args, timeout=20):
        return sp.check_output(["adb", "-s", self.serial, *args], timeout=timeout).decode().strip()

    def ready(self):
        self.adb("wait-for-device", timeout=150)
        until = time.monotonic() + 150
        while self.adb("shell", "getprop sys.boot_completed") != "1":
            if time.monotonic() > until or self.process.poll() is not None:
                raise RuntimeError(f"{self.serial} did not boot")
            time.sleep(2)
        assert self.adb("emu", "avd", "name").splitlines()[0] == self.name
        assert self.adb("shell", "getprop ro.kernel.qemu") == "1"
        self.verified = True
        assert not self.files(), "Expected a clean test AVD before any transfer"
        self.adb("shell", "wm size 900x2000; wm density 360; input keyevent KEYCODE_WAKEUP; wm dismiss-keyguard")
        self.adb("shell", "cmd wifi connect-network AndroidWifi open")
        result = self.adb("install", "--no-streaming", APK, timeout=90)
        assert "Success" in result, result

    def wifi(self):
        """Boot completion and the connect command can both precede the DHCP lease."""
        until = time.monotonic() + 45
        retry = time.monotonic() + 15
        while time.monotonic() < until:
            state = self.adb("shell", "ip -4 addr show wlan0 2>/dev/null || true")
            match = re.search(r"\binet ([\d.]+/\d+)\b", state)
            if match:
                address = ipaddress.IPv4Interface(match[1])
                print(self.name, "Wi-Fi ready", address)
                return address
            if time.monotonic() >= retry:
                self.adb("shell", "svc wifi enable; cmd wifi connect-network AndroidWifi open")
                retry = until
            time.sleep(1)
        raise RuntimeError(f"{self.name} did not receive a Wi-Fi address")

    def capture(self, label):
        assert self.verified
        image = sp.check_output(["adb", "-s", self.serial, "exec-out", "screencap", "-p"], timeout=12)
        assert image.startswith(b"\x89PNG")
        (SCREENS / f"{label}.png").write_bytes(image)

    def find(self, pattern, seconds=25):
        until = time.monotonic() + seconds
        texts = []
        while time.monotonic() < until:
            xml = self.adb("shell", "-tt", "uiautomator dump /dev/tty")
            if "<hierarchy" not in xml or "</hierarchy>" not in xml:
                time.sleep(0.4)
                continue
            root = ET.fromstring(xml[xml.index("<hierarchy"):xml.index("</hierarchy>") + 12])
            nodes = [n for n in root.iter("node") if n.get("package") == APP and n.get("text")]
            texts = [n.get("text") for n in nodes]
            matches = [n for n in nodes if re.fullmatch(pattern, n.get("text"))]
            if len(matches) == 1:
                return matches[0]
            time.sleep(0.4)
        raise AssertionError(f"{self.name} expected one {pattern!r}, saw {texts}")

    def tap(self, pattern):
        node = self.find(pattern)
        x, y, right, bottom = map(int, re.findall(r"\d+", node.get("bounds")))
        assert 0 <= x < right <= 900 and 0 <= y < bottom <= 2000
        self.adb("shell", f"input tap {(x + right) // 2} {(y + bottom) // 2}")
        time.sleep(0.5)

    def share(self, text):
        self.adb("shell", f"am start -W -a android.intent.action.SEND -t text/plain "
                          f"--es android.intent.extra.TEXT {text} -n {ACTIVITY}")

    def files(self):
        lines = self.adb("shell", r"[ ! -d /sdcard/Download/Hinge ] || "
                         r"find /sdcard/Download/Hinge -type f -exec sha256sum {} \;")
        return {name.strip(): sha for sha, name in (s.split(maxsplit=1) for s in lines.splitlines())}

    def check_index(self):
        # Read MediaStore as another app would. Do not request a scan from the test.
        expected = {}
        for path in self.files():
            name = shlex.quote(path)
            real = self.adb("shell", f"realpath {name}")
            expected[real] = int(self.adb("shell", f"stat -c %s {name}"))
        assert expected
        query = ("content query --uri content://media/external/file --projection _data:_size "
                 + "--where " + shlex.quote("relative_path LIKE 'Download/Hinge/%'"))
        deadline = time.monotonic() + 15
        while True:
            result = self.adb("shell", query)
            indexed = {path: int(size) for path, size in
                       re.findall(r"_data=([^\n]+?), _size=(\d+)", result)}
            missing = {path: size for path, size in expected.items() if indexed.get(path) != size}
            if not missing:
                print(self.name, "indexed received files with correct sizes:", len(expected))
                return
            if time.monotonic() >= deadline:
                raise AssertionError(f"{self.name} missing or stale MediaStore rows: {missing}, {result}")
            time.sleep(0.5)

    def clean_samples(self):
        if not self.verified or not self.samples:
            return
        assert self.adb("emu", "avd", "name").splitlines()[0] == self.name
        assert self.adb("shell", "getprop ro.kernel.qemu") == "1"
        removed = 0
        for path, sha in self.files().items():
            if sha not in self.samples or not re.fullmatch(
                r"/sdcard/Download/Hinge/(?:文件/分享文本|(?:文件|Test)/from-desktop)(?: \(\d+\))?\.txt", path
            ):
                continue
            # Recheck the exact test file. Never clear the folder or unrelated names.
            name = shlex.quote(path)
            self.adb("shell", f'test "$(sha256sum {name} | cut -c1-64)" = {sha} && rm {name}')
            removed += 1
        assert not self.files(), f"{self.name} has unexpected remaining files"
        print(self.name, "removed verified samples:", removed, "remaining: 0")

    def close(self):
        if self.verified:
            self.adb("emu", "kill")
        elif self.process.poll() is None:
            self.process.terminate()


def nearby(sender, receiver, sample, *, again=False, reject=False):
    print("Nearby", sample)
    receiver.tap("继续接收" if again else "接收附近文件")
    label = receiver.find(r"设备码 [0-9A-Fa-f]{8}").get("text")
    sender.share(sample)
    sender.find("发送到")
    sender.find(label)
    if not again:
        receiver.find("对方找不到我？")
        receiver.capture(sample + "-visible")
        sender.capture(sample + "-choose")
        if sample == "first":
            receiver.tap("对方找不到我？")
            receiver.find("开启临时热点")
            receiver.capture("first-help")
    receiver.samples.add(digest(sample))
    sender.tap(label)
    code = r"\d{3} \d{3}"
    receiver.find("核对数字（可选）")
    sender.find("核对数字（可选）")
    if not again:
        sender.tap("核对数字（可选）")
        receiver.tap("核对数字（可选）")
        assert sender.find(code).get("text") == receiver.find(code).get("text")
        sender.capture(sample + "-wait")
        receiver.capture(sample + "-confirm")
    if reject:
        before = receiver.files()
        receiver.tap("拒绝")
        sender.find("分享未完成")
        sender.capture(sample + "-declined")
        assert before == receiver.files()
    else:
        receiver.tap("接收")
        receiver.find("已保存到本机")
        sender.find("对方已保存")
        assert list(receiver.files().values()).count(digest(sample)) == 1
        receiver.capture(sample + "-saved")
        sender.capture(sample + "-delivered")
    sender.tap("关闭")


def rejoin_wifi(phone):
    # Keep the same process and the open send sheet across a real network change.
    assert phone.verified and phone.adb("shell", "getprop ro.kernel.qemu") == "1"
    pid = phone.adb("shell", f"pidof {APP}")
    assert pid
    phone.adb("shell", "svc wifi disable")
    for _ in range(20):
        if "inet " not in phone.adb("shell", "ip -4 addr show wlan0 2>/dev/null || true"):
            break
        time.sleep(0.5)
    else:
        raise AssertionError("Wi-Fi did not disconnect")
    phone.adb("shell", "svc wifi enable")
    time.sleep(2)
    phone.adb("shell", "cmd wifi connect-network AndroidWifi open")
    phone.wifi()
    phone.tap("连接电脑")
    phone.find("已保留 1 项，选择电脑后发送。")
    phone.tap("连接诊断")
    phone.find("正在监听设备会话")
    phone.capture("pc-reconnected")
    phone.adb("shell", "input keyevent KEYCODE_BACK")
    phone.find("发送到")
    assert phone.adb("shell", f"pidof {APP}") == pid
    print("Verified Wi-Fi rejoin with the same process and retained selection.")


def desktop(phone):
    print("Testing desktop protocol in both directions")
    phone.share("hinge-to-desktop")
    phone.find("发送到")
    rejoin_wifi(phone)
    port = phone.adb("forward", "tcp:0", "tcp:52831")
    assert port.isdigit()
    peer = Path(__file__).parent / "bin/Release/net8.0/TransferPeer.dll"
    phone.samples.update(map(digest, ["ordinary-one", "ordinary-two", "original", "keep", "replace", "skip"]))
    proc = sp.Popen(["dotnet", str(peer), port])
    try:
        phone.find("测试电脑")
        phone.capture("pc-choose")
        phone.tap("测试电脑")
        phone.find("对方已保存")
        phone.capture("pc-sent")
        phone.tap("关闭")
        assert proc.wait(timeout=80) == 0
        phone.find("已保存 4 个文件")
        phone.capture("pc-received")
        # An unread receipt must wait behind the entire share, including discovery.
        phone.share("cancelled-selection")
        phone.tap("连接电脑")
        phone.find("已保留 1 项，选择电脑后发送。")
        phone.adb("shell", "input keyevent KEYCODE_BACK")
        phone.find("发送到")
        phone.tap("取消")
        phone.find("已保存 4 个文件")
        phone.tap("完成")
        print("Verified pending receipts do not interrupt choosing a computer.")
        phone.find("接收附近文件")
        phone.tap("传输记录")
        phone.find(r"from-desktop\.txt 等 2 个文件")
        phone.find(r"from-desktop\.txt 等 3 个文件")
        phone.capture("pc-history")
        phone.adb("shell", "input keyevent KEYCODE_BACK")
        phone.find("接收附近文件")
        saved = phone.files()
        ordinary = [v for k, v in saved.items() if "/Test/" not in k and "from-desktop" in k]
        assert sorted(ordinary) == sorted(map(digest, ["ordinary-one", "ordinary-two"])), saved
        explicit = {Path(k).name: v for k, v in saved.items() if "/Test/" in k}
        assert explicit == {"from-desktop.txt": digest("replace"),
                            "from-desktop (1).txt": digest("keep")}, saved
    finally:
        if proc.poll() is None:
            proc.terminate()
        phone.adb("forward", "--remove", f"tcp:{port}")


def main():
    if os.getenv("GITHUB_ACTIONS") != "true" or not os.getenv("ANDROID_AVD_HOME"):
        raise SystemExit("Run via the Transfer end-to-end check workflow.")
    SCREENS.mkdir(parents=True, exist_ok=True)
    sp.run(["adb", "start-server"], check=True)
    assert not sp.check_output(["adb", "devices"]).decode().strip().splitlines()[1:]
    phones = []
    try:
        for port in (5564, 5566):
            phones.append(Phone(port))
            time.sleep(4)
        a, b = phones
        for phone in phones:
            phone.ready()
        left, right = a.wifi(), b.wifi()
        assert left.network == right.network and left.ip != right.ip, (left, right)
        b.adb("shell", f"am start -W -n {ACTIVITY} -a android.intent.action.MAIN")
        b.find("接收附近文件")
        b.capture("home")
        nearby(a, b, "first")
        nearby(a, b, "second", again=True)
        assert sorted(b.files().values()) == sorted(map(digest, ["first", "second"]))
        b.tap("关闭")
        a.adb("shell", f"am start -W -n {ACTIVITY} -a android.intent.action.MAIN")
        nearby(b, a, "reverse")
        nearby(b, a, "declined", again=True, reject=True)
        desktop(b)
        # Exercise the actual sheet and home actions at 320 dp and large system type.
        a.adb("shell", "wm size 720x1600; settings put system font_scale 1.5")
        time.sleep(2)
        a.adb("shell", f"am start -W -n {ACTIVITY} -a android.intent.action.MAIN")
        send = a.find("发送文件")
        receive = a.find("接收附近文件")
        assert int(re.findall(r"\d+", send.get("bounds"))[3]) <= int(re.findall(r"\d+", receive.get("bounds"))[1])
        a.capture("large-home")
        nearby(b, a, "large")
        for phone in phones:
            phone.check_index()
        print("Passed nearby, repeat, collision, reverse, refusal, desktop and large font transfer checks.")
    except Exception:
        for phone in phones:
            if phone.verified:
                print(phone.name, phone.adb("shell", "ip -4 addr show wlan0 || true"))
                phone.capture(phone.name + "-failure")
        raise
    finally:
        errors = []
        for phone in phones:
            try:
                phone.clean_samples()
            except Exception as error:
                errors.append(error)
            finally:
                phone.close()
        if errors:
            raise RuntimeError(f"AVD cleanup failed: {errors}")


if __name__ == "__main__":
    main()
