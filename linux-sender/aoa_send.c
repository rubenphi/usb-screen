#define _GNU_SOURCE
#include <arpa/inet.h>
#include <errno.h>
#include <libusb-1.0/libusb.h>
#include <netinet/in.h>
#include <netinet/tcp.h>
#include <pthread.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <unistd.h>

#define AOA_VID 0x18d1
#define AOA_PID_MIN 0x2d00
#define AOA_PID_MAX 0x2d05

#define AOA_GET_PROTOCOL 51
#define AOA_SEND_STRING  52
#define AOA_START        53

#define PKT_VIDEO   0x01
#define PKT_AUDIO   0x02
#define PKT_CONTROL 0x03

static volatile sig_atomic_t running = 1;
static libusb_device_handle *g_dev = NULL;
static uint8_t g_out_ep = 0;
static uint8_t g_in_ep = 0;
static pthread_mutex_t g_out_lock = PTHREAD_MUTEX_INITIALIZER;

static int g_ctrl_sock = -1;
static pthread_mutex_t g_ctrl_lock = PTHREAD_MUTEX_INITIALIZER;

static volatile int g_audio_active = 0;
static pthread_t g_audio_tid;
static int g_audio_thread_started = 0;

static void handle_sig(int sig) {
    (void)sig;
    running = 0;
}

static int is_aoa_device(uint16_t vid, uint16_t pid) {
    return vid == AOA_VID && pid >= AOA_PID_MIN && pid <= AOA_PID_MAX;
}

static int send_aoa_string(libusb_device_handle *h, uint16_t index, const char *str) {
    return libusb_control_transfer(
        h,
        LIBUSB_ENDPOINT_OUT | LIBUSB_REQUEST_TYPE_VENDOR | LIBUSB_RECIPIENT_DEVICE,
        AOA_SEND_STRING,
        0,
        index,
        (unsigned char *)str,
        (uint16_t)(strlen(str) + 1),
        1000
    );
}

static int is_bluetooth_or_non_android(libusb_device *dev, const struct libusb_device_descriptor *desc) {
    if (desc->bDeviceClass == LIBUSB_CLASS_HUB ||
        desc->bDeviceClass == 0xE0 || // Wireless / Bluetooth
        desc->bDeviceClass == 0x01 || // Audio
        desc->bDeviceClass == 0x03 || // HID
        desc->bDeviceClass == 0x08 || // Mass Storage
        desc->bDeviceClass == 0x0E) { // Video
        return 1;
    }
    if (desc->idVendor == 0x8087 || desc->idVendor == 0x1d6b) {
        return 1;
    }
    struct libusb_config_descriptor *cfg = NULL;
    if (libusb_get_active_config_descriptor(dev, &cfg) == 0) {
        int skip = 0;
        for (int i = 0; i < cfg->bNumInterfaces; i++) {
            uint8_t cls = cfg->interface[i].altsetting[0].bInterfaceClass;
            if (cls == 0xE0 || cls == 0x03 || cls == 0x01) {
                skip = 1;
                break;
            }
        }
        libusb_free_config_descriptor(cfg);
        if (skip) return 1;
    }
    return 0;
}

static int try_switch_to_aoa(libusb_context *ctx) {
    libusb_device **devs = NULL;
    ssize_t cnt = libusb_get_device_list(ctx, &devs);
    if (cnt < 0) return -1;

    int switched = 0;
    for (ssize_t i = 0; i < cnt; i++) {
        struct libusb_device_descriptor desc;
        if (libusb_get_device_descriptor(devs[i], &desc) != 0) continue;
        if (is_aoa_device(desc.idVendor, desc.idProduct)) {
            switched = 1;
            break;
        }
        if (is_bluetooth_or_non_android(devs[i], &desc)) continue;

        libusb_device_handle *h = NULL;
        if (libusb_open(devs[i], &h) != 0) continue;

        uint8_t proto[2] = {0, 0};
        int r = libusb_control_transfer(
            h,
            LIBUSB_ENDPOINT_IN | LIBUSB_REQUEST_TYPE_VENDOR | LIBUSB_RECIPIENT_DEVICE,
            AOA_GET_PROTOCOL,
            0, 0,
            proto, sizeof(proto),
            500
        );

        uint16_t version = (uint16_t)(proto[0] | (proto[1] << 8));
        if (r == 2 && version >= 1) {
            fprintf(stderr, "Dispositivo compatible con AOA v%u encontrado (%04x:%04x). Activando modo accesorio...\n",
                    version, desc.idVendor, desc.idProduct);
            send_aoa_string(h, 0, "UsbScreen");
            send_aoa_string(h, 1, "UsbScreenStream");
            send_aoa_string(h, 2, "Low-Latency USB Screen Stream");
            send_aoa_string(h, 3, "1.0");
            send_aoa_string(h, 4, "https://github.com/usbscreen");
            send_aoa_string(h, 5, "0001");

            libusb_control_transfer(
                h,
                LIBUSB_ENDPOINT_OUT | LIBUSB_REQUEST_TYPE_VENDOR | LIBUSB_RECIPIENT_DEVICE,
                AOA_START,
                0, 0, NULL, 0, 1000
            );
            libusb_close(h);
            switched = 2;
            break;
        }
        libusb_close(h);
    }

    libusb_free_device_list(devs, 1);
    return switched;
}

static libusb_device_handle *open_aoa_device(libusb_context *ctx, uint8_t *out_ep, uint8_t *in_ep) {
    libusb_device **devs = NULL;
    ssize_t cnt = libusb_get_device_list(ctx, &devs);
    if (cnt < 0) return NULL;

    libusb_device_handle *found = NULL;
    for (ssize_t i = 0; i < cnt; i++) {
        struct libusb_device_descriptor desc;
        if (libusb_get_device_descriptor(devs[i], &desc) != 0) continue;
        if (!is_aoa_device(desc.idVendor, desc.idProduct)) continue;

        struct libusb_config_descriptor *cfg = NULL;
        if (libusb_get_active_config_descriptor(devs[i], &cfg) != 0) continue;

        for (int iface = 0; iface < cfg->bNumInterfaces; iface++) {
            const struct libusb_interface_descriptor *alt = &cfg->interface[iface].altsetting[0];
            uint8_t ep_out = 0, ep_in = 0;
            for (int e = 0; e < alt->bNumEndpoints; e++) {
                const struct libusb_endpoint_descriptor *ep = &alt->endpoint[e];
                if ((ep->bmAttributes & LIBUSB_TRANSFER_TYPE_MASK) != LIBUSB_TRANSFER_TYPE_BULK) continue;
                if ((ep->bEndpointAddress & LIBUSB_ENDPOINT_DIR_MASK) == LIBUSB_ENDPOINT_OUT) {
                    ep_out = ep->bEndpointAddress;
                } else {
                    ep_in = ep->bEndpointAddress;
                }
            }
            if (ep_out && ep_in) {
                if (libusb_open(devs[i], &found) == 0) {
                    if (libusb_claim_interface(found, alt->bInterfaceNumber) == 0) {
                        *out_ep = ep_out;
                        *in_ep = ep_in;
                        libusb_free_config_descriptor(cfg);
                        libusb_free_device_list(devs, 1);
                        return found;
                    }
                    libusb_close(found);
                    found = NULL;
                }
            }
        }
        libusb_free_config_descriptor(cfg);
    }

    libusb_free_device_list(devs, 1);
    return NULL;
}

static int send_aoa_packet(uint8_t type, const uint8_t *payload, uint32_t len) {
    if (!g_dev || !running) return -1;
    uint8_t hdr[5];
    hdr[0] = type;
    hdr[1] = (uint8_t)(len & 0xFF);
    hdr[2] = (uint8_t)((len >> 8) & 0xFF);
    hdr[3] = (uint8_t)((len >> 16) & 0xFF);
    hdr[4] = (uint8_t)((len >> 24) & 0xFF);

    pthread_mutex_lock(&g_out_lock);
    int transferred = 0;
    int r = libusb_bulk_transfer(g_dev, g_out_ep, hdr, sizeof(hdr), &transferred, 1000);
    if (r != 0 && r != LIBUSB_ERROR_TIMEOUT) {
        pthread_mutex_unlock(&g_out_lock);
        return -1;
    }

    uint32_t offset = 0;
    while (offset < len && running) {
        int chunk = 0;
        r = libusb_bulk_transfer(g_dev, g_out_ep, (unsigned char *)(payload + offset), (int)(len - offset), &chunk, 1000);
        if (r == 0 || r == LIBUSB_ERROR_TIMEOUT) {
            offset += (uint32_t)chunk;
        } else {
            pthread_mutex_unlock(&g_out_lock);
            return -1;
        }
    }
    pthread_mutex_unlock(&g_out_lock);
    return 0;
}

static int connect_local_tcp(int port) {
    int s = socket(AF_INET, SOCK_STREAM, 0);
    if (s < 0) return -1;
    int nodelay = 1;
    setsockopt(s, IPPROTO_TCP, TCP_NODELAY, &nodelay, sizeof(nodelay));

    struct sockaddr_in addr;
    memset(&addr, 0, sizeof(addr));
    addr.sin_family = AF_INET;
    addr.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    addr.sin_port = htons((uint16_t)port);
    if (connect(s, (struct sockaddr *)&addr, sizeof(addr)) < 0) {
        close(s);
        return -1;
    }
    return s;
}

static void *audio_worker(void *arg) {
    (void)arg;
    uint8_t buf[1920];
    while (running && g_audio_active) {
        int sock = connect_local_tcp(5002);
        if (sock < 0) {
            usleep(200000);
            continue;
        }
        while (running && g_audio_active) {
            ssize_t n = recv(sock, buf, sizeof(buf), 0);
            if (n <= 0) break;
            if (send_aoa_packet(PKT_AUDIO, buf, (uint32_t)n) < 0) break;
        }
        close(sock);
    }
    return NULL;
}

static void set_audio_enabled(int enabled) {
    if (enabled && !g_audio_active) {
        g_audio_active = 1;
        if (pthread_create(&g_audio_tid, NULL, audio_worker, NULL) == 0) {
            g_audio_thread_started = 1;
        }
    } else if (!enabled && g_audio_active) {
        g_audio_active = 0;
        if (g_audio_thread_started) {
            pthread_join(g_audio_tid, NULL);
            g_audio_thread_started = 0;
        }
    }
}

static void *ctrl_reader_worker(void *arg) {
    (void)arg;
    uint8_t buf[4096];
    while (running) {
        int sock = connect_local_tcp(5001);
        if (sock < 0) {
            usleep(300000);
            continue;
        }
        pthread_mutex_lock(&g_ctrl_lock);
        g_ctrl_sock = sock;
        pthread_mutex_unlock(&g_ctrl_lock);

        while (running) {
            ssize_t n = recv(sock, buf, sizeof(buf), 0);
            if (n <= 0) break;
            send_aoa_packet(PKT_CONTROL, buf, (uint32_t)n);
        }

        pthread_mutex_lock(&g_ctrl_lock);
        if (g_ctrl_sock == sock) g_ctrl_sock = -1;
        pthread_mutex_unlock(&g_ctrl_lock);
        close(sock);
    }
    return NULL;
}

static void handle_aoa_control_payload(const char *data, uint32_t len) {
    char *copy = malloc(len + 1);
    if (!copy) return;
    memcpy(copy, data, len);
    copy[len] = '\0';

    char *start = copy;
    char *nl = NULL;
    while ((nl = strchr(start, '\n')) != NULL) {
        *nl = '\0';
        if (strcmp(start, "AUDIO_ENABLE 1") == 0) {
            set_audio_enabled(1);
        } else if (strcmp(start, "AUDIO_ENABLE 0") == 0) {
            set_audio_enabled(0);
        } else {
            pthread_mutex_lock(&g_ctrl_lock);
            int cs = g_ctrl_sock;
            pthread_mutex_unlock(&g_ctrl_lock);
            if (cs >= 0) {
                char line_buf[512];
                int n = snprintf(line_buf, sizeof(line_buf), "%s\n", start);
                if (n > 0) (void)send(cs, line_buf, (size_t)n, 0);
            }
        }
        start = nl + 1;
    }
    free(copy);
}

static void *aoa_in_worker(void *arg) {
    (void)arg;
    uint8_t *acc = malloc(65536);
    size_t acc_len = 0;
    size_t acc_cap = 65536;
    uint8_t rx[16384];

    while (running && g_dev) {
        int transferred = 0;
        int r = libusb_bulk_transfer(g_dev, g_in_ep, rx, sizeof(rx), &transferred, 500);
        if (r == LIBUSB_ERROR_TIMEOUT) continue;
        if (r != 0) {
            running = 0;
            break;
        }
        if (transferred <= 0) continue;

        if (acc_len + (size_t)transferred > acc_cap) {
            acc_cap = (acc_len + (size_t)transferred) * 2;
            acc = realloc(acc, acc_cap);
        }
        memcpy(acc + acc_len, rx, (size_t)transferred);
        acc_len += (size_t)transferred;

        while (acc_len >= 5) {
            uint8_t type = acc[0];
            uint32_t plen = (uint32_t)acc[1] | ((uint32_t)acc[2] << 8) |
                            ((uint32_t)acc[3] << 16) | ((uint32_t)acc[4] << 24);
            if (plen > 16 * 1024 * 1024) {
                acc_len = 0;
                break;
            }
            if (acc_len < 5 + plen) break;

            if (type == PKT_CONTROL) {
                handle_aoa_control_payload((const char *)(acc + 5), plen);
            }
            size_t rem = acc_len - (5 + plen);
            if (rem > 0) memmove(acc, acc + 5 + plen, rem);
            acc_len = rem;
        }
    }

    free(acc);
    return NULL;
}

int main(void) {
    signal(SIGINT, handle_sig);
    signal(SIGTERM, handle_sig);
    signal(SIGPIPE, SIG_IGN);

    libusb_context *ctx = NULL;
    if (libusb_init(&ctx) != 0) {
        fprintf(stderr, "Error inicializando libusb\n");
        return 1;
    }

    int state = 0;
    while (running) {
        state = try_switch_to_aoa(ctx);
        if (state > 0) break;
        fprintf(stderr, "Esperando dispositivo Android por USB (AOA)...\n");
        usleep(1500000);
    }

    if (!running) {
        libusb_exit(ctx);
        return 0;
    }

    if (state == 2) {
        usleep(1500000);
    }

    for (int retry = 0; retry < 20 && running; retry++) {
        g_dev = open_aoa_device(ctx, &g_out_ep, &g_in_ep);
        if (g_dev) break;
        usleep(300000);
    }

    if (!g_dev) {
        fprintf(stderr, "No se pudo abrir el dispositivo en modo AOA.\n");
        libusb_exit(ctx);
        return 1;
    }

    fprintf(stderr, "Conectado por USB AOA (OUT 0x%02x, IN 0x%02x). Esperando video en 127.0.0.1:5003...\n", g_out_ep, g_in_ep);

    pthread_t ctrl_tid, in_tid;
    pthread_create(&ctrl_tid, NULL, ctrl_reader_worker, NULL);
    pthread_create(&in_tid, NULL, aoa_in_worker, NULL);

    int vsrv = socket(AF_INET, SOCK_STREAM, 0);
    int opt = 1;
    setsockopt(vsrv, SOL_SOCKET, SO_REUSEADDR, &opt, sizeof(opt));
    struct sockaddr_in vaddr;
    memset(&vaddr, 0, sizeof(vaddr));
    vaddr.sin_family = AF_INET;
    vaddr.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    vaddr.sin_port = htons(5003);
    if (bind(vsrv, (struct sockaddr *)&vaddr, sizeof(vaddr)) < 0 || listen(vsrv, 2) < 0) {
        perror("bind/listen video 5003");
        running = 0;
    }

    uint8_t buf[65536];
    while (running) {
        int vcli = accept(vsrv, NULL, NULL);
        if (vcli < 0) continue;
        int nodelay = 1;
        setsockopt(vcli, IPPROTO_TCP, TCP_NODELAY, &nodelay, sizeof(nodelay));
        while (running) {
            ssize_t n = recv(vcli, buf, sizeof(buf), 0);
            if (n <= 0) break;
            if (send_aoa_packet(PKT_VIDEO, buf, (uint32_t)n) < 0) {
                fprintf(stderr, "Desconexión USB en transferencia de video.\n");
                running = 0;
                break;
            }
        }
        close(vcli);
    }
    close(vsrv);

    running = 0;
    set_audio_enabled(0);
    pthread_join(in_tid, NULL);
    pthread_join(ctrl_tid, NULL);

    libusb_release_interface(g_dev, 0);
    libusb_close(g_dev);
    g_dev = NULL;
    libusb_exit(ctx);
    return 0;
}
