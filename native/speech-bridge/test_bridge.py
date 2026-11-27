import ctypes
import json
import os
import socket
import threading
import time


def main() -> None:
    received = []
    srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    srv.bind(("127.0.0.1", 13458))
    srv.listen(5)
    srv.settimeout(1.5)

    def handle_client(conn: socket.socket) -> None:
        conn.settimeout(0.5)
        while True:
            try:
                chunk = conn.recv(4096)
                if not chunk:
                    break
                received.append(chunk.decode("utf-8", "replace"))
            except socket.timeout:
                break
            except OSError:
                break
        conn.close()

    def accept_loop() -> None:
        end = time.time() + 1.5
        while time.time() < end:
            try:
                conn, _ = srv.accept()
                threading.Thread(target=handle_client, args=(conn,), daemon=True).start()
            except socket.timeout:
                break
            except OSError:
                break

    t = threading.Thread(target=accept_loop, daemon=True)
    t.start()

    os.environ["VOXDECK_SPEECH_PORT"] = "13458"
    os.environ["VOXDECK_SPEECH_TOKEN"] = "testtok"
    base = os.path.join(os.path.dirname(__file__), "out", "x64")

    nvda = ctypes.WinDLL(os.path.join(base, "nvdaControllerClient64.dll"))
    nvda.nvdaController_testIfRunning.restype = ctypes.c_ulong
    nvda.nvdaController_speakText.argtypes = [ctypes.c_wchar_p]
    nvda.nvdaController_speakText.restype = ctypes.c_ulong
    nvda.nvdaController_cancelSpeech.restype = ctypes.c_ulong
    nvda.nvdaController_brailleMessage.argtypes = [ctypes.c_wchar_p]
    nvda.nvdaController_brailleMessage.restype = ctypes.c_ulong

    assert nvda.nvdaController_testIfRunning() == 0
    assert nvda.nvdaController_speakText('Hello "VoxDeck"!\nLine 2') == 0
    assert nvda.nvdaController_brailleMessage("HP 120") == 0
    assert nvda.nvdaController_cancelSpeech() == 0

    tolk = ctypes.CDLL(os.path.join(base, "Tolk.dll"))
    tolk.Tolk_DetectScreenReader.restype = ctypes.c_wchar_p
    tolk.Tolk_Output.argtypes = [ctypes.c_wchar_p, ctypes.c_bool]
    tolk.Tolk_Output.restype = ctypes.c_bool
    tolk.Tolk_Load()
    assert tolk.Tolk_DetectScreenReader() == "NVDA"
    assert tolk.Tolk_Output("Terra attacks!", True) is True

    time.sleep(0.4)
    srv.close()
    t.join(timeout=2.0)

    lines = [line for block in received for line in block.splitlines() if line.strip()]
    parsed = [json.loads(line) for line in lines]
    print(f"Verified {len(parsed)} JSON-line messages:")
    for item in parsed:
        print(" ", item)

    assert len(parsed) == 4, f"Expected 4 messages, got {len(parsed)}"
    assert parsed[0] == {"op": "speak", "source": "nvda", "token": "testtok", "interrupt": False, "text": 'Hello "VoxDeck"!\nLine 2'}
    assert parsed[1] == {"op": "braille", "source": "nvda", "token": "testtok", "text": "HP 120"}
    assert parsed[2] == {"op": "cancel", "source": "nvda", "token": "testtok"}
    assert parsed[3] == {"op": "speak", "source": "tolk", "token": "testtok", "interrupt": True, "text": "Terra attacks!"}
    print("ALL BRIDGE DLL TESTS PASSED!")


if __name__ == "__main__":
    main()
