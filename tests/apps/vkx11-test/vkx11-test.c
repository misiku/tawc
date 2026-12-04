/*
 * SPDX-License-Identifier: Apache-2.0
 *
 * vkx11-test — exercise libhybris's Vulkan XCB/Xlib surface extensions.
 *
 * Default mode: enumerate instance extensions, assert
 * VK_KHR_xcb_surface and VK_KHR_xlib_surface are advertised, create an
 * instance with both, then for each WSI create a mapped X window,
 * vkCreateXcbSurfaceKHR/vkCreateXlibSurfaceKHR, query capabilities and
 * assert currentExtent matches the window geometry, and destroy.
 *
 * `vkx11-test resize <title> <w> <h>` configures the first top-level
 * window whose WM_NAME contains <title> (used by the vkcube resize
 * integration test).
 *
 * Links the distro's libvulkan; at runtime in the rootfs libhybris's
 * libvulkan.so.1 (LD_LIBRARY_PATH=/usr/lib/hybris) answers.
 */

#define VK_USE_PLATFORM_XCB_KHR 1
#define VK_USE_PLATFORM_XLIB_KHR 1

#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include <vulkan/vulkan.h>
#include <vulkan/vulkan_xcb.h>
#include <vulkan/vulkan_xlib.h>

#include <xcb/xcb.h>
#include <X11/Xlib.h>
#include <X11/Xlib-xcb.h>

static int fail(const char *what)
{
    fprintf(stderr, "vkx11-test: FAIL: %s\n", what);
    return 1;
}

static int extension_present(const char *name)
{
    uint32_t n = 0;
    if (vkEnumerateInstanceExtensionProperties(NULL, &n, NULL) != VK_SUCCESS)
        return 0;
    VkExtensionProperties *props = calloc(n ? n : 1, sizeof(*props));
    if (!props)
        return 0;
    if (vkEnumerateInstanceExtensionProperties(NULL, &n, props) != VK_SUCCESS) {
        free(props);
        return 0;
    }
    int found = 0;
    for (uint32_t i = 0; i < n; i++) {
        if (strcmp(props[i].extensionName, name) == 0) {
            found = 1;
            break;
        }
    }
    free(props);
    return found;
}

static VkInstance create_instance(void)
{
    const char *exts[] = {
        VK_KHR_SURFACE_EXTENSION_NAME,
        VK_KHR_XCB_SURFACE_EXTENSION_NAME,
        VK_KHR_XLIB_SURFACE_EXTENSION_NAME,
    };
    VkApplicationInfo app = {
        .sType = VK_STRUCTURE_TYPE_APPLICATION_INFO,
        .pApplicationName = "vkx11-test",
        .applicationVersion = 1,
        .apiVersion = VK_API_VERSION_1_0,
    };
    VkInstanceCreateInfo ci = {
        .sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO,
        .pApplicationInfo = &app,
        .enabledExtensionCount = sizeof(exts) / sizeof(exts[0]),
        .ppEnabledExtensionNames = exts,
    };
    VkInstance inst = VK_NULL_HANDLE;
    VkResult r = vkCreateInstance(&ci, NULL, &inst);
    if (r != VK_SUCCESS) {
        fprintf(stderr, "vkx11-test: vkCreateInstance failed: %d\n", (int)r);
        return VK_NULL_HANDLE;
    }
    return inst;
}

static VkPhysicalDevice first_gpu(VkInstance inst)
{
    uint32_t n = 0;
    if (vkEnumeratePhysicalDevices(inst, &n, NULL) != VK_SUCCESS || n == 0)
        return VK_NULL_HANDLE;
    VkPhysicalDevice *gpus = calloc(n, sizeof(*gpus));
    if (!gpus)
        return VK_NULL_HANDLE;
    if (vkEnumeratePhysicalDevices(inst, &n, gpus) != VK_SUCCESS) {
        free(gpus);
        return VK_NULL_HANDLE;
    }
    VkPhysicalDevice gpu = gpus[0];
    free(gpus);
    return gpu;
}

static int check_caps(VkPhysicalDevice gpu, VkSurfaceKHR surface,
                      unsigned int w, unsigned int h, const char *wsi)
{
    VkSurfaceCapabilitiesKHR caps;
    VkResult r = vkGetPhysicalDeviceSurfaceCapabilitiesKHR(gpu, surface, &caps);
    if (r != VK_SUCCESS) {
        fprintf(stderr, "vkx11-test: %s capabilities failed: %d\n", wsi, (int)r);
        return 1;
    }
    if (caps.currentExtent.width != w || caps.currentExtent.height != h) {
        fprintf(stderr,
                "vkx11-test: %s currentExtent %ux%u != window %ux%u\n", wsi,
                caps.currentExtent.width, caps.currentExtent.height, w, h);
        return 1;
    }
    printf("%s surface ok %ux%u\n", wsi, w, h);
    return 0;
}

static int test_xcb(VkInstance inst, VkPhysicalDevice gpu)
{
    int screen_num = 0;
    xcb_connection_t *conn = xcb_connect(NULL, &screen_num);
    int err = xcb_connection_has_error(conn);
    if (err) {
        xcb_disconnect(conn);
        fprintf(stderr, "vkx11-test: xcb_connect failed: %d\n", err);
        return 1;
    }
    const xcb_setup_t *setup = xcb_get_setup(conn);
    xcb_screen_iterator_t it = xcb_setup_roots_iterator(setup);
    for (int i = 0; i < screen_num && it.rem; i++)
        xcb_screen_next(&it);
    xcb_window_t win = xcb_generate_id(conn);
    const uint32_t values[] = { XCB_EVENT_MASK_STRUCTURE_NOTIFY };
    xcb_create_window(conn, XCB_COPY_FROM_PARENT, win, it.data->root, 0, 0,
                      320, 240, 0, XCB_WINDOW_CLASS_INPUT_OUTPUT,
                      it.data->root_visual, XCB_CW_EVENT_MASK, values);
    xcb_map_window(conn, win);
    xcb_flush(conn);

    VkXcbSurfaceCreateInfoKHR ci = {
        .sType = VK_STRUCTURE_TYPE_XCB_SURFACE_CREATE_INFO_KHR,
        .connection = conn,
        .window = win,
    };
    VkSurfaceKHR surface = VK_NULL_HANDLE;
    VkResult r = vkCreateXcbSurfaceKHR(inst, &ci, NULL, &surface);
    int bad = 0;
    if (r != VK_SUCCESS) {
        fprintf(stderr, "vkx11-test: vkCreateXcbSurfaceKHR failed: %d\n",
                (int)r);
        bad = 1;
    } else {
        /* The compositor resizes a mapped toplevel to the host size and
         * the plugin waits for that configure, so the authoritative size
         * is the window geometry after surface creation, not the 320x240
         * it was created with. */
        unsigned int w = 320, h = 240;
        xcb_get_geometry_reply_t *g =
            xcb_get_geometry_reply(conn, xcb_get_geometry(conn, win), NULL);
        if (g) {
            w = g->width;
            h = g->height;
            free(g);
        }
        bad = check_caps(gpu, surface, w, h, "xcb");
        vkDestroySurfaceKHR(inst, surface, NULL);
    }
    xcb_destroy_window(conn, win);
    xcb_flush(conn);
    xcb_disconnect(conn);
    return bad;
}

static int test_xlib(VkInstance inst, VkPhysicalDevice gpu)
{
    Display *dpy = XOpenDisplay(NULL);
    if (!dpy) {
        fprintf(stderr, "vkx11-test: XOpenDisplay failed\n");
        return 1;
    }
    int screen = DefaultScreen(dpy);
    Window win = XCreateSimpleWindow(dpy, RootWindow(dpy, screen), 0, 0,
                                     320, 240, 0,
                                     BlackPixel(dpy, screen),
                                     WhitePixel(dpy, screen));
    XMapWindow(dpy, win);
    XFlush(dpy);

    VkXlibSurfaceCreateInfoKHR ci = {
        .sType = VK_STRUCTURE_TYPE_XLIB_SURFACE_CREATE_INFO_KHR,
        .dpy = dpy,
        .window = win,
    };
    VkSurfaceKHR surface = VK_NULL_HANDLE;
    VkResult r = vkCreateXlibSurfaceKHR(inst, &ci, NULL, &surface);
    int bad = 0;
    if (r != VK_SUCCESS) {
        fprintf(stderr, "vkx11-test: vkCreateXlibSurfaceKHR failed: %d\n",
                (int)r);
        bad = 1;
    } else {
        /* Same as xcb: the WM may have resized the mapped window to the
         * host size before the surface was created. */
        unsigned int w = 320, h = 240;
        XWindowAttributes attrs;
        if (XGetWindowAttributes(dpy, win, &attrs)) {
            w = (unsigned int)attrs.width;
            h = (unsigned int)attrs.height;
        }
        bad = check_caps(gpu, surface, w, h, "xlib");
        vkDestroySurfaceKHR(inst, surface, NULL);
    }
    XDestroyWindow(dpy, win);
    XCloseDisplay(dpy);
    return bad;
}

/* Find a top-level window whose WM_NAME contains `title`, configure it
 * to w x h, flush. Returns 1 on success. */
static int resize_window(const char *title, unsigned int w, unsigned int h)
{
    int screen_num = 0;
    xcb_connection_t *conn = xcb_connect(NULL, &screen_num);
    if (xcb_connection_has_error(conn)) {
        xcb_disconnect(conn);
        return 0;
    }
    const xcb_setup_t *setup = xcb_get_setup(conn);
    xcb_screen_iterator_t it = xcb_setup_roots_iterator(setup);
    for (int i = 0; i < screen_num && it.rem; i++)
        xcb_screen_next(&it);

    xcb_query_tree_reply_t *tree =
        xcb_query_tree_reply(conn, xcb_query_tree(conn, it.data->root), NULL);
    int found = 0;
    if (tree && tree->children_len > 0) {
        xcb_window_t *children = xcb_query_tree_children(tree);
        for (int i = 0; i < tree->children_len && !found; i++) {
            xcb_get_property_reply_t *p = xcb_get_property_reply(
                conn,
                xcb_get_property(conn, 0, children[i], XCB_ATOM_WM_NAME,
                                 XCB_ATOM_STRING, 0, 256),
                NULL);
            if (!p)
                continue;
            int len = xcb_get_property_value_length(p);
            const char *name = xcb_get_property_value(p);
            if (len > 0 && name && strstr(name, title)) {
                uint32_t values[] = { w, h };
                xcb_configure_window(conn, children[i],
                                     XCB_CONFIG_WINDOW_WIDTH |
                                         XCB_CONFIG_WINDOW_HEIGHT, values);
                found = 1;
            }
            free(p);
        }
    }
    free(tree);
    xcb_flush(conn);
    xcb_disconnect(conn);
    return found;
}

int main(int argc, char **argv)
{
    if (argc >= 2 && strcmp(argv[1], "resize") == 0) {
        if (argc != 5)
            return fail("usage: vkx11-test resize <title> <w> <h>");
        if (!resize_window(argv[2], (unsigned)atoi(argv[3]),
                           (unsigned)atoi(argv[4])))
            return fail("no matching window");
        printf("resized %s\n", argv[2]);
        return 0;
    }

    int have_xcb = extension_present(VK_KHR_XCB_SURFACE_EXTENSION_NAME);
    int have_xlib = extension_present(VK_KHR_XLIB_SURFACE_EXTENSION_NAME);
    printf("xcb=%d xlib=%d\n", have_xcb, have_xlib);
    if (!have_xcb || !have_xlib)
        return fail("X11 surface extensions not advertised");

    VkInstance inst = create_instance();
    if (inst == VK_NULL_HANDLE)
        return fail("no instance");
    VkPhysicalDevice gpu = first_gpu(inst);
    if (gpu == VK_NULL_HANDLE) {
        vkDestroyInstance(inst, NULL);
        return fail("no physical device");
    }

    int bad = test_xcb(inst, gpu) | test_xlib(inst, gpu);
    vkDestroyInstance(inst, NULL);
    if (bad)
        return 1;
    printf("vkx11-test: ok\n");
    return 0;
}
