/*
 * x11-debug-app: small Xlib probe for TAWC's XWayland tests.
 *
 * Commands:
 *   paste-loop    Re-read CLIPBOARD every 250ms, reporting each attempt
 *   copy <text>   Own CLIPBOARD and serve text until killed
 *   window        Keep the window up until killed
 */

#include <X11/Xatom.h>
#include <X11/Xlib.h>
#include <X11/Xlocale.h>
#include <X11/Xutil.h>
#include <errno.h>
#include <locale.h>
#include <poll.h>
#include <signal.h>
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <unistd.h>

#define WIN_W 640
#define WIN_H 240

static int running = 1;

struct atoms {
    Atom clipboard;
    Atom targets;
    Atom utf8_string;
    Atom string;
    Atom text_plain;
    Atom text_plain_utf8;
    Atom tawc_clipboard;
};

struct x11_app {
    Display *dpy;
    Window win;
    struct atoms atoms;
    const char *command;
};

struct command {
    const char *name;
    const char *usage;
    int (*run)(struct x11_app *app, int argc, char **argv);
};

static char *join_args(int argc, char **argv);
static void draw_window(struct x11_app *app);

static void fatal(const char *fmt, ...)
{
    va_list ap;

    fputs("x11-debug-app: fatal: ", stderr);
    va_start(ap, fmt);
    vfprintf(stderr, fmt, ap);
    va_end(ap);
    fputc('\n', stderr);
    fflush(stderr);
    exit(1);
}

static void debug_emit(const char *tag, const char *value)
{
    if (!value || !value[0]) {
        printf("TAWC_DEBUG:%s\n", tag);
        fflush(stdout);
        return;
    }

    printf("TAWC_DEBUG:%s:", tag);
    for (const char *p = value; *p; p++) {
        switch (*p) {
        case '\n': fputs("\\n", stdout); break;
        case '\r': fputs("\\r", stdout); break;
        case '\\': fputs("\\\\", stdout); break;
        default: fputc(*p, stdout); break;
        }
    }
    fputc('\n', stdout);
    fflush(stdout);
}

static unsigned long named_pixel(Display *dpy, int screen, const char *name,
                                 unsigned long fallback)
{
    XColor color;
    XColor exact;
    if (XAllocNamedColor(dpy, DefaultColormap(dpy, screen), name, &color,
                         &exact)) {
        return color.pixel;
    }
    return fallback;
}

static void on_signal(int sig)
{
    (void)sig;
    running = 0;
}

static Atom atom(Display *dpy, const char *name)
{
    Atom value = XInternAtom(dpy, name, False);
    if (value == None)
        fatal("missing atom %s", name);
    return value;
}

static struct atoms intern_atoms(Display *dpy)
{
    return (struct atoms) {
        .clipboard = atom(dpy, "CLIPBOARD"),
        .targets = atom(dpy, "TARGETS"),
        .utf8_string = atom(dpy, "UTF8_STRING"),
        .string = XA_STRING,
        .text_plain = atom(dpy, "text/plain"),
        .text_plain_utf8 = atom(dpy, "text/plain;charset=utf-8"),
        .tawc_clipboard = atom(dpy, "_TAWC_CLIPBOARD_TEXT"),
    };
}

static int wait_x_event(Display *dpy, XEvent *ev, int timeout_ms)
{
    int fd = ConnectionNumber(dpy);
    struct timespec start;
    clock_gettime(CLOCK_MONOTONIC, &start);

    for (;;) {
        while (XPending(dpy) > 0) {
            XNextEvent(dpy, ev);
            return 1;
        }

        struct timespec now;
        clock_gettime(CLOCK_MONOTONIC, &now);
        int elapsed = (int)((now.tv_sec - start.tv_sec) * 1000 +
                            (now.tv_nsec - start.tv_nsec) / 1000000);
        int remaining = timeout_ms - elapsed;
        if (remaining <= 0)
            return 0;

        struct pollfd pfd = {
            .fd = fd,
            .events = POLLIN,
        };
        int pr = poll(&pfd, 1, remaining);
        if (pr < 0 && errno != EINTR)
            fatal("poll X connection failed: %s", strerror(errno));
    }
}

static void pump_x_events(struct x11_app *app, int duration_ms)
{
    struct timespec start;
    clock_gettime(CLOCK_MONOTONIC, &start);

    for (;;) {
        struct timespec now;
        clock_gettime(CLOCK_MONOTONIC, &now);
        int elapsed = (int)((now.tv_sec - start.tv_sec) * 1000 +
                            (now.tv_nsec - start.tv_nsec) / 1000000);
        int remaining = duration_ms - elapsed;
        if (remaining <= 0)
            return;

        XEvent ev;
        if (!wait_x_event(app->dpy, &ev, remaining))
            return;
        if (ev.type == Expose && ev.xexpose.window == app->win)
            draw_window(app);
    }
}

static void draw_window(struct x11_app *app)
{
    Display *dpy = app->dpy;
    Window win = app->win;
    int screen = DefaultScreen(dpy);
    XWindowAttributes attrs;
    int width = WIN_W;
    int height = WIN_H;
    unsigned long bg = named_pixel(dpy, screen, "#17352f",
                                   BlackPixel(dpy, screen));
    unsigned long accent = named_pixel(dpy, screen, "#f0b84d",
                                       WhitePixel(dpy, screen));
    unsigned long white = WhitePixel(dpy, screen);
    GC gc = XCreateGC(dpy, win, 0, NULL);
    if (!gc)
        fatal("XCreateGC failed");
    if (XGetWindowAttributes(dpy, win, &attrs)) {
        width = attrs.width > 0 ? attrs.width : width;
        height = attrs.height > 0 ? attrs.height : height;
    }

    XSetForeground(dpy, gc, bg);
    XFillRectangle(dpy, win, gc, 0, 0, width, height);
    XSetForeground(dpy, gc, accent);
    XFillRectangle(dpy, win, gc, 0, 0, 14, height);
    XDrawRectangle(dpy, win, gc, 8, 8, width - 17, height - 17);
    XSetForeground(dpy, gc, white);
    XDrawString(dpy, win, gc, 40, 58, "x11-debug-app",
                (int)strlen("x11-debug-app"));
    XDrawString(dpy, win, gc, 40, 92, app->command,
                (int)strlen(app->command));
    XFreeGC(dpy, gc);
    XFlush(dpy);
}

static void create_window(struct x11_app *app)
{
    Display *dpy = app->dpy;
    int screen = DefaultScreen(dpy);
    Window root = RootWindow(dpy, screen);
    Window win = XCreateSimpleWindow(dpy, root, 0, 0, WIN_W, WIN_H, 0,
                                     BlackPixel(dpy, screen),
                                     WhitePixel(dpy, screen));
    app->win = win;
    XStoreName(dpy, win, "x11-debug-app");
    XClassHint class_hint = {
        .res_name = "x11-debug-app",
        .res_class = "TawcX11Debug",
    };
    XSetClassHint(dpy, win, &class_hint);
    XSizeHints hints = {
        .flags = PSize,
        .width = WIN_W,
        .height = WIN_H,
    };
    XSetWMNormalHints(dpy, win, &hints);
    long pid = (long)getpid();
    XChangeProperty(dpy, win, atom(dpy, "_NET_WM_PID"), XA_CARDINAL, 32,
                    PropModeReplace, (unsigned char *)&pid, 1);
    XResizeWindow(dpy, win, WIN_W, WIN_H);
    XSelectInput(dpy, win, StructureNotifyMask | PropertyChangeMask |
                           ExposureMask);
    XMapWindow(dpy, win);
    XFlush(dpy);

    for (;;) {
        XEvent ev;
        if (!wait_x_event(dpy, &ev, 10000))
            fatal("timed out waiting for MapNotify");
        if (ev.type == Expose && ev.xexpose.window == win)
            draw_window(app);
        if (ev.type == MapNotify && ev.xmap.window == win)
            break;
    }

    draw_window(app);
    debug_emit("READY", NULL);
}

static int is_text_target(const struct atoms *atoms, Atom target)
{
    return target == atoms->utf8_string ||
           target == atoms->string ||
           target == atoms->text_plain ||
           target == atoms->text_plain_utf8;
}

/* One CLIPBOARD -> UTF8_STRING conversion. Returns the text (caller
 * frees) or NULL when the selection owner refused the request, which is
 * how the compositor answers a client that doesn't hold focus. */
static char *convert_clipboard(struct x11_app *app)
{
    Display *dpy = app->dpy;
    Window win = app->win;
    const struct atoms *atoms = &app->atoms;
    XEvent ev;
    Atom actual_type = None;
    int actual_format = 0;
    unsigned long nitems = 0;
    unsigned long bytes_after = 0;
    unsigned char *data = NULL;

    XConvertSelection(dpy, atoms->clipboard, atoms->utf8_string,
                      atoms->tawc_clipboard, win, CurrentTime);
    XFlush(dpy);

    for (;;) {
        if (!wait_x_event(dpy, &ev, 10000))
            fatal("timed out waiting for SelectionNotify");
        if (ev.type == Expose && ev.xexpose.window == win)
            draw_window(app);
        else if (ev.type == SelectionNotify)
            break;
    }

    if (ev.xselection.property == None)
        return NULL;

    if (XGetWindowProperty(dpy, win, atoms->tawc_clipboard, 0, 1024 * 1024,
                           True, AnyPropertyType, &actual_type,
                           &actual_format, &nitems, &bytes_after,
                           &data) != Success) {
        fatal("XGetWindowProperty failed");
    }
    if (actual_format != 8 || !data)
        fatal("clipboard property had unexpected format %d", actual_format);
    if (bytes_after != 0)
        fatal("clipboard property exceeded test buffer");

    char *text = calloc(nitems + 1, 1);
    if (!text)
        fatal("calloc failed");
    memcpy(text, data, nitems);
    XFree(data);
    return text;
}

/* Poll CLIPBOARD until killed, reporting every attempt as
 * `CLIPBOARD_TRY:ok=<text>` or `CLIPBOARD_TRY:denied`. Lets a test watch
 * one client's access change as focus moves to and from another. */
static int cmd_paste_loop(struct x11_app *app, int argc, char **argv)
{
    (void)argv;
    if (argc != 0)
        fatal("paste-loop takes no arguments");

    while (running) {
        char *text = convert_clipboard(app);
        if (text) {
            char *line = calloc(strlen(text) + sizeof("ok="), 1);
            if (!line)
                fatal("calloc failed");
            strcpy(line, "ok=");
            strcat(line, text);
            debug_emit("CLIPBOARD_TRY", line);
            free(line);
            free(text);
        } else {
            debug_emit("CLIPBOARD_TRY", "denied");
        }
        pump_x_events(app, 250);
    }
    return 0;
}

static void handle_selection_request(Display *dpy, const struct atoms *atoms,
                                     const XSelectionRequestEvent *req,
                                     const char *text)
{
    XSelectionEvent reply = {
        .type = SelectionNotify,
        .display = req->display,
        .requestor = req->requestor,
        .selection = req->selection,
        .target = req->target,
        .property = None,
        .time = req->time,
    };
    Atom property = req->property == None ? req->target : req->property;

    if (req->target == atoms->targets) {
        Atom supported[] = {
            atoms->targets,
            atoms->utf8_string,
            atoms->string,
            atoms->text_plain,
            atoms->text_plain_utf8,
        };
        XChangeProperty(dpy, req->requestor, property, XA_ATOM, 32,
                        PropModeReplace, (unsigned char *)supported,
                        (int)(sizeof(supported) / sizeof(supported[0])));
        reply.property = property;
    } else if (is_text_target(atoms, req->target)) {
        XChangeProperty(dpy, req->requestor, property, req->target, 8,
                        PropModeReplace, (const unsigned char *)text,
                        (int)strlen(text));
        reply.property = property;
        char *name = XGetAtomName(dpy, req->target);
        debug_emit("CLIPBOARD_SEND", name ? name : "");
        if (name)
            XFree(name);
    }

    XSendEvent(dpy, req->requestor, False, 0, (XEvent *)&reply);
    XFlush(dpy);
}

static int cmd_copy(struct x11_app *app, int argc, char **argv)
{
    if (argc < 1)
        fatal("copy requires text");
    Display *dpy = app->dpy;
    Window win = app->win;
    const struct atoms *atoms = &app->atoms;
    char *text = join_args(argc, argv);

    XSetSelectionOwner(dpy, atoms->clipboard, win, CurrentTime);
    XFlush(dpy);
    if (XGetSelectionOwner(dpy, atoms->clipboard) != win)
        fatal("failed to own CLIPBOARD");

    debug_emit("CLIPBOARD_SET", text);
    while (running) {
        XEvent ev;
        if (!wait_x_event(dpy, &ev, 250))
            continue;
        if (ev.type == Expose && ev.xexpose.window == win)
            draw_window(app);
        else if (ev.type == SelectionRequest)
            handle_selection_request(dpy, atoms, &ev.xselectionrequest, text);
        else if (ev.type == SelectionClear)
            running = 0;
    }
    free(text);
    return 0;
}

static int cmd_window(struct x11_app *app, int argc, char **argv)
{
    (void)argv;
    if (argc != 0)
        fatal("window takes no arguments");

    while (running)
        pump_x_events(app, 250);
    return 0;
}

/* Emits the X11 window/screen size and root Xft.dpi for the HiDPI
 * integration test. The window is configured in client pixels, the X
 * screen is the physical output size, and Xft.dpi is 96 * GUI scale. */
static void emit_dpi_state(struct x11_app *app)
{
    Display *dpy = app->dpy;
    int screen = DefaultScreen(dpy);
    XWindowAttributes attrs;
    char buf[128];

    if (XGetWindowAttributes(dpy, app->win, &attrs)) {
        snprintf(buf, sizeof(buf), "%dx%d", attrs.width, attrs.height);
        debug_emit("WINDOW", buf);
    }
    snprintf(buf, sizeof(buf), "%dx%d", DisplayWidth(dpy, screen),
             DisplayHeight(dpy, screen));
    debug_emit("SCREEN", buf);

    const char *res = XResourceManagerString(dpy);
    const char *p = res ? strstr(res, "Xft.dpi:") : NULL;
    if (p) {
        p += strlen("Xft.dpi:");
        while (*p == ' ' || *p == '\t' || *p == '\n')
            p++;
        snprintf(buf, sizeof(buf), "%d", atoi(p));
        debug_emit("XFT_DPI", buf);
    }
}

static int cmd_dpi(struct x11_app *app, int argc, char **argv)
{
    (void)argv;
    if (argc != 0)
        fatal("dpi takes no arguments");

    emit_dpi_state(app);
    int last_w = 0, last_h = 0;
    while (running) {
        XEvent ev;
        if (!wait_x_event(app->dpy, &ev, 250)) {
            /* Xft.dpi may land after the first configure (Xwayland's
             * Ready handler runs after the triggering client connects);
             * keep re-emitting so the test can pick it up. */
            emit_dpi_state(app);
            continue;
        }
        if (ev.type == Expose && ev.xexpose.window == app->win)
            draw_window(app);
        if (ev.type == ConfigureNotify && ev.xconfigure.window == app->win &&
            (ev.xconfigure.width != last_w ||
             ev.xconfigure.height != last_h)) {
            last_w = ev.xconfigure.width;
            last_h = ev.xconfigure.height;
            emit_dpi_state(app);
        }
    }
    return 0;
}

static void input_emit(const char *tag, const char *value)
{
    debug_emit(tag, value);
    /* Launcher-launched tests cannot capture stdout; mirror to a file. */
    const char *path = getenv("TAWC_X11_INPUT_LOG");
    if (!path || !path[0])
        return;
    FILE *f = fopen(path, "a");
    if (!f)
        return;
    fprintf(f, "TAWC_DEBUG:%s", tag);
    if (value && value[0])
        fprintf(f, ":%s", value);
    fputc('\n', f);
    fclose(f);
}

static int window_is_focused(struct x11_app *app)
{
    Window focus;
    int revert;
    XGetInputFocus(app->dpy, &focus, &revert);
    return focus == app->win;
}

static int has_net_wm_state_focused(struct x11_app *app)
{
    Display *dpy = app->dpy;
    Atom state = atom(dpy, "_NET_WM_STATE");
    Atom focused = atom(dpy, "_NET_WM_STATE_FOCUSED");
    Atom type;
    int format;
    unsigned long n = 0, after = 0;
    unsigned char *data = NULL;
    int found = 0;

    if (XGetWindowProperty(dpy, app->win, state, 0, 64, False, XA_ATOM, &type,
                           &format, &n, &after, &data) == Success && data) {
        Atom *atoms = (Atom *)data;
        for (unsigned long i = 0; i < n; i++)
            if (atoms[i] == focused)
                found = 1;
        XFree(data);
    }
    return found;
}

static void emit_focus_state(struct x11_app *app)
{
    char buf[64];
    snprintf(buf, sizeof(buf), "in=%d", window_is_focused(app));
    input_emit("X11_FOCUS", buf);
    input_emit("X11_FOCUSED", has_net_wm_state_focused(app) ? "yes" : "no");
}

/* Reports keyboard/pointer/focus events so integration tests can prove
 * X11 clients receive them. */
static int cmd_input(struct x11_app *app, int argc, char **argv)
{
    (void)argv;
    if (argc != 0)
        fatal("input takes no arguments");

    Display *dpy = app->dpy;
    XSelectInput(dpy, app->win,
                 StructureNotifyMask | PropertyChangeMask | ExposureMask |
                     KeyPressMask | KeyReleaseMask | ButtonPressMask |
                     ButtonReleaseMask | PointerMotionMask | EnterWindowMask |
                     LeaveWindowMask | FocusChangeMask);
    XFlush(dpy);
    emit_focus_state(app);

    while (running) {
        XEvent ev;
        char buf[160];
        if (!wait_x_event(dpy, &ev, 250))
            continue;
        switch (ev.type) {
        case Expose:
            if (ev.xexpose.window == app->win)
                draw_window(app);
            break;
        case KeyPress:
        case KeyRelease: {
            const char *name =
                XKeysymToString(XLookupKeysym(&ev.xkey, 0));
            snprintf(buf, sizeof(buf),
                     "keysym=%s,keycode=%u,state=%s,mods=%u",
                     name ? name : "?", ev.xkey.keycode,
                     ev.type == KeyPress ? "press" : "release",
                     ev.xkey.state);
            input_emit("X11_KEY", buf);
            break;
        }
        case ButtonPress:
        case ButtonRelease:
            snprintf(buf, sizeof(buf), "button=%u,state=%s,x=%d,y=%d",
                     ev.xbutton.button,
                     ev.type == ButtonPress ? "press" : "release",
                     ev.xbutton.x, ev.xbutton.y);
            input_emit("X11_BUTTON", buf);
            break;
        case MotionNotify:
            snprintf(buf, sizeof(buf), "x=%d,y=%d", ev.xmotion.x,
                     ev.xmotion.y);
            input_emit("X11_MOTION", buf);
            break;
        case EnterNotify:
            snprintf(buf, sizeof(buf), "x=%d,y=%d", ev.xcrossing.x,
                     ev.xcrossing.y);
            input_emit("X11_ENTER", buf);
            break;
        case FocusIn:
        case FocusOut:
            emit_focus_state(app);
            break;
        case PropertyNotify:
            if (ev.xproperty.atom == atom(dpy, "_NET_WM_STATE"))
                emit_focus_state(app);
            break;
        }
    }
    return 0;
}

static Window create_aux_window(Display *dpy, int x, int y, int w, int h,
                                Bool override, Atom type, const char *name)
{
    int screen = DefaultScreen(dpy);
    XSetWindowAttributes attrs = {
        .override_redirect = override,
        .background_pixel = WhitePixel(dpy, screen),
        .event_mask = ExposureMask | StructureNotifyMask | FocusChangeMask,
    };
    Window win = XCreateWindow(
        dpy, RootWindow(dpy, screen), x, y, w, h, 0, CopyFromParent,
        InputOutput, CopyFromParent,
        CWOverrideRedirect | CWBackPixel | CWEventMask, &attrs);
    XStoreName(dpy, win, name);
    long pid = (long)getpid();
    XChangeProperty(dpy, win, atom(dpy, "_NET_WM_PID"), XA_CARDINAL, 32,
                    PropModeReplace, (unsigned char *)&pid, 1);
    if (type != None) {
        XChangeProperty(dpy, win, atom(dpy, "_NET_WM_WINDOW_TYPE"), XA_ATOM,
                        32, PropModeReplace, (unsigned char *)&type, 1);
    }
    XMapWindow(dpy, win);
    XClearWindow(dpy, win);
    XFlush(dpy);
    return win;
}

/* Creates auxiliary windows that must ride the main window's host and never
 * spawn an Android task: an override-redirect popup with no transient hint,
 * and a managed window typed TOOLTIP. */
static int cmd_aux(struct x11_app *app, int argc, char **argv)
{
    (void)argv;
    if (argc != 0)
        fatal("aux takes no arguments");

    Display *dpy = app->dpy;
    Atom tooltip = atom(dpy, "_NET_WM_WINDOW_TYPE_TOOLTIP");
    create_aux_window(dpy, 40, 60, 180, 80, True, None,
                      "x11-debug-aux-override");
    create_aux_window(dpy, 120, 160, 200, 100, False, tooltip,
                      "x11-debug-aux-tooltip");

    XSelectInput(dpy, app->win, StructureNotifyMask | PropertyChangeMask |
                                    ExposureMask | FocusChangeMask);

    /* Let both windows paint once so Xwayland commits their wl_surfaces. */
    for (int i = 0; i < 25; i++) {
        XEvent ev;
        while (XPending(dpy)) {
            XNextEvent(dpy, &ev);
            if (ev.type == Expose)
                XClearWindow(dpy, ev.xexpose.window);
        }
        usleep(10000);
    }
    input_emit("X11_AUX", "override");
    input_emit("X11_AUX", "tooltip");
    emit_focus_state(app);

    while (running) {
        XEvent ev;
        if (!wait_x_event(dpy, &ev, 250))
            continue;
        switch (ev.type) {
        case Expose:
            XClearWindow(dpy, ev.xexpose.window);
            if (ev.xexpose.window == app->win)
                draw_window(app);
            break;
        case FocusIn:
        case FocusOut:
            emit_focus_state(app);
            break;
        }
    }
    return 0;
}

/* Encode a keysym as UTF-8 when it denotes a character: Unicode keysyms
 * (0x01000000+cp) or Latin-1. Named keys return 0. */
static int keysym_to_utf8(KeySym ks, char *out, size_t size)
{
    unsigned cp;
    if (ks >= 0x01000000)
        cp = (unsigned)(ks & 0x00ffffffu);
    else if (ks >= 0x20 && ks < 0x100)
        cp = (unsigned)ks;
    else
        return 0;
    char buf[4];
    int n;
    if (cp < 0x80) {
        buf[0] = (char)cp;
        n = 1;
    } else if (cp < 0x800) {
        buf[0] = (char)(0xc0 | (cp >> 6));
        buf[1] = (char)(0x80 | (cp & 0x3f));
        n = 2;
    } else if (cp < 0x10000) {
        buf[0] = (char)(0xe0 | (cp >> 12));
        buf[1] = (char)(0x80 | ((cp >> 6) & 0x3f));
        buf[2] = (char)(0x80 | (cp & 0x3f));
        n = 3;
    } else {
        buf[0] = (char)(0xf0 | (cp >> 18));
        buf[1] = (char)(0x80 | ((cp >> 12) & 0x3f));
        buf[2] = (char)(0x80 | ((cp >> 6) & 0x3f));
        buf[3] = (char)(0x80 | (cp & 0x3f));
        n = 4;
    }
    if ((size_t)n > size)
        return 0;
    memcpy(out, buf, (size_t)n);
    return n;
}

/* XIM text client: opens the X input method named by XMODIFIERS, filters
 * key events through it, and reports committed text (Xutf8LookupString). */
static int cmd_text(struct x11_app *app, int argc, char **argv)
{
    (void)argv;
    if (argc != 0)
        fatal("text takes no arguments");

    Display *dpy = app->dpy;
    setlocale(LC_CTYPE, "");
    int locale_ok = XSupportsLocale();
    if (!locale_ok)
        input_emit("X11_XIM", "unsupported-locale");
    XSetLocaleModifiers("");
    // No XIM server is expected under TAWC (text input goes through the
    // Android IME); report the attempt so tests can see the fallback path.
    XIM im = XOpenIM(dpy, NULL, NULL, NULL);
    input_emit("X11_XIM", im ? "open" : "no-server");
    XIC ic = NULL;
    if (im) {
        ic = XCreateIC(im, XNInputStyle, XIMPreeditNothing | XIMStatusNothing,
                       XNClientWindow, app->win, XNFocusWindow, app->win, NULL);
        if (!ic)
            input_emit("X11_XIM", "no-ic");
    }
    if (ic)
        XSetICFocus(ic);

    XSelectInput(dpy, app->win, KeyPressMask | KeyReleaseMask | FocusChangeMask);
    XFlush(dpy);

    while (running) {
        XEvent ev;
        if (!wait_x_event(dpy, &ev, 250))
            continue;
        // XTEST text injection remaps a scratch keycode per character;
        // Xlib only re-reads the keymap when the client refreshes it.
        if (ev.type == MappingNotify) {
            XRefreshKeyboardMapping(&ev.xmapping);
            continue;
        }
        // XIM delivers its protocol messages as ClientMessage events; they
        // must go through XFilterEvent too, or the IM state machine stalls
        // after the first forwarded key.
        if (ic && XFilterEvent(&ev, app->win)) {
            if (ev.type == KeyPress) {
                char buf[64];
                snprintf(buf, sizeof(buf), "keycode=%u", ev.xkey.keycode);
                input_emit("X11_FILTERED", buf);
            }
            continue;
        }
        if (ev.type == KeyPress || ev.type == KeyRelease) {
            char text[512] = {0};
            int n = 0;
            KeySym ks = NoSymbol;
            Status status = 0;
            if (ic && ev.type == KeyPress) {
                n = Xutf8LookupString(ic, &ev.xkey, text, sizeof(text) - 1,
                                      &ks, &status);
                if (n < 0)
                    n = 0;
                text[n] = 0;
                char fbuf[48];
                snprintf(fbuf, sizeof(fbuf), "status=%d,n=%d", (int)status, n);
                input_emit("X11_FILTER", fbuf);
            }
            // Without an XIM input context there is still a usable path:
            // XTEST-injected text arrives as Unicode keysyms, which we
            // decode directly. Keeps the toolbar/soft-keyboard tests
            // independent of a running XIM server.
            if (n <= 0 && ev.type == KeyPress) {
                ks = XLookupKeysym(&ev.xkey, 0);
                n = keysym_to_utf8(ks, text, sizeof(text) - 1);
                text[n] = 0;
            }
            if (n > 0) {
                char tbuf[576];
                snprintf(tbuf, sizeof(tbuf), "%s,mods=%u", text,
                         ev.xkey.state);
                input_emit("X11_TEXT", tbuf);
            } else if (ev.type == KeyPress) {
                char buf[160];
                const char *name =
                    XKeysymToString(XLookupKeysym(&ev.xkey, 0));
                snprintf(buf, sizeof(buf), "keysym=%s,state=%s,mods=%u",
                         name ? name : "?",
                         ev.type == KeyPress ? "press" : "release",
                         ev.xkey.state);
                input_emit("X11_KEY", buf);
            }
        } else if (ev.type == FocusIn || ev.type == FocusOut) {
            // XIM focus follows the X focus; an IC that was focused before
            // the window is otherwise stays "inactive" in the IM.
            if (ic) {
                if (ev.type == FocusIn)
                    XSetICFocus(ic);
                else
                    XUnsetICFocus(ic);
            }
            emit_focus_state(app);
        }
    }
    if (ic)
        XDestroyIC(ic);
    if (im)
        XCloseIM(im);
    return 0;
}

static char *join_args(int argc, char **argv)
{
    size_t len = 0;
    for (int i = 0; i < argc; i++)
        len += strlen(argv[i]) + 1;

    char *text = calloc(len + 1, 1);
    if (!text)
        fatal("calloc failed");
    for (int i = 0; i < argc; i++) {
        if (i > 0)
            strcat(text, " ");
        strcat(text, argv[i]);
    }
    return text;
}

int main(int argc, char **argv)
{
    if (argc < 2)
        fatal("usage: %s paste-loop|copy <text>|window|dpi|input|aux|text", argv[0]);

    signal(SIGINT, on_signal);
    signal(SIGTERM, on_signal);

    const struct command commands[] = {
        { "paste-loop", "paste-loop", cmd_paste_loop },
        { "copy", "copy <text>", cmd_copy },
        { "window", "window", cmd_window },
        { "dpi", "dpi", cmd_dpi },
        { "input", "input", cmd_input },
        { "aux", "aux", cmd_aux },
        { "text", "text", cmd_text },
    };
    const struct command *cmd = NULL;
    for (size_t i = 0; i < sizeof(commands) / sizeof(commands[0]); i++) {
        if (strcmp(argv[1], commands[i].name) == 0) {
            cmd = &commands[i];
            break;
        }
    }
    if (!cmd)
        fatal("unknown command: %s", argv[1]);

    Display *dpy = XOpenDisplay(NULL);
    if (!dpy)
        fatal("XOpenDisplay failed; DISPLAY=%s", getenv("DISPLAY"));
    struct x11_app app = {
        .dpy = dpy,
        .win = 0,
        .atoms = intern_atoms(dpy),
        .command = cmd->usage,
    };
    create_window(&app);
    int rc = cmd->run(&app, argc - 2, argv + 2);
    XCloseDisplay(dpy);
    return rc;
}
