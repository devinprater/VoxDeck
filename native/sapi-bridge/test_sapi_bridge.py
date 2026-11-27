import ctypes
import json
import os
import socket
import threading
import time
import uuid


class GUID(ctypes.Structure):
    _fields_ = [
        ("Data1", ctypes.c_uint32),
        ("Data2", ctypes.c_uint16),
        ("Data3", ctypes.c_uint16),
        ("Data4", ctypes.c_ubyte * 8),
    ]

    @classmethod
    def from_str(cls, s: str) -> "GUID":
        u = uuid.UUID(s)
        d4 = (ctypes.c_ubyte * 8)(*u.bytes[8:])
        return cls(u.time_low, u.time_mid, u.time_hi_version, d4)


CLSID_SpVoice = GUID.from_str("{96749377-3391-11D2-9EE3-00C04F797396}")
IID_IClassFactory = GUID.from_str("{00000001-0000-0000-C000-000000000046}")
IID_ISpVoice = GUID.from_str("{6C44DF74-72B9-4992-A1EC-EF996E0422D4}")


def main() -> None:
    received = []
    srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    srv.bind(("127.0.0.1", 13460))
    srv.listen(5)
    srv.settimeout(2.0)

    def handle_client(conn: socket.socket) -> None:
        conn.settimeout(0.8)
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
        end = time.time() + 2.0
        while time.time() < end:
            try:
                c, _ = srv.accept()
                threading.Thread(target=handle_client, args=(c,), daemon=True).start()
            except (socket.timeout, OSError):
                break

    t = threading.Thread(target=accept_loop, daemon=True)
    t.start()

    os.environ["VOXDECK_SPEECH_PORT"] = "13460"
    os.environ["VOXDECK_SPEECH_TOKEN"] = "sapitok"
    dll_path = os.path.join(os.path.dirname(__file__), "out", "x64", "sapi.dll")
    sapi = ctypes.WinDLL(dll_path)
    sapi.DllGetClassObject.argtypes = [ctypes.POINTER(GUID), ctypes.POINTER(GUID), ctypes.POINTER(ctypes.c_void_p)]
    sapi.DllGetClassObject.restype = ctypes.c_long

    factory_ptr = ctypes.c_void_p()
    hr = sapi.DllGetClassObject(ctypes.byref(CLSID_SpVoice), ctypes.byref(IID_IClassFactory), ctypes.byref(factory_ptr))
    assert hr == 0 and factory_ptr.value, f"DllGetClassObject failed: {hr:#x}"

    # IClassFactory::CreateInstance is vtable slot 3
    factory_vtbl = ctypes.cast(ctypes.cast(factory_ptr, ctypes.POINTER(ctypes.c_void_p))[0], ctypes.POINTER(ctypes.c_void_p))
    CreateInstance = ctypes.WINFUNCTYPE(ctypes.c_long, ctypes.c_void_p, ctypes.c_void_p, ctypes.POINTER(GUID), ctypes.POINTER(ctypes.c_void_p))(factory_vtbl[3])
    Release = ctypes.WINFUNCTYPE(ctypes.c_ulong, ctypes.c_void_p)(factory_vtbl[2])

    voice_ptr = ctypes.c_void_p()
    hr = CreateInstance(factory_ptr, None, ctypes.byref(IID_ISpVoice), ctypes.byref(voice_ptr))
    assert hr == 0 and voice_ptr.value, f"CreateInstance failed: {hr:#x}"

    # ISpVoice vtable: IUnknown(3) + ISpNotifySource(7) + ISpEventSource(3) + ISpVoice:
    # 13=SetOutput, 14=GetOutputObjectToken, 15=GetOutputStream, 16=Pause, 17=Resume, 18=SetVoice, 19=GetVoice, 20=Speak
    # 28=SetRate, 30=SetVolume
    voice_vtbl = ctypes.cast(ctypes.cast(voice_ptr, ctypes.POINTER(ctypes.c_void_p))[0], ctypes.POINTER(ctypes.c_void_p))
    Speak = ctypes.WINFUNCTYPE(ctypes.c_long, ctypes.c_void_p, ctypes.c_wchar_p, ctypes.c_uint32, ctypes.POINTER(ctypes.c_uint32))(voice_vtbl[20])
    SetRate = ctypes.WINFUNCTYPE(ctypes.c_long, ctypes.c_void_p, ctypes.c_long)(voice_vtbl[28])
    SetVolume = ctypes.WINFUNCTYPE(ctypes.c_long, ctypes.c_void_p, ctypes.c_uint16)(voice_vtbl[30])
    VoiceRelease = ctypes.WINFUNCTYPE(ctypes.c_ulong, ctypes.c_void_p)(voice_vtbl[2])

    assert SetRate(voice_ptr, 2) == 0
    assert SetVolume(voice_ptr, 85) == 0
    stream_num = ctypes.c_uint32(0)
    assert Speak(voice_ptr, "Swamp: Zombie approaching from the north!", 2, ctypes.byref(stream_num)) == 0
    assert Speak(voice_ptr, "", 2, ctypes.byref(stream_num)) == 0
    VoiceRelease(voice_ptr)
    Release(factory_ptr)

    time.sleep(0.4)
    srv.close()

    lines = [ln for blk in received for ln in blk.splitlines() if ln.strip()]
    parsed = [json.loads(ln) for ln in lines]
    print(f"Verified {len(parsed)} SAPI 5 bridge messages:")
    for item in parsed:
        print(" ", item)
    assert len(parsed) == 2
    assert parsed[0]["op"] == "speak"
    assert parsed[0]["source"] == "sapi"
    assert parsed[0]["token"] == "sapitok"
    assert parsed[0]["interrupt"] is True
    assert parsed[0]["text"] == "Swamp: Zombie approaching from the north!"
    assert parsed[1]["op"] == "cancel"
    print("SAPI 5 COM BRIDGE LIVE TEST PASSED!")


if __name__ == "__main__":
    main()
