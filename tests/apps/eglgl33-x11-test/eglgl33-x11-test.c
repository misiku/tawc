/*
 * Desktop OpenGL 3.3 core on X11 via EGL: validates the Mesa-Zink
 * X11 EGL platform (Kopper + libhybris vkCreateXcbSurfaceKHR ->
 * TAWC-DRI) with a real GLSL 330 shader triangle, not GLES2.
 *
 *   - XOpenDisplay(:0), XCreateSimpleWindow + XMapWindow
 *   - eglGetPlatformDisplay(EGL_PLATFORM_X11_KHR, dpy)
 *   - EGL_OPENGL_API, 3.3 core context
 *   - GLSL 330 vertex/fragment shaders, draw, eglSwapBuffers loop
 *
 * GL entry points are resolved with eglGetProcAddress, so the binary
 * links only libX11/libEGL (no libGL/libOpenGL dependency).
 *
 * Env:
 *   TAWC_GL33_FRAMES=N   frames to render (default 120)
 *
 * Exit codes:
 *   0  success (prints "eglgl33-x11-test: OK")
 *   1  X11 setup failed
 *   2  EGL display/config/context failed
 *   3  EGL surface / make-current failed
 *   4  GL shader/program setup failed
 *   5  swap loop error
 */

#include <dlfcn.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include <X11/Xlib.h>
#include <X11/Xutil.h>

#include <EGL/egl.h>
#include <EGL/eglext.h>

/* glcorearb.h provides the core-profile types, constants and
 * PFNGL*PROC typedefs without pulling in legacy GL prototypes. */
#include <GL/glcorearb.h>

#define WIN_W 640
#define WIN_H 400

static void die(int code, const char *msg)
{
    fprintf(stderr, "eglgl33-x11-test: %s\n", msg);
    exit(code);
}

static void *get_gl_proc(const char *name)
{
    void *p = (void *)eglGetProcAddress(name);
    if (!p) {
        fprintf(stderr, "eglgl33-x11-test: missing GL entry point %s\n", name);
        exit(4);
    }
    return p;
}

static const char *vs_src =
    "#version 330 core\n"
    "layout(location = 0) in vec2 pos;\n"
    "layout(location = 1) in vec3 col;\n"
    "out vec3 vcol;\n"
    "uniform float a;\n"
    "void main() {\n"
    "  float c = cos(a), s = sin(a);\n"
    "  gl_Position = vec4(mat2(c, s, -s, c) * pos, 0.0, 1.0);\n"
    "  vcol = col;\n"
    "}\n";

static const char *fs_src =
    "#version 330 core\n"
    "in vec3 vcol;\n"
    "out vec4 o;\n"
    "void main() { o = vec4(vcol, 1.0); }\n";

static const float verts[] = {
     0.0f,  0.7f, 1.0f, 0.0f, 0.0f,
    -0.7f, -0.6f, 0.0f, 1.0f, 0.0f,
     0.7f, -0.6f, 0.0f, 0.0f, 1.0f,
};

int main(void)
{
    Display *dpy;
    Window win;
    int screen;
    EGLDisplay edpy;
    EGLConfig cfg = NULL;
    EGLContext ctx;
    EGLSurface esurf;
    EGLint major, minor, n = 0;
    int frames = 120;

    static const EGLint cfg_attrs[] = {
        EGL_SURFACE_TYPE, EGL_WINDOW_BIT,
        EGL_RENDERABLE_TYPE, EGL_OPENGL_BIT,
        EGL_RED_SIZE, 8, EGL_GREEN_SIZE, 8, EGL_BLUE_SIZE, 8,
        EGL_NONE,
    };
    static const EGLint ctx_attrs[] = {
        EGL_CONTEXT_MAJOR_VERSION, 3,
        EGL_CONTEXT_MINOR_VERSION, 3,
        EGL_CONTEXT_OPENGL_PROFILE_MASK, EGL_CONTEXT_OPENGL_CORE_PROFILE_BIT,
        EGL_NONE,
    };

    PFNGLVIEWPORTPROC p_glViewport;
    PFNGLCLEARCOLORPROC p_glClearColor;
    PFNGLCLEARPROC p_glClear;
    PFNGLCREATESHADERPROC p_glCreateShader;
    PFNGLSHADERSOURCEPROC p_glShaderSource;
    PFNGLCOMPILESHADERPROC p_glCompileShader;
    PFNGLGETSHADERIVPROC p_glGetShaderiv;
    PFNGLGETSHADERINFOLOGPROC p_glGetShaderInfoLog;
    PFNGLCREATEPROGRAMPROC p_glCreateProgram;
    PFNGLATTACHSHADERPROC p_glAttachShader;
    PFNGLLINKPROGRAMPROC p_glLinkProgram;
    PFNGLGETPROGRAMIVPROC p_glGetProgramiv;
    PFNGLUSEPROGRAMPROC p_glUseProgram;
    PFNGLGENVERTEXARRAYSPROC p_glGenVertexArrays;
    PFNGLBINDVERTEXARRAYPROC p_glBindVertexArray;
    PFNGLGENBUFFERSPROC p_glGenBuffers;
    PFNGLBINDBUFFERPROC p_glBindBuffer;
    PFNGLBUFFERDATAPROC p_glBufferData;
    PFNGLVERTEXATTRIBPOINTERPROC p_glVertexAttribPointer;
    PFNGLENABLEVERTEXATTRIBARRAYPROC p_glEnableVertexAttribArray;
    PFNGLDRAWARRAYSPROC p_glDrawArrays;
    PFNGLGETSTRINGPROC p_glGetString;
    PFNGLGETUNIFORMLOCATIONPROC p_glGetUniformLocation;
    PFNGLUNIFORM1FPROC p_glUniform1f;

    GLuint vs, fs, prog, vao, vbo;
    GLint ok = 0, ua;
    char log[1024];

    setvbuf(stdout, NULL, _IONBF, 0);

    if (getenv("TAWC_GL33_FRAMES"))
        frames = atoi(getenv("TAWC_GL33_FRAMES"));

    dpy = XOpenDisplay(NULL);
    if (!dpy)
        die(1, "XOpenDisplay failed");

    screen = DefaultScreen(dpy);
    win = XCreateSimpleWindow(dpy, RootWindow(dpy, screen), 0, 0, WIN_W, WIN_H,
                              0, BlackPixel(dpy, screen), BlackPixel(dpy, screen));
    if (!win)
        die(1, "XCreateSimpleWindow failed");
    XStoreName(dpy, win, "eglgl33-x11-test");
    XMapWindow(dpy, win);
    XFlush(dpy);

    edpy = eglGetPlatformDisplay(EGL_PLATFORM_X11_KHR, dpy, NULL);
    if (edpy == EGL_NO_DISPLAY)
        die(2, "eglGetPlatformDisplay(EGL_PLATFORM_X11_KHR) failed");
    if (!eglInitialize(edpy, &major, &minor)) {
        fprintf(stderr, "eglgl33-x11-test: eglInitialize failed 0x%x\n", eglGetError());
        exit(2);
    }
    if (!eglBindAPI(EGL_OPENGL_API))
        die(2, "eglBindAPI(EGL_OPENGL_API) failed");
    if (!eglChooseConfig(edpy, cfg_attrs, &cfg, 1, &n) || !n)
        die(2, "eglChooseConfig found no OpenGL window config");
    ctx = eglCreateContext(edpy, cfg, EGL_NO_CONTEXT, ctx_attrs);
    if (ctx == EGL_NO_CONTEXT) {
        fprintf(stderr, "eglgl33-x11-test: eglCreateContext failed 0x%x\n", eglGetError());
        exit(2);
    }
    esurf = eglCreateWindowSurface(edpy, cfg, (EGLNativeWindowType)win, NULL);
    if (esurf == EGL_NO_SURFACE) {
        fprintf(stderr, "eglgl33-x11-test: eglCreateWindowSurface failed 0x%x\n", eglGetError());
        exit(3);
    }
    if (!eglMakeCurrent(edpy, esurf, esurf, ctx)) {
        fprintf(stderr, "eglgl33-x11-test: eglMakeCurrent failed 0x%x\n", eglGetError());
        exit(3);
    }

    p_glViewport = (PFNGLVIEWPORTPROC)get_gl_proc("glViewport");
    p_glClearColor = (PFNGLCLEARCOLORPROC)get_gl_proc("glClearColor");
    p_glClear = (PFNGLCLEARPROC)get_gl_proc("glClear");
    p_glCreateShader = (PFNGLCREATESHADERPROC)get_gl_proc("glCreateShader");
    p_glShaderSource = (PFNGLSHADERSOURCEPROC)get_gl_proc("glShaderSource");
    p_glCompileShader = (PFNGLCOMPILESHADERPROC)get_gl_proc("glCompileShader");
    p_glGetShaderiv = (PFNGLGETSHADERIVPROC)get_gl_proc("glGetShaderiv");
    p_glGetShaderInfoLog = (PFNGLGETSHADERINFOLOGPROC)get_gl_proc("glGetShaderInfoLog");
    p_glCreateProgram = (PFNGLCREATEPROGRAMPROC)get_gl_proc("glCreateProgram");
    p_glAttachShader = (PFNGLATTACHSHADERPROC)get_gl_proc("glAttachShader");
    p_glLinkProgram = (PFNGLLINKPROGRAMPROC)get_gl_proc("glLinkProgram");
    p_glGetProgramiv = (PFNGLGETPROGRAMIVPROC)get_gl_proc("glGetProgramiv");
    p_glUseProgram = (PFNGLUSEPROGRAMPROC)get_gl_proc("glUseProgram");
    p_glGenVertexArrays = (PFNGLGENVERTEXARRAYSPROC)get_gl_proc("glGenVertexArrays");
    p_glBindVertexArray = (PFNGLBINDVERTEXARRAYPROC)get_gl_proc("glBindVertexArray");
    p_glGenBuffers = (PFNGLGENBUFFERSPROC)get_gl_proc("glGenBuffers");
    p_glBindBuffer = (PFNGLBINDBUFFERPROC)get_gl_proc("glBindBuffer");
    p_glBufferData = (PFNGLBUFFERDATAPROC)get_gl_proc("glBufferData");
    p_glVertexAttribPointer = (PFNGLVERTEXATTRIBPOINTERPROC)get_gl_proc("glVertexAttribPointer");
    p_glEnableVertexAttribArray = (PFNGLENABLEVERTEXATTRIBARRAYPROC)get_gl_proc("glEnableVertexAttribArray");
    p_glDrawArrays = (PFNGLDRAWARRAYSPROC)get_gl_proc("glDrawArrays");
    p_glGetString = (PFNGLGETSTRINGPROC)get_gl_proc("glGetString");
    p_glGetUniformLocation = (PFNGLGETUNIFORMLOCATIONPROC)get_gl_proc("glGetUniformLocation");
    p_glUniform1f = (PFNGLUNIFORM1FPROC)get_gl_proc("glUniform1f");

    printf("EGL_VENDOR=%s\n", (const char *)eglQueryString(edpy, EGL_VENDOR));
    printf("GL_VERSION=%s\n", (const char *)p_glGetString(GL_VERSION));
    printf("GL_RENDERER=%s\n", (const char *)p_glGetString(GL_RENDERER));
    printf("GLSL=%s\n", (const char *)p_glGetString(GL_SHADING_LANGUAGE_VERSION));

    vs = p_glCreateShader(GL_VERTEX_SHADER);
    p_glShaderSource(vs, 1, &vs_src, NULL);
    p_glCompileShader(vs);
    p_glGetShaderiv(vs, GL_COMPILE_STATUS, &ok);
    if (!ok) {
        p_glGetShaderInfoLog(vs, sizeof(log), NULL, log);
        fprintf(stderr, "eglgl33-x11-test: vertex shader: %s\n", log);
        exit(4);
    }
    fs = p_glCreateShader(GL_FRAGMENT_SHADER);
    p_glShaderSource(fs, 1, &fs_src, NULL);
    p_glCompileShader(fs);
    p_glGetShaderiv(fs, GL_COMPILE_STATUS, &ok);
    if (!ok) {
        p_glGetShaderInfoLog(fs, sizeof(log), NULL, log);
        fprintf(stderr, "eglgl33-x11-test: fragment shader: %s\n", log);
        exit(4);
    }
    prog = p_glCreateProgram();
    p_glAttachShader(prog, vs);
    p_glAttachShader(prog, fs);
    p_glLinkProgram(prog);
    p_glGetProgramiv(prog, GL_LINK_STATUS, &ok);
    if (!ok)
        die(4, "program link failed");

    p_glGenVertexArrays(1, &vao);
    p_glBindVertexArray(vao);
    p_glGenBuffers(1, &vbo);
    p_glBindBuffer(GL_ARRAY_BUFFER, vbo);
    p_glBufferData(GL_ARRAY_BUFFER, sizeof(verts), verts, GL_STATIC_DRAW);
    p_glVertexAttribPointer(0, 2, GL_FLOAT, GL_FALSE, 5 * sizeof(float), (void *)0);
    p_glEnableVertexAttribArray(0);
    p_glVertexAttribPointer(1, 3, GL_FLOAT, GL_FALSE, 5 * sizeof(float),
                            (void *)(2 * sizeof(float)));
    p_glEnableVertexAttribArray(1);
    ua = p_glGetUniformLocation(prog, "a");

    for (int i = 0; i < frames; i++) {
        p_glViewport(0, 0, WIN_W, WIN_H);
        p_glClearColor(0.1f, 0.05f, 0.15f, 1.0f);
        p_glClear(GL_COLOR_BUFFER_BIT);
        p_glUseProgram(prog);
        p_glUniform1f(ua, (float)i * 0.05f);
        p_glBindVertexArray(vao);
        p_glDrawArrays(GL_TRIANGLES, 0, 3);
        if (!eglSwapBuffers(edpy, esurf)) {
            fprintf(stderr, "eglgl33-x11-test: eglSwapBuffers failed 0x%x at frame %d\n",
                    eglGetError(), i);
            exit(5);
        }
    }

    printf("frames=%d\n", frames);
    printf("eglgl33-x11-test: OK\n");

    eglMakeCurrent(edpy, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
    eglDestroySurface(edpy, esurf);
    eglDestroyContext(edpy, ctx);
    eglTerminate(edpy);
    XDestroyWindow(dpy, win);
    XCloseDisplay(dpy);
    return 0;
}
