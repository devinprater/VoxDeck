import ctypes
import json
import os
import socket
import subprocess
import threading
import time

WINE_ACCESS_MENU_CLASS = "CthulhuWineMenuBridge"
WINE_ACCESS_NOTIFICATION_TAG = 0x57414E31
WM_COPYDATA = 0x004A
WM_QUIT = 0x0012


class COPYDATASTRUCT(ctypes.Structure):
    _fields_ = [
        ("dwData", ctypes.c_size_t),
        ("cbData", ctypes.c_uint32),
        ("lpData", ctypes.c_void_p),
    ]


class WineAccessNotificationEvent(ctypes.Structure):
    _fields_ = [
        ("process", ctypes.c_uint32),
        ("processing", ctypes.c_uint32),
        ("text", ctypes.c_wchar * 4096),
    ]


def main() -> None:
    received = []
    srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    srv.bind(("127.0.0.1", 13459))
    srv.listen(5)
    srv.settimeout(2.5)

    def handle_client(conn: socket.socket) -> None:
        conn.settimeout(1.5)
        while True:
            try:
                data = conn.recv(4096)
                if not data:
                    break
                received.append(data.decode("utf-8", "replace"))
            except (socket.timeout, OSError):
                break
        conn.close()

    def accept_loop() -> None:
        end = time.time() + 2.5
        while time.time() < end:
            try:
                c, _ = srv.accept()
                threading.Thread(target=handle_client, args=(c,), daemon=True).start()
            except (socket.timeout, OSError):
                break

    t = threading.Thread(target=accept_loop, daemon=True)
    t.start()

    env = os.environ.copy()
    env["VOXDECK_SPEECH_PORT"] = "13459"
    env["VOXDECK_SPEECH_TOKEN"] = "watok"
    exe = os.path.join(os.path.dirname(__file__), "out", "android-wine-access.exe")
    proc = subprocess.Popen([exe], env=env)
    try:
        user32 = ctypes.windll.user32
        user32.FindWindowW.argtypes = [ctypes.c_wchar_p, ctypes.c_wchar_p]
        user32.FindWindowW.restype = ctypes.c_void_p
        user32.GetForegroundWindow.restype = ctypes.c_void_p
        user32.GetWindowThreadProcessId.argtypes = [ctypes.c_void_p, ctypes.POINTER(ctypes.c_uint32)]
        user32.SendMessageW.argtypes = [ctypes.c_void_p, ctypes.c_uint32, ctypes.c_size_t, ctypes.c_size_t]
        user32.SendMessageW.restype = ctypes.c_ssize_t

        hwnd = None
        for _ in range(30):
            hwnd = user32.FindWindowW(WINE_ACCESS_MENU_CLASS, None)
            if hwnd:
                break
            time.sleep(0.1)
        assert hwnd, "Bridge window CthulhuWineMenuBridge not found"

        fg = user32.GetForegroundWindow()
        fg_pid = ctypes.c_uint32(0)
        if fg:
            user32.GetWindowThreadProcessId(fg, ctypes.byref(fg_pid))

        ev = WineAccessNotificationEvent()
        ev.process = fg_pid.value or os.getpid()
        ev.processing = 0  # ImportantAll -> interrupt=true
        ev.text = "Persona 4 Golden: Velvet Room"
        cds = COPYDATASTRUCT(WINE_ACCESS_NOTIFICATION_TAG, ctypes.sizeof(ev), ctypes.addressof(ev))
        res = user32.SendMessageW(hwnd, WM_COPYDATA, 0, ctypes.addressof(cds))
        assert res != 0, f"WM_COPYDATA returned {res}"

        time.sleep(0.5)
    finally:
        proc.terminate()
        try:
            proc.wait(timeout=3)
        except subprocess.TimeoutExpired:
            proc.kill()
        srv.close()

    lines = [ln for blk in received for ln in blk.splitlines() if ln.strip()]
    parsed = [json.loads(ln) for ln in lines]
    print(f"Received {len(parsed)} message(s) from android-wine-access.exe:")
    for item in parsed:
        print(" ", item)
    assert any(
        m.get("op") == "speak"
        and m.get("source") == "uia"
        and m.get("token") == "watok"
        and m.get("interrupt") is True
        and m.get("text") == "Persona 4 Golden: Velvet Room"
        for m in parsed
    ), "Expected UIA notification speech message not received"
    print("ANDROID-WINE-ACCESS LIVE TEST PASSED!")


if __name__ == "__main__":
    main()
