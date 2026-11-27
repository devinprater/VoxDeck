/*
 * VoxDeck Windows PE Speech Bridge — NVDA Controller Client (32-bit & 64-bit)
 * SPDX-License-Identifier: GPL-3.0-or-later
 *
 * Implements nvdaControllerClient32.dll / nvdaControllerClient64.dll (v1, v2, v3)
 * and forwards speech, cancel, and braille requests over localhost TCP JSON-lines
 * to VoxDeck's Android Speech Bridge Service (127.0.0.1:3458 by default).
 */

#define WIN32_LEAN_AND_MEAN
#include <winsock2.h>
#include <ws2tcpip.h>
#include <windows.h>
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
static SOCKET g_sock = INVALID_SOCKET;
static int g_port = DEFAULT_SPEECH_PORT;
static char g_token[128] = {0};

static void load_config(void) {
    char buf[128];
    DWORD n = GetEnvironmentVariableA("VOXDECK_SPEECH_PORT", buf, sizeof(buf));
    if (n > 0 && n < sizeof(buf)) {
        int p = atoi(buf);
        if (p > 0 && p <= 65535) {
            g_port = p;
        }
    }
    n = GetEnvironmentVariableA("VOXDECK_SPEECH_TOKEN", g_token, sizeof(g_token));
    if (n == 0 || n >= sizeof(g_token)) {
        g_token[0] = '\0';
    }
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
        if (WSAStartup(MAKEWORD(2, 2), &wsa) != 0) {
            return FALSE;
        }
        g_wsa_init = TRUE;
        load_config();
    }
    if (g_sock != INVALID_SOCKET) {
        return TRUE;
    }

    SOCKET s = socket(AF_INET, SOCK_STREAM, IPPROTO_TCP);
    if (s == INVALID_SOCKET) {
        return FALSE;
    }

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

static BOOL send_all_locked(const char *data, int len) {
    int total = 0;
    while (total < len) {
        int sent = send(g_sock, data + total, len - total, 0);
        if (sent <= 0) {
            return FALSE;
        }
        total += sent;
    }
    return TRUE;
}

static BOOL send_line(const char *line, int len) {
    if (!g_lock_init) return FALSE;
    EnterCriticalSection(&g_lock);
    BOOL ok = FALSE;
    for (int attempt = 0; attempt < 2; ++attempt) {
        if (!ensure_connected_locked()) {
            break;
        }
        if (send_all_locked(line, len)) {
            ok = TRUE;
            break;
        }
        close_socket_locked();
    }
    LeaveCriticalSection(&g_lock);
    return ok;
}

/* Convert UTF-16LE wide string to JSON-escaped UTF-8 inside a dynamically allocated buffer. */
static char *build_json_message(const char *op, const wchar_t *wtext, BOOL include_interrupt, BOOL interrupt, int *out_len) {
    char *utf8 = NULL;
    int utf8_len = 0;

    if (wtext != NULL) {
        size_t wlen = wcsnlen(wtext, MAX_WCHAR_LEN + 1);
        if (wlen > MAX_WCHAR_LEN) {
            return NULL;
        }
        if (wlen > 0) {
            utf8_len = WideCharToMultiByte(CP_UTF8, 0, wtext, (int)wlen, NULL, 0, NULL, NULL);
            if (utf8_len <= 0) {
                return NULL;
            }
            utf8 = (char *)malloc((size_t)utf8_len + 1);
            if (!utf8) return NULL;
            WideCharToMultiByte(CP_UTF8, 0, wtext, (int)wlen, utf8, utf8_len, NULL, NULL);
            utf8[utf8_len] = '\0';
        }
    }

    /* Worst-case JSON escaping expands each byte by 6x (\u00XX), plus header/footer overhead. */
    size_t cap = (size_t)utf8_len * 6 + 320;
    char *out = (char *)malloc(cap);
    if (!out) {
        free(utf8);
        return NULL;
    }

    int pos = 0;
    pos += snprintf(out + pos, cap - (size_t)pos, "{\"op\":\"%s\",\"source\":\"nvda\"", op);
    if (g_token[0] != '\0') {
        pos += snprintf(out + pos, cap - (size_t)pos, ",\"token\":\"%s\"", g_token);
    }
    if (include_interrupt) {
        pos += snprintf(out + pos, cap - (size_t)pos, ",\"interrupt\":%s", interrupt ? "true" : "false");
    }
    if (wtext != NULL) {
        pos += snprintf(out + pos, cap - (size_t)pos, ",\"text\":\"");
        for (int i = 0; i < utf8_len; ++i) {
            unsigned char c = (unsigned char)utf8[i];
            if (c == '\"') {
                out[pos++] = '\\'; out[pos++] = '\"';
            } else if (c == '\\') {
                out[pos++] = '\\'; out[pos++] = '\\';
            } else if (c == '\b') {
                out[pos++] = '\\'; out[pos++] = 'b';
            } else if (c == '\f') {
                out[pos++] = '\\'; out[pos++] = 'f';
            } else if (c == '\n') {
                out[pos++] = '\\'; out[pos++] = 'n';
            } else if (c == '\r') {
                out[pos++] = '\\'; out[pos++] = 'r';
            } else if (c == '\t') {
                out[pos++] = '\\'; out[pos++] = 't';
            } else if (c < 0x20) {
                pos += snprintf(out + pos, cap - (size_t)pos, "\\u%04x", (unsigned int)c);
            } else {
                out[pos++] = (char)c;
            }
        }
        out[pos++] = '\"';
    }
    out[pos++] = '}';
    out[pos++] = '\n';
    out[pos] = '\0';

    free(utf8);
    if (out_len) *out_len = pos;
    return out;
}

BOOL WINAPI DllMain(HINSTANCE hinst, DWORD reason, LPVOID reserved) {
    (void)hinst;
    (void)reserved;
    if (reason == DLL_PROCESS_ATTACH) {
        DisableThreadLibraryCalls(hinst);
        InitializeCriticalSection(&g_lock);
        g_lock_init = TRUE;
        load_config();
    } else if (reason == DLL_PROCESS_DETACH) {
        if (g_lock_init) {
            EnterCriticalSection(&g_lock);
            close_socket_locked();
            if (g_wsa_init) {
                WSACleanup();
                g_wsa_init = FALSE;
            }
            LeaveCriticalSection(&g_lock);
            DeleteCriticalSection(&g_lock);
            g_lock_init = FALSE;
        }
    }
    return TRUE;
}

__declspec(dllexport) unsigned long __stdcall nvdaController_testIfRunning(void) {
    if (!g_lock_init) return ERROR_SUCCESS;
    EnterCriticalSection(&g_lock);
    BOOL ok = ensure_connected_locked();
    LeaveCriticalSection(&g_lock);
    /* Return ERROR_SUCCESS even if bridge is momentarily starting so games enable NVDA output. */
    (void)ok;
    return ERROR_SUCCESS;
}

__declspec(dllexport) unsigned long __stdcall nvdaController_speakText(const wchar_t *text) {
    if (text == NULL) return ERROR_INVALID_PARAMETER;
    int len = 0;
    char *msg = build_json_message("speak", text, TRUE, FALSE, &len);
    if (!msg) return ERROR_INVALID_PARAMETER;
    send_line(msg, len);
    free(msg);
    return ERROR_SUCCESS;
}

__declspec(dllexport) unsigned long __stdcall nvdaController_cancelSpeech(void) {
    int len = 0;
    char *msg = build_json_message("cancel", NULL, FALSE, FALSE, &len);
    if (!msg) return ERROR_OUTOFMEMORY;
    send_line(msg, len);
    free(msg);
    return ERROR_SUCCESS;
}

__declspec(dllexport) unsigned long __stdcall nvdaController_brailleMessage(const wchar_t *message) {
    if (message == NULL) return ERROR_INVALID_PARAMETER;
    int len = 0;
    char *msg = build_json_message("braille", message, FALSE, FALSE, &len);
    if (!msg) return ERROR_INVALID_PARAMETER;
    send_line(msg, len);
    free(msg);
    return ERROR_SUCCESS;
}

__declspec(dllexport) unsigned long __stdcall nvdaController_speakSsml(
    const wchar_t *ssml,
    int symbolLevel,
    int priority,
    int asynchronous
) {
    (void)symbolLevel;
    (void)asynchronous;
    if (ssml == NULL) return ERROR_INVALID_PARAMETER;
    BOOL interrupt = (priority >= 2);
    int len = 0;
    char *msg = build_json_message("ssml", ssml, TRUE, interrupt, &len);
    if (!msg) return ERROR_INVALID_PARAMETER;
    send_line(msg, len);
    free(msg);
    return ERROR_SUCCESS;
}

__declspec(dllexport) unsigned long __stdcall nvdaController_setOnSsmlMarkReachedCallback(void *callback) {
    (void)callback;
    return ERROR_CALL_NOT_IMPLEMENTED;
}

__declspec(dllexport) unsigned long __stdcall nvdaController_getProcessId(unsigned long *pid) {
    if (pid == NULL) return ERROR_INVALID_PARAMETER;
    *pid = (unsigned long)GetCurrentProcessId();
    return ERROR_SUCCESS;
}
