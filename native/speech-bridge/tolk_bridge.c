/*
 * VoxDeck Windows PE Speech Bridge — Tolk.dll Compatibility Shim (32-bit & 64-bit)
 * SPDX-License-Identifier: GPL-3.0-or-later
 *
 * Implements the public Tolk C API and forwards speech/braille/silence calls
 * directly to VoxDeck's Android Speech Bridge Service (127.0.0.1:3458).
 */

#define WIN32_LEAN_AND_MEAN
#include <winsock2.h>
#include <ws2tcpip.h>
#include <windows.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#define DEFAULT_SPEECH_PORT 3458
#define MAX_WCHAR_LEN 65536
#define SOCKET_TIMEOUT_MS 250

static CRITICAL_SECTION g_lock;
static BOOL g_lock_init = FALSE;
static BOOL g_wsa_init = FALSE;
static BOOL g_loaded = FALSE;
static SOCKET g_sock = INVALID_SOCKET;
static int g_port = DEFAULT_SPEECH_PORT;
static char g_token[128] = {0};

static void load_config(void) {
    char buf[128];
    DWORD n = GetEnvironmentVariableA("VOXDECK_SPEECH_PORT", buf, sizeof(buf));
    if (n > 0 && n < sizeof(buf)) {
        int p = atoi(buf);
        if (p > 0 && p <= 65535) g_port = p;
    }
    n = GetEnvironmentVariableA("VOXDECK_SPEECH_TOKEN", g_token, sizeof(g_token));
    if (n == 0 || n >= sizeof(g_token)) g_token[0] = '\0';
}

static void close_socket_locked(void) {
    if (g_sock != INVALID_SOCKET) {
        closesocket(g_sock);
        g_sock = INVALID_SOCKET;
    }
}

static BOOL ensure_connected_locked(void) {
    if (!g_wsa_init) {
        WSADATA wsa;
        if (WSAStartup(MAKEWORD(2, 2), &wsa) != 0) return FALSE;
        g_wsa_init = TRUE;
        load_config();
    }
    if (g_sock != INVALID_SOCKET) return TRUE;

    SOCKET s = socket(AF_INET, SOCK_STREAM, IPPROTO_TCP);
    if (s == INVALID_SOCKET) return FALSE;

    int nodelay = 1;
    setsockopt(s, IPPROTO_TCP, TCP_NODELAY, (const char *)&nodelay, sizeof(nodelay));
    DWORD timeout = SOCKET_TIMEOUT_MS;
    setsockopt(s, SOL_SOCKET, SO_SNDTIMEO, (const char *)&timeout, sizeof(timeout));
    setsockopt(s, SOL_SOCKET, SO_RCVTIMEO, (const char *)&timeout, sizeof(timeout));

    struct sockaddr_in addr;
    memset(&addr, 0, sizeof(addr));
    addr.sin_family = AF_INET;
    addr.sin_port = htons((unsigned short)g_port);
    addr.sin_addr.s_addr = htonl(INADDR_LOOPBACK);

    if (connect(s, (struct sockaddr *)&addr, sizeof(addr)) != 0) {
        closesocket(s);
        return FALSE;
    }
    g_sock = s;
    return TRUE;
}

static BOOL send_line(const char *data, int len) {
    if (!g_lock_init) return FALSE;
    EnterCriticalSection(&g_lock);
    BOOL ok = FALSE;
    for (int attempt = 0; attempt < 2; ++attempt) {
        if (!ensure_connected_locked()) break;
        int total = 0;
        BOOL sent_ok = TRUE;
        while (total < len) {
            int sent = send(g_sock, data + total, len - total, 0);
            if (sent <= 0) { sent_ok = FALSE; break; }
            total += sent;
        }
        if (sent_ok) { ok = TRUE; break; }
        close_socket_locked();
    }
    LeaveCriticalSection(&g_lock);
    return ok;
}

static BOOL send_json(const char *op, const wchar_t *wtext, BOOL include_interrupt, BOOL interrupt) {
    char *utf8 = NULL;
    int utf8_len = 0;
    if (wtext != NULL) {
        size_t wlen = wcsnlen(wtext, MAX_WCHAR_LEN + 1);
        if (wlen > MAX_WCHAR_LEN) return FALSE;
        if (wlen > 0) {
            utf8_len = WideCharToMultiByte(CP_UTF8, 0, wtext, (int)wlen, NULL, 0, NULL, NULL);
            if (utf8_len <= 0) return FALSE;
            utf8 = (char *)malloc((size_t)utf8_len + 1);
            if (!utf8) return FALSE;
            WideCharToMultiByte(CP_UTF8, 0, wtext, (int)wlen, utf8, utf8_len, NULL, NULL);
            utf8[utf8_len] = '\0';
        }
    }
    size_t cap = (size_t)utf8_len * 6 + 320;
    char *out = (char *)malloc(cap);
    if (!out) { free(utf8); return FALSE; }

    int pos = snprintf(out, cap, "{\"op\":\"%s\",\"source\":\"tolk\"", op);
    if (g_token[0] != '\0') pos += snprintf(out + pos, cap - (size_t)pos, ",\"token\":\"%s\"", g_token);
    if (include_interrupt) pos += snprintf(out + pos, cap - (size_t)pos, ",\"interrupt\":%s", interrupt ? "true" : "false");
    if (wtext != NULL) {
        pos += snprintf(out + pos, cap - (size_t)pos, ",\"text\":\"");
        for (int i = 0; i < utf8_len; ++i) {
            unsigned char c = (unsigned char)utf8[i];
            if (c == '\"') { out[pos++] = '\\'; out[pos++] = '\"'; }
            else if (c == '\\') { out[pos++] = '\\'; out[pos++] = '\\'; }
            else if (c == '\b') { out[pos++] = '\\'; out[pos++] = 'b'; }
            else if (c == '\f') { out[pos++] = '\\'; out[pos++] = 'f'; }
            else if (c == '\n') { out[pos++] = '\\'; out[pos++] = 'n'; }
            else if (c == '\r') { out[pos++] = '\\'; out[pos++] = 'r'; }
            else if (c == '\t') { out[pos++] = '\\'; out[pos++] = 't'; }
            else if (c < 0x20) { pos += snprintf(out + pos, cap - (size_t)pos, "\\u%04x", (unsigned int)c); }
            else { out[pos++] = (char)c; }
        }
        out[pos++] = '\"';
    }
    out[pos++] = '}';
    out[pos++] = '\n';
    out[pos] = '\0';
    free(utf8);
    BOOL ok = send_line(out, pos);
    free(out);
    return ok;
}

BOOL WINAPI DllMain(HINSTANCE hinst, DWORD reason, LPVOID reserved) {
    (void)hinst; (void)reserved;
    if (reason == DLL_PROCESS_ATTACH) {
        DisableThreadLibraryCalls(hinst);
        InitializeCriticalSection(&g_lock);
        g_lock_init = TRUE;
        load_config();
    } else if (reason == DLL_PROCESS_DETACH) {
        if (g_lock_init) {
            EnterCriticalSection(&g_lock);
            close_socket_locked();
            if (g_wsa_init) { WSACleanup(); g_wsa_init = FALSE; }
            LeaveCriticalSection(&g_lock);
            DeleteCriticalSection(&g_lock);
            g_lock_init = FALSE;
        }
    }
    return TRUE;
}

__declspec(dllexport) void __cdecl Tolk_Load(void) { g_loaded = TRUE; }
__declspec(dllexport) bool __cdecl Tolk_IsLoaded(void) { return g_loaded ? true : false; }
__declspec(dllexport) void __cdecl Tolk_Unload(void) { g_loaded = FALSE; }
__declspec(dllexport) void __cdecl Tolk_TrySAPI(bool trySAPI) { (void)trySAPI; }
__declspec(dllexport) void __cdecl Tolk_PreferSAPI(bool preferSAPI) { (void)preferSAPI; }
__declspec(dllexport) const wchar_t *__cdecl Tolk_DetectScreenReader(void) { return L"NVDA"; }
__declspec(dllexport) bool __cdecl Tolk_HasSpeech(void) { return true; }
__declspec(dllexport) bool __cdecl Tolk_HasBraille(void) { return true; }

__declspec(dllexport) bool __cdecl Tolk_Speak(const wchar_t *str, bool interrupt) {
    if (!str) return false;
    send_json("speak", str, TRUE, interrupt ? TRUE : FALSE);
    return true;
}

__declspec(dllexport) bool __cdecl Tolk_Braille(const wchar_t *str) {
    if (!str) return false;
    send_json("braille", str, FALSE, FALSE);
    return true;
}

__declspec(dllexport) bool __cdecl Tolk_Output(const wchar_t *str, bool interrupt) {
    if (!str) return false;
    send_json("speak", str, TRUE, interrupt ? TRUE : FALSE);
    return true;
}

__declspec(dllexport) bool __cdecl Tolk_IsSpeaking(void) { return false; }

__declspec(dllexport) bool __cdecl Tolk_Silence(void) {
    send_json("cancel", NULL, FALSE, FALSE);
    return true;
}
