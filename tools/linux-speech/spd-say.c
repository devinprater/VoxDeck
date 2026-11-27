/*
 * VoxDeck Linux Speech Shim CLI (spd-say / espeak / espeak-ng).
 *
 * Connects to VoxDeckSpeechBridgeServer on 127.0.0.1:$VOXDECK_SPEECH_PORT
 * (default 3458) and transmits JSON-lines speech/cancel requests so Linux
 * games and scripts speak directly through SandFly, BackTalk, or Android TTS.
 */

#include <arpa/inet.h>
#include <netinet/in.h>
#include <stdbool.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <unistd.h>

static int send_all(int fd, const char *buf, size_t len) {
    size_t sent = 0;
    while (sent < len) {
        ssize_t n = send(fd, buf + sent, len - sent, 0);
        if (n <= 0) return -1;
        sent += (size_t)n;
    }
    return 0;
}

static size_t json_escape(const char *src, char *dst, size_t dst_cap) {
    size_t out = 0;
    for (const unsigned char *p = (const unsigned char *)src; *p && out + 6 < dst_cap; ++p) {
        unsigned char c = *p;
        if (c == '"' || c == '\\') {
            dst[out++] = '\\';
            dst[out++] = (char)c;
        } else if (c == '\n') {
            dst[out++] = '\\';
            dst[out++] = 'n';
        } else if (c == '\r') {
            dst[out++] = '\\';
            dst[out++] = 'r';
        } else if (c == '\t') {
            dst[out++] = '\\';
            dst[out++] = 't';
        } else if (c < 0x20) {
            dst[out++] = ' ';
        } else {
            dst[out++] = (char)c;
        }
    }
    dst[out] = '\0';
    return out;
}

static int connect_bridge(void) {
    const char *port_env = getenv("VOXDECK_SPEECH_PORT");
    int port = port_env && *port_env ? atoi(port_env) : 3458;
    if (port <= 0 || port > 65535) port = 3458;

    int fd = socket(AF_INET, SOCK_STREAM, 0);
    if (fd < 0) return -1;

    struct sockaddr_in addr;
    memset(&addr, 0, sizeof(addr));
    addr.sin_family = AF_INET;
    addr.sin_port = htons((uint16_t)port);
    addr.sin_addr.s_addr = htonl(INADDR_LOOPBACK);

    if (connect(fd, (struct sockaddr *)&addr, sizeof(addr)) != 0) {
        close(fd);
        return -1;
    }
    return fd;
}

static bool is_espeak_mode(const char *argv0) {
    if (!argv0) return false;
    const char *base = strrchr(argv0, '/');
    base = base ? base + 1 : argv0;
    return strncmp(base, "espeak", 6) == 0;
}

int main(int argc, char **argv) {
    bool cancel_only = false;
    bool interrupt = true;
    bool espeak = is_espeak_mode(argc > 0 ? argv[0] : "spd-say");
    bool read_stdin = false;

    size_t text_cap = 16384;
    char *text = (char *)calloc(1, text_cap);
    if (!text) return 1;
    size_t text_len = 0;

    bool end_of_opts = false;
    for (int i = 1; i < argc; ++i) {
        const char *arg = argv[i];
        if (!end_of_opts && strcmp(arg, "--") == 0) {
            end_of_opts = true;
            continue;
        }
        if (!end_of_opts && arg[0] == '-' && arg[1] != '\0') {
            if (strcmp(arg, "-C") == 0 || strcmp(arg, "--cancel") == 0 ||
                strcmp(arg, "-S") == 0 || strcmp(arg, "--stop") == 0) {
                cancel_only = true;
                continue;
            }
            if (strcmp(arg, "-e") == 0 || strcmp(arg, "--pipe-mode") == 0 ||
                strcmp(arg, "--stdin") == 0) {
                read_stdin = true;
                continue;
            }
            if (strcmp(arg, "-h") == 0 || strcmp(arg, "--help") == 0 ||
                strcmp(arg, "-v") == 0 || strcmp(arg, "--version") == 0) {
                if (espeak && strcmp(arg, "-v") == 0 && i + 1 < argc) {
                    ++i; // espeak -v <voice>
                    continue;
                }
                free(text);
                return 0;
            }
            if (strcmp(arg, "-r") == 0 || strcmp(arg, "--rate") == 0 ||
                strcmp(arg, "-p") == 0 || strcmp(arg, "--pitch") == 0 ||
                strcmp(arg, "-R") == 0 || strcmp(arg, "--pitch-range") == 0 ||
                strcmp(arg, "-i") == 0 || strcmp(arg, "--volume") == 0 ||
                strcmp(arg, "-l") == 0 || strcmp(arg, "--language") == 0 ||
                strcmp(arg, "-t") == 0 || strcmp(arg, "--voice-type") == 0 ||
                strcmp(arg, "-o") == 0 || strcmp(arg, "--output-module") == 0 ||
                strcmp(arg, "-y") == 0 || strcmp(arg, "--synthesis-voice") == 0 ||
                strcmp(arg, "-m") == 0 || strcmp(arg, "--punctuation-mode") == 0 ||
                strcmp(arg, "-P") == 0 || strcmp(arg, "--priority") == 0 ||
                strcmp(arg, "-N") == 0 || strcmp(arg, "--application-name") == 0 ||
                strcmp(arg, "-n") == 0 || strcmp(arg, "--connection-name") == 0 ||
                (espeak && (strcmp(arg, "-s") == 0 || strcmp(arg, "-a") == 0 ||
                            strcmp(arg, "-g") == 0 || strcmp(arg, "-k") == 0 ||
                            strcmp(arg, "-w") == 0 || strcmp(arg, "-f") == 0))) {
                if (i + 1 < argc) ++i;
                continue;
            }
            if (strcmp(arg, "-w") == 0 || strcmp(arg, "--wait") == 0 ||
                strcmp(arg, "-x") == 0 || strcmp(arg, "--ssml") == 0 ||
                strcmp(arg, "-q") == 0) {
                continue;
            }
            continue;
        }

        size_t alen = strlen(arg);
        if (text_len + alen + 2 >= text_cap) {
            size_t new_cap = (text_cap + alen + 2) * 2;
            char *next = (char *)realloc(text, new_cap);
            if (!next) break;
            text = next;
            text_cap = new_cap;
        }
        if (text_len > 0) text[text_len++] = ' ';
        memcpy(text + text_len, arg, alen);
        text_len += alen;
        text[text_len] = '\0';
    }

    if (!cancel_only && (read_stdin || text_len == 0) && !isatty(STDIN_FILENO)) {
        char buf[1024];
        size_t n;
        while ((n = fread(buf, 1, sizeof(buf), stdin)) > 0) {
            if (text_len + n + 2 >= text_cap) {
                size_t new_cap = (text_cap + n + 2) * 2;
                char *next = (char *)realloc(text, new_cap);
                if (!next) break;
                text = next;
                text_cap = new_cap;
            }
            memcpy(text + text_len, buf, n);
            text_len += n;
            text[text_len] = '\0';
        }
    }

    int fd = connect_bridge();
    if (fd < 0) {
        free(text);
        return 0;
    }

    const char *token = getenv("VOXDECK_SPEECH_TOKEN");
    char esc_token[256];
    esc_token[0] = '\0';
    if (token && *token) {
        json_escape(token, esc_token, sizeof(esc_token));
    }

    if (cancel_only) {
        char payload[512];
        int n;
        if (esc_token[0]) {
            n = snprintf(payload, sizeof(payload),
                         "{\"type\":\"cancel\",\"token\":\"%s\"}\n", esc_token);
        } else {
            n = snprintf(payload, sizeof(payload), "{\"type\":\"cancel\"}\n");
        }
        if (n > 0) send_all(fd, payload, (size_t)n);
    } else if (text_len > 0) {
        size_t esc_cap = text_len * 2 + 64;
        char *esc_text = (char *)malloc(esc_cap);
        char *payload = (char *)malloc(esc_cap + 512);
        if (esc_text && payload) {
            json_escape(text, esc_text, esc_cap);
            int n;
            if (esc_token[0]) {
                n = snprintf(payload, esc_cap + 512,
                             "{\"type\":\"speak\",\"text\":\"%s\",\"interrupt\":%s,\"token\":\"%s\"}\n",
                             esc_text, interrupt ? "true" : "false", esc_token);
            } else {
                n = snprintf(payload, esc_cap + 512,
                             "{\"type\":\"speak\",\"text\":\"%s\",\"interrupt\":%s}\n",
                             esc_text, interrupt ? "true" : "false");
            }
            if (n > 0) send_all(fd, payload, (size_t)n);
        }
        free(esc_text);
        free(payload);
    }

    close(fd);
    free(text);
    return 0;
}
