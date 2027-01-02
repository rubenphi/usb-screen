#include <arpa/inet.h>
#include <netinet/in.h>
#include <netinet/tcp.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <unistd.h>
#include <X11/Xlib.h>
#include <X11/extensions/XTest.h>
#include <X11/extensions/Xrandr.h>

static volatile sig_atomic_t running = 1;
static pid_t stream_pid = 0;
static char android_res[32] = "";
static char audio_src_file[256] = "/tmp/usbscreen_audio_src";

static void handle_sig(int sig) {
    (void)sig;
    running = 0;
}

static void add_unique_res(char seen[][32], int *seen_cnt, char *buf, int *pos, int buf_sz, const char *mode_str) {
    if (*seen_cnt >= 64 || !mode_str[0]) return;
    for (int j = 0; j < *seen_cnt; j++) {
        if (strcmp(seen[j], mode_str) == 0) return;
    }
    snprintf(seen[(*seen_cnt)++], 32, "%s", mode_str);
    if (*pos < buf_sz - 40) {
        *pos += snprintf(buf + *pos, buf_sz - *pos, "%s%s", (*seen_cnt > 1) ? "," : "", mode_str);
    }
}

static void get_live_screen_size(Display *dpy, int *w, int *h) {
    XWindowAttributes wa;
    if (XGetWindowAttributes(dpy, DefaultRootWindow(dpy), &wa)) {
        *w = wa.width;
        *h = wa.height;
    } else {
        *w = DisplayWidth(dpy, DefaultScreen(dpy));
        *h = DisplayHeight(dpy, DefaultScreen(dpy));
    }
}

static void send_resolutions(Display *dpy, int client_fd) {
    Window root = DefaultRootWindow(dpy);
    XRRScreenResources *res = XRRGetScreenResourcesCurrent(dpy, root);

    char list_buf[4096];
    int pos = snprintf(list_buf, sizeof(list_buf), "RES_LIST ");
    int cur_w = 0, cur_h = 0;
    get_live_screen_size(dpy, &cur_w, &cur_h);

    char seen[64][32];
    int seen_cnt = 0;

    if (android_res[0]) {
        add_unique_res(seen, &seen_cnt, list_buf, &pos, sizeof(list_buf), android_res);
    }

    const char *virtual_16_10[] = {"2560x1600", "1920x1200", "1680x1050", "1440x900", "1280x800"};
    for (int i = 0; i < 5; i++) {
        add_unique_res(seen, &seen_cnt, list_buf, &pos, sizeof(list_buf), virtual_16_10[i]);
    }

    if (res) {
        for (int i = 0; i < res->nmode && seen_cnt < 64; i++) {
            char mode_str[32];
            snprintf(mode_str, sizeof(mode_str), "%ux%u", res->modes[i].width, res->modes[i].height);
            add_unique_res(seen, &seen_cnt, list_buf, &pos, sizeof(list_buf), mode_str);
        }
        XRRFreeScreenResources(res);
    }

    snprintf(list_buf + pos, sizeof(list_buf) - pos, "\nCURRENT_RES %dx%d\n", cur_w, cur_h);
    (void)send(client_fd, list_buf, strlen(list_buf), 0);
}

static void apply_resolution(Display *dpy, const char *res_str, const char *res_file) {
    int w = 0, h = 0;
    if (sscanf(res_str, "%dx%d", &w, &h) != 2 || w <= 0 || h <= 0) return;

    fprintf(stderr, "control_server: cambiando resolución a %dx%d\n", w, h);

    char cmd[640];
    snprintf(cmd, sizeof(cmd),
             "out=$(xrandr --current | awk '/ connected/{print $1; exit}'); "
             "if [ -n \"$out\" ]; then "
             "  if xrandr --current | grep -qE \"^[[:space:]]+%dx%d[[:space:]]\"; then "
             "    xrandr --output \"$out\" --mode %dx%d --scale 1x1; "
             "  else "
             "    base=$(xrandr --current | awk '/^[[:space:]]+[0-9]+x[0-9]+/{print $1; exit}'); "
             "    xrandr --output \"$out\" --mode \"${base:-1920x1080}\" --scale-from %dx%d; "
             "  fi; "
             "fi",
             w, h, w, h, w, h);
    int rc = system(cmd);
    fprintf(stderr, "control_server: xrandr rc=%d\n", rc);

    if (res_file && res_file[0]) {
        FILE *f = fopen(res_file, "w");
        if (f) {
            fprintf(f, "%dx%d\n", w, h);
            fclose(f);
        }
    }

    if (stream_pid > 0) {
        kill(stream_pid, SIGUSR1);
    } else {
        (void)system("pkill -USR1 -f 'stream.sh' 2>/dev/null || true");
    }

    XSync(dpy, False);
}

static void handle_line(Display *dpy, int client_fd, const char *line, const char *res_file) {
    if (line[0] == 'M' && line[1] == ' ') {
        double nx = 0, ny = 0;
        if (sscanf(line + 2, "%lf %lf", &nx, &ny) == 2) {
            if (nx < 0.0) nx = 0.0;
            if (nx > 1.0) nx = 1.0;
            if (ny < 0.0) ny = 0.0;
            if (ny > 1.0) ny = 1.0;
            int sw = 0, sh = 0;
            get_live_screen_size(dpy, &sw, &sh);
            int x = (int)(nx * (sw - 1));
            int y = (int)(ny * (sh - 1));
            XTestFakeMotionEvent(dpy, -1, x, y, CurrentTime);
            XFlush(dpy);
        }
    } else if (line[0] == 'M' && line[1] == 'R' && line[2] == ' ') {
        int dx = 0, dy = 0;
        if (sscanf(line + 3, "%d %d", &dx, &dy) == 2) {
            Window root_ret, child_ret;
            int rx = 0, ry = 0, wx = 0, wy = 0;
            unsigned int mask = 0;
            if (XQueryPointer(dpy, DefaultRootWindow(dpy), &root_ret, &child_ret, &rx, &ry, &wx, &wy, &mask)) {
                int sw = 0, sh = 0;
                get_live_screen_size(dpy, &sw, &sh);
                int nx = rx + dx;
                int ny = ry + dy;
                if (nx < 0) nx = 0;
                if (ny < 0) ny = 0;
                if (sw > 0 && nx >= sw) nx = sw - 1;
                if (sh > 0 && ny >= sh) ny = sh - 1;
                XTestFakeMotionEvent(dpy, -1, nx, ny, CurrentTime);
                XFlush(dpy);
            }
        }
    } else if (line[0] == 'B' && line[1] == ' ') {
        int btn = 1, down = 0;
        if (sscanf(line + 2, "%d %d", &btn, &down) == 2) {
            if (btn >= 1 && btn <= 5) {
                XTestFakeButtonEvent(dpy, (unsigned int)btn, down ? True : False, CurrentTime);
                XFlush(dpy);
            }
        }
    } else if (line[0] == 'W' && line[1] == ' ') {
        int delta = 0;
        if (sscanf(line + 2, "%d", &delta) == 1 && delta != 0) {
            unsigned int btn = (delta > 0) ? 4 : 5;
            XTestFakeButtonEvent(dpy, btn, True, CurrentTime);
            XTestFakeButtonEvent(dpy, btn, False, CurrentTime);
            XFlush(dpy);
        }
    } else if (line[0] == 'K' && line[1] == ' ') {
        unsigned long ks = 0;
        int down = 0;
        if (sscanf(line + 2, "%lx %d", &ks, &down) == 2 && ks != 0) {
            KeyCode kc = XKeysymToKeycode(dpy, (KeySym)ks);
            if (kc != 0) {
                XTestFakeKeyEvent(dpy, kc, down ? True : False, CurrentTime);
                XFlush(dpy);
            }
        }
    } else if (strncmp(line, "ANDROID_RES ", 12) == 0) {
        int w = 0, h = 0;
        if (sscanf(line + 12, "%dx%d", &w, &h) == 2 && w > 0 && h > 0) {
            snprintf(android_res, sizeof(android_res), "%dx%d", w, h);
            send_resolutions(dpy, client_fd);
        }
    } else if (strncmp(line, "R ", 2) == 0) {
        apply_resolution(dpy, line + 2, res_file);
        send_resolutions(dpy, client_fd);
    } else if (strncmp(line, "AUDIO_SRC ", 10) == 0) {
        FILE *f = fopen(audio_src_file, "w");
        if (f) {
            fprintf(f, "%s\n", line + 10);
            fclose(f);
        }
        if (stream_pid > 0) {
            kill(stream_pid, SIGUSR2);
        }
    } else if (strcmp(line, "GET_RES") == 0) {
        send_resolutions(dpy, client_fd);
    }
}

int main(int argc, char **argv) {
    int port = 5001;
    const char *res_file = "/tmp/usbscreen_res";
    if (argc >= 2) port = atoi(argv[1]);
    if (argc >= 3) stream_pid = (pid_t)atoi(argv[2]);
    if (argc >= 4) res_file = argv[3];
    if (argc >= 5) snprintf(audio_src_file, sizeof(audio_src_file), "%s", argv[4]);

    signal(SIGINT, handle_sig);
    signal(SIGTERM, handle_sig);
    signal(SIGPIPE, SIG_IGN);

    Display *dpy = XOpenDisplay(NULL);
    if (!dpy) {
        fprintf(stderr, "control_server: no se pudo abrir DISPLAY X11\n");
        return 1;
    }

    int srv = socket(AF_INET, SOCK_STREAM, 0);
    if (srv < 0) {
        perror("socket");
        XCloseDisplay(dpy);
        return 1;
    }

    int opt = 1;
    setsockopt(srv, SOL_SOCKET, SO_REUSEADDR, &opt, sizeof(opt));

    struct sockaddr_in addr;
    memset(&addr, 0, sizeof(addr));
    addr.sin_family = AF_INET;
    addr.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    addr.sin_port = htons((uint16_t)port);

    if (bind(srv, (struct sockaddr *)&addr, sizeof(addr)) < 0) {
        perror("bind");
        close(srv);
        XCloseDisplay(dpy);
        return 1;
    }

    if (listen(srv, 4) < 0) {
        perror("listen");
        close(srv);
        XCloseDisplay(dpy);
        return 1;
    }

    fprintf(stderr, "control_server escuchando en 127.0.0.1:%d\n", port);

    while (running) {
        int cli = accept(srv, NULL, NULL);
        if (cli < 0) continue;

        int nodelay = 1;
        setsockopt(cli, IPPROTO_TCP, TCP_NODELAY, &nodelay, sizeof(nodelay));
        send_resolutions(dpy, cli);

        char buf[4096];
        size_t len = 0;
        while (running) {
            ssize_t n = recv(cli, buf + len, sizeof(buf) - len - 1, 0);
            if (n <= 0) break;
            len += (size_t)n;
            buf[len] = '\0';

            char *start = buf;
            char *nl = NULL;
            while ((nl = strchr(start, '\n')) != NULL) {
                *nl = '\0';
                if (nl > start && *(nl - 1) == '\r') *(nl - 1) = '\0';
                if (*start) handle_line(dpy, cli, start, res_file);
                start = nl + 1;
            }
            size_t rem = strlen(start);
            memmove(buf, start, rem);
            len = rem;
        }
        close(cli);
    }

    close(srv);
    XCloseDisplay(dpy);
    return 0;
}
