"""
VoxDeck drop-in Python speechd shim.

Provides speechd.SSIPClient, speechd.Speaker, speechd.Priority,
speechd.PunctuationMode, and speechd.CallbackType backed directly by
VoxDeck's localhost JSON-lines speech bridge (127.0.0.1:$VOXDECK_SPEECH_PORT).
"""

from __future__ import annotations

import json
import os
import socket


class Priority:
    IMPORTANT = "important"
    MESSAGE = "message"
    TEXT = "text"
    NOTIFICATION = "notification"
    PROGRESS = "progress"


class PunctuationMode:
    ALL = "all"
    NONE = "none"
    SOME = "some"
    MOST = "most"


class CallbackType:
    BEGIN = "begin"
    END = "end"
    CANCEL = "cancel"
    PAUSE = "pause"
    RESUME = "resume"
    INDEX_MARK = "index_mark"


class Scope:
    SELF = "self"
    ALL = "all"


class SSIPCommunicationError(OSError):
    pass


class SSIPClient:
    def __init__(self, name="python-game", component="default", user="unknown", address=None, autospawn=True):
        self.name = name
        self._port = int(os.environ.get("VOXDECK_SPEECH_PORT", "3458") or "3458")
        self._token = os.environ.get("VOXDECK_SPEECH_TOKEN", "")
        self._rate = 0
        self._volume = 0
        self._pitch = 0
        self._closed = False

    def _send(self, payload: dict) -> None:
        if self._closed:
            return
        if self._token:
            payload["token"] = self._token
        line = (json.dumps(payload, ensure_ascii=False) + "\n").encode("utf-8")
        try:
            with socket.create_connection(("127.0.0.1", self._port), timeout=1.5) as sock:
                sock.sendall(line)
        except OSError:
            pass

    def speak(self, text, callback=None, event_types=None):
        if text is None:
            return
        msg = str(text).strip()
        if not msg:
            return
        self._send({"type": "speak", "text": msg, "interrupt": False})

    def char(self, char, callback=None, event_types=None):
        self.speak(char)

    def key(self, key, callback=None, event_types=None):
        self.speak(key)

    def cancel(self, scope=Scope.SELF):
        self._send({"type": "cancel"})

    def stop(self, scope=Scope.SELF):
        self._send({"type": "cancel"})

    def pause(self, scope=Scope.SELF):
        pass

    def resume(self, scope=Scope.SELF):
        pass

    def set_rate(self, value, scope=Scope.SELF):
        self._rate = value

    def set_volume(self, value, scope=Scope.SELF):
        self._volume = value

    def set_pitch(self, value, scope=Scope.SELF):
        self._pitch = value

    def set_pitch_range(self, value, scope=Scope.SELF):
        pass

    def set_punctuation(self, mode, scope=Scope.SELF):
        pass

    def set_language(self, language, scope=Scope.SELF):
        pass

    def set_output_module(self, module, scope=Scope.SELF):
        pass

    def set_voice(self, voice, scope=Scope.SELF):
        pass

    def set_synthesis_voice(self, voice, scope=Scope.SELF):
        pass

    def set_priority(self, priority):
        pass

    def set_data_mode(self, mode):
        pass

    def list_output_modules(self):
        return ("voxdeck",)

    def list_synthesis_voices(self):
        return (("voxdeck", "en", "none"),)

    def close(self):
        self._closed = True


Speaker = SSIPClient
