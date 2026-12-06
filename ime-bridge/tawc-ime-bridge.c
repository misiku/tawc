/*
 * tawc-ime-bridge: forward hardware keys to fcitx5 over its D-Bus input
 * context and return committed text to TAWC.
 *
 * TAWC (the compositor) owns the X11 keyboard focus but has no IME
 * protocol to reach. This helper creates an fcitx5 D-Bus input context
 * (org.fcitx.Fcitx.InputMethod1 / InputContext1), feeds it the keys TAWC
 * receives, and reports back:
 *
 *   - `H` handled: whether fcitx consumed the key (TAWC then skips the
 *     wl_keyboard/X11 path for it)
 *   - `C` commit: UTF-8 text fcitx committed (TAWC types it via XTEST)
 *   - `F` forward: fcitx asked for the key to go to the application
 *
 * Frame format (little endian, same as the aarch64 clients):
 *   type:u8, len:u32, payload[len]
 *   K: keycode:u32 keysym:u32 state:u32 time:u32 release:u8 seq:u32
 *   R: x:i32 y:i32 w:i32 h:i32
 *   G: focused:u8  (FocusIn / FocusOut+Reset for the input context)
 *   H: handled:u8 seq:u32
 *   C: utf-8 text
 *   F: keysym:u32 keycode:u32 state:u32 release:u8
 *
 * Candidate/preedit windows are drawn by fcitx's own X11 UI (classicui).
 */
#define _GNU_SOURCE
#include <dbus/dbus.h>
#include <errno.h>
#include <poll.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <unistd.h>

#define IM_SERVICE "org.fcitx.Fcitx5"
#define IM_PATH "/org/freedesktop/portal/inputmethod"
#define IM_IFACE "org.fcitx.Fcitx.InputMethod1"
#define IC_IFACE "org.fcitx.Fcitx.InputContext1"

static volatile sig_atomic_t running = 1;
static DBusConnection *bus;
static char ic_path[256];
static int client_fd = -1;

static void on_signal(int sig) {
    (void)sig;
    running = 0;
}

static int write_all(int fd, const void *buf, size_t len) {
    const char *p = buf;
    while (len) {
        ssize_t n = write(fd, p, len);
        if (n < 0) {
            if (errno == EINTR)
                continue;
            return -1;
        }
        p += n;
        len -= (size_t)n;
    }
    return 0;
}

static int send_frame(char type, const void *payload, uint32_t len) {
    if (client_fd < 0)
        return -1;
    uint8_t head[5] = { (uint8_t)type,
                        (uint8_t)(len & 0xff),
                        (uint8_t)((len >> 8) & 0xff),
                        (uint8_t)((len >> 16) & 0xff),
                        (uint8_t)((len >> 24) & 0xff) };
    return write_all(client_fd, head, sizeof(head)) < 0 ||
                   (len && write_all(client_fd, payload, len) < 0)
               ? -1
               : 0;
}

static int read_all(int fd, void *buf, size_t len) {
    char *p = buf;
    while (len) {
        ssize_t n = read(fd, p, len);
        if (n <= 0) {
            if (n < 0 && errno == EINTR)
                continue;
            return -1;
        }
        p += n;
        len -= (size_t)n;
    }
    return 0;
}

static int bind_abstract(const char *name) {
    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (fd < 0)
        return -1;
    struct sockaddr_un addr = { .sun_family = AF_UNIX };
    size_t n = strlen(name);
    if (n + 1 > sizeof(addr.sun_path)) {
        close(fd);
        return -1;
    }
    addr.sun_path[0] = '\0';
    memcpy(addr.sun_path + 1, name, n);
    socklen_t len = (socklen_t)(offsetof(struct sockaddr_un, sun_path) + 1 + n);
    if (bind(fd, (struct sockaddr *)&addr, len) < 0 ||
        listen(fd, 1) < 0) {
        close(fd);
        return -1;
    }
    return fd;
}

static int wait_for_service(void) {
    for (int i = 0; i < 200 && running; i++) {
        DBusError err;
        dbus_error_init(&err);
        dbus_bool_t owned = dbus_bus_name_has_owner(bus, IM_SERVICE, &err);
        dbus_error_free(&err);
        if (owned)
            return 0;
        usleep(50000);
    }
    return -1;
}

static int create_input_context(const char *display) {
    DBusMessage *msg = dbus_message_new_method_call(IM_SERVICE, IM_PATH, IM_IFACE,
                                                    "CreateInputContext");
    if (!msg)
        return -1;
    DBusMessageIter it, arr, st;
    dbus_message_iter_init_append(msg, &it);
    dbus_message_iter_open_container(&it, DBUS_TYPE_ARRAY, "(ss)", &arr);
    const char *pairs[][2] = {
        { "program", "tawc" },
        { "display", display },
    };
    for (size_t i = 0; i < sizeof(pairs) / sizeof(pairs[0]); i++) {
        dbus_message_iter_open_container(&arr, DBUS_TYPE_STRUCT, NULL, &st);
        dbus_message_iter_append_basic(&st, DBUS_TYPE_STRING, &pairs[i][0]);
        dbus_message_iter_append_basic(&st, DBUS_TYPE_STRING, &pairs[i][1]);
        dbus_message_iter_close_container(&arr, &st);
    }
    dbus_message_iter_close_container(&it, &arr);

    DBusError err;
    dbus_error_init(&err);
    DBusMessage *reply = dbus_connection_send_with_reply_and_block(bus, msg, 5000, &err);
    dbus_message_unref(msg);
    if (!reply) {
        fprintf(stderr, "CreateInputContext failed: %s\n", err.message ? err.message : "?");
        dbus_error_free(&err);
        return -1;
    }
    const char *path = NULL;
    DBusMessageIter rit;
    if (!dbus_message_iter_init(reply, &rit) ||
        dbus_message_iter_get_arg_type(&rit) != DBUS_TYPE_OBJECT_PATH) {
        dbus_message_unref(reply);
        return -1;
    }
    dbus_message_iter_get_basic(&rit, &path);
    snprintf(ic_path, sizeof(ic_path), "%s", path);
    dbus_message_unref(reply);

    DBusMessage *focus = dbus_message_new_method_call(IM_SERVICE, ic_path, IC_IFACE, "FocusIn");
    if (focus) {
        DBusMessage *r = dbus_connection_send_with_reply_and_block(bus, focus, 2000, &err);
        if (r)
            dbus_message_unref(r);
        else
            dbus_error_free(&err);
        dbus_message_unref(focus);
    }
    fprintf(stderr, "input context %s\n", ic_path);
    return 0;
}

static void set_cursor_rect(int32_t x, int32_t y, int32_t w, int32_t h) {
    DBusMessage *msg = dbus_message_new_method_call(IM_SERVICE, ic_path, IC_IFACE,
                                                    "SetCursorRect");
    if (!msg)
        return;
    dbus_message_append_args(msg, DBUS_TYPE_INT32, &x, DBUS_TYPE_INT32, &y,
                             DBUS_TYPE_INT32, &w, DBUS_TYPE_INT32, &h,
                             DBUS_TYPE_INVALID);
    DBusMessage *r = dbus_connection_send_with_reply_and_block(bus, msg, 1000, NULL);
    if (r)
        dbus_message_unref(r);
    dbus_message_unref(msg);
}

static void focus_call(const char *method) {
    DBusMessage *msg = dbus_message_new_method_call(IM_SERVICE, ic_path, IC_IFACE, method);
    if (!msg)
        return;
    DBusMessage *r = dbus_connection_send_with_reply_and_block(bus, msg, 500, NULL);
    if (r)
        dbus_message_unref(r);
    dbus_message_unref(msg);
}

static int process_key(uint32_t keycode, uint32_t keysym, uint32_t state,
                       uint32_t time, uint8_t release) {
    DBusMessage *msg = dbus_message_new_method_call(IM_SERVICE, ic_path, IC_IFACE,
                                                    "ProcessKeyEvent");
    if (!msg)
        return 0;
    dbus_bool_t rel = release ? TRUE : FALSE;
    dbus_message_append_args(msg, DBUS_TYPE_UINT32, &keysym, DBUS_TYPE_UINT32,
                             &keycode, DBUS_TYPE_UINT32, &state, DBUS_TYPE_BOOLEAN,
                             &rel, DBUS_TYPE_UINT32, &time, DBUS_TYPE_INVALID);
    DBusMessage *reply = dbus_connection_send_with_reply_and_block(bus, msg, 1000, NULL);
    int handled = 0;
    if (reply) {
        dbus_bool_t h = FALSE;
        if (dbus_message_get_args(reply, NULL, DBUS_TYPE_BOOLEAN, &h, DBUS_TYPE_INVALID))
            handled = h ? 1 : 0;
        dbus_message_unref(reply);
    }
    dbus_message_unref(msg);
    return handled;
}

static DBusHandlerResult filter(DBusConnection *conn, DBusMessage *msg, void *data) {
    (void)conn;
    (void)data;
    if (dbus_message_get_type(msg) != DBUS_MESSAGE_TYPE_SIGNAL)
        return DBUS_HANDLER_RESULT_NOT_YET_HANDLED;
    const char *iface = dbus_message_get_interface(msg);
    const char *path = dbus_message_get_path(msg);
    if (!iface || strcmp(iface, IC_IFACE) != 0 || !path || strcmp(path, ic_path) != 0)
        return DBUS_HANDLER_RESULT_NOT_YET_HANDLED;

    if (dbus_message_is_signal(msg, IC_IFACE, "CommitString")) {
        const char *text = NULL;
        if (dbus_message_get_args(msg, NULL, DBUS_TYPE_STRING, &text,
                                  DBUS_TYPE_INVALID) &&
            text) {
            send_frame('C', text, (uint32_t)strlen(text));
        }
        return DBUS_HANDLER_RESULT_HANDLED;
    }
    if (dbus_message_is_signal(msg, IC_IFACE, "ForwardKey")) {
        uint32_t sym = 0, code = 0, state = 0;
        dbus_bool_t rel = FALSE;
        if (dbus_message_get_args(msg, NULL, DBUS_TYPE_UINT32, &sym, DBUS_TYPE_UINT32,
                                  &code, DBUS_TYPE_UINT32, &state, DBUS_TYPE_BOOLEAN,
                                  &rel, DBUS_TYPE_INVALID)) {
            uint8_t payload[13];
            memcpy(payload, &sym, 4);
            memcpy(payload + 4, &code, 4);
            memcpy(payload + 8, &state, 4);
            payload[12] = rel ? 1 : 0;
            send_frame('F', payload, sizeof(payload));
        }
        return DBUS_HANDLER_RESULT_HANDLED;
    }
    return DBUS_HANDLER_RESULT_NOT_YET_HANDLED;
}

static void handle_client_frame(void) {
    uint8_t head[5];
    if (read_all(client_fd, head, sizeof(head)) < 0) {
        running = 0;
        return;
    }
    uint32_t len = (uint32_t)head[1] | ((uint32_t)head[2] << 8) |
                   ((uint32_t)head[3] << 16) | ((uint32_t)head[4] << 24);
    uint8_t payload[1024];
    if (len > sizeof(payload) || read_all(client_fd, payload, len) < 0) {
        running = 0;
        return;
    }
    if (head[0] == 'K' && len == 21) {
        uint32_t keycode, keysym, state, time, seq;
        memcpy(&keycode, payload, 4);
        memcpy(&keysym, payload + 4, 4);
        memcpy(&state, payload + 8, 4);
        memcpy(&time, payload + 12, 4);
        memcpy(&seq, payload + 17, 4);
        int handled = process_key(keycode, keysym, state, time, payload[16]);
        uint8_t h[5] = { (uint8_t)handled, (uint8_t)(seq & 0xff),
                         (uint8_t)((seq >> 8) & 0xff),
                         (uint8_t)((seq >> 16) & 0xff),
                         (uint8_t)((seq >> 24) & 0xff) };
        send_frame('H', h, sizeof(h));
    } else if (head[0] == 'G' && len == 1) {
        if (payload[0]) {
            focus_call("FocusIn");
        } else {
            focus_call("FocusOut");
            focus_call("Reset");
        }
    } else if (head[0] == 'R' && len == 16) {
        int32_t x, y, w, h;
        memcpy(&x, payload, 4);
        memcpy(&y, payload + 4, 4);
        memcpy(&w, payload + 8, 4);
        memcpy(&h, payload + 12, 4);
        set_cursor_rect(x, y, w, h);
    }
}

int main(int argc, char **argv) {
    const char *socket_name = "tawc-ime";
    const char *display = "x11::0";
    for (int i = 1; i < argc; i++) {
        if (strcmp(argv[i], "--socket") == 0 && i + 1 < argc)
            socket_name = argv[++i];
        else if (strcmp(argv[i], "--display") == 0 && i + 1 < argc)
            display = argv[++i];
    }
    signal(SIGINT, on_signal);
    signal(SIGTERM, on_signal);

    DBusError err;
    dbus_error_init(&err);
    bus = dbus_bus_get(DBUS_BUS_SESSION, &err);
    if (!bus) {
        fprintf(stderr, "dbus connect failed: %s\n", err.message ? err.message : "?");
        return 1;
    }
    dbus_connection_set_exit_on_disconnect(bus, FALSE);
    if (wait_for_service() < 0) {
        fprintf(stderr, "fcitx5 did not appear on the bus\n");
        return 1;
    }
    /* fcitx owns its bus name before finishing addon/engine preload. */
    usleep(600000);
    if (create_input_context(display) < 0)
        return 1;
    dbus_connection_add_filter(bus, filter, NULL, NULL);

    int listen_fd = bind_abstract(socket_name);
    if (listen_fd < 0) {
        fprintf(stderr, "cannot bind abstract socket %s\n", socket_name);
        return 1;
    }
    fprintf(stderr, "listening on @%s\n", socket_name);

    while (running) {
        int dbus_fd = -1;
        if (!dbus_connection_get_unix_fd(bus, &dbus_fd))
            dbus_fd = -1;
        /* The client socket must be polled too: polling it with a zero
         * timeout only after some *other* fd wakes the loop delayed every
         * key by up to the 200 ms poll timeout. */
        struct pollfd fds[3] = {
            { .fd = listen_fd, .events = POLLIN },
            { .fd = dbus_fd, .events = POLLIN },
            { .fd = client_fd, .events = POLLIN },
        };
        int nfds = client_fd >= 0 ? 3 : 2;
        int pr = poll(fds, nfds, 200);
        if (pr < 0 && errno != EINTR)
            break;
        if (dbus_fd >= 0)
            dbus_connection_read_write_dispatch(bus, 0);
        if (fds[0].revents & POLLIN) {
            int new_fd = accept4(listen_fd, NULL, NULL, SOCK_CLOEXEC);
            if (new_fd >= 0) {
                if (client_fd >= 0)
                    close(client_fd);
                client_fd = new_fd;
                fprintf(stderr, "client connected\n");
            }
        } else if (client_fd >= 0) {
            if (fds[2].revents & POLLIN)
                handle_client_frame();
            else if (fds[2].revents & (POLLHUP | POLLERR))
                running = 0;
        }
    }
    if (client_fd >= 0)
        close(client_fd);
    close(listen_fd);
    dbus_connection_unref(bus);
    return 0;
}