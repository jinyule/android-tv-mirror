// 给 iOS 15、16 的设备装 App、看镜投自己的日志。
// Xcode 27 的 devicectl 不支持这些系统，这里直接用 macOS 自带的 MobileDevice 框架。
// 它是系统私有框架，只用在开发者自己的电脑上，不进 App。
//
// 用法：legacy_device list
//       legacy_device install <Jingtou.app> [all|ipad|iphone]
//       legacy_device log <秒数>          只打印镜投和它的直播扩展的系统日志
// 退出码：0 成功，1 失败，2 用法不对，3 没有这样的设备。
#include <CoreFoundation/CoreFoundation.h>
#include <dlfcn.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <strings.h>
#include <time.h>

typedef void *Dev;
typedef void *Conn;
typedef struct { Dev dev; unsigned msg; } Note;
typedef int (*Progress)(CFDictionaryRef, void *);

static int (*Connect)(Dev), (*Disconnect)(Dev), (*IsPaired)(Dev), (*Validate)(Dev);
static int (*StartSession)(Dev), (*StopSession)(Dev), (*InterfaceType)(Dev);
static CFTypeRef (*CopyValue)(Dev, CFStringRef, CFStringRef);
static int (*TransferPath)(int, Dev, CFURLRef, CFDictionaryRef, Progress, void *);
static int (*InstallApp)(int, Dev, CFURLRef, CFDictionaryRef, Progress, void *);
static int (*StartService)(Dev, CFStringRef, CFDictionaryRef, Conn *);
static long (*Receive)(Conn, void *, size_t);
static CFStringRef (*ErrorText)(int);
static int (*Subscribe)(void (*)(Note *, void *), unsigned, unsigned, void *, void **);

static Dev found[16];
static int nfound;

static void onDevice(Note *n, void *ctx) {
    (void)ctx;
    if (n->msg == 1 && InterfaceType(n->dev) == 1 && nfound < 16) found[nfound++] = (Dev)CFRetain(n->dev);
}

static int load(void) {
    void *h = dlopen("/System/Library/PrivateFrameworks/MobileDevice.framework/MobileDevice", RTLD_NOW);
    if (!h) h = dlopen("/Library/Apple/System/Library/PrivateFrameworks/MobileDevice.framework/MobileDevice", RTLD_NOW);
    if (!h) return 0;
#define SYM(v, n) if (!(*(void **)&v = dlsym(h, n))) return 0
    SYM(Connect, "AMDeviceConnect"); SYM(Disconnect, "AMDeviceDisconnect");
    SYM(IsPaired, "AMDeviceIsPaired"); SYM(Validate, "AMDeviceValidatePairing");
    SYM(StartSession, "AMDeviceStartSession"); SYM(StopSession, "AMDeviceStopSession");
    SYM(InterfaceType, "AMDeviceGetInterfaceType"); SYM(CopyValue, "AMDeviceCopyValue");
    SYM(TransferPath, "AMDeviceSecureTransferPath"); SYM(InstallApp, "AMDeviceSecureInstallApplication");
    SYM(StartService, "AMDeviceSecureStartService"); SYM(Receive, "AMDServiceConnectionReceive");
    SYM(ErrorText, "AMDCopyErrorText"); SYM(Subscribe, "AMDeviceNotificationSubscribe");
    return 1;
}

static void str(CFTypeRef v, char *out, size_t n) {
    out[0] = 0;
    if (v && CFGetTypeID(v) == CFStringGetTypeID()) CFStringGetCString(v, out, n, kCFStringEncodingUTF8);
}

static int fail(const char *step, int code) {
    char t[256];
    str(ErrorText(code), t, sizeof t);
    printf("  %s失败 0x%x %s\n", step, code, t);
    return 1;
}

static int progress(CFDictionaryRef d, void *ctx) {
    (void)ctx;
    char s[128], e[512];
    str(CFDictionaryGetValue(d, CFSTR("Status")), s, sizeof s);
    str(CFDictionaryGetValue(d, CFSTR("ErrorDescription")), e, sizeof e);
    if (e[0]) printf("  %s %s\n", s, e);
    return 0;
}

static int install(Dev d, CFURLRef url) {
    const void *k[] = {CFSTR("PackageType")}, *v[] = {CFSTR("Developer")};
    CFDictionaryRef opt = CFDictionaryCreate(NULL, k, v, 1, &kCFTypeDictionaryKeyCallBacks, &kCFTypeDictionaryValueCallBacks);
    int r = TransferPath(0, d, url, opt, progress, NULL);
    if (r) return fail("传文件", r);
    r = InstallApp(0, d, url, opt, progress, NULL);
    if (r) return fail("安装", r);
    puts("  装好了");
    return 0;
}

static int logs(Dev d, int seconds) {
    Conn c = NULL;
    int r = StartService(d, CFSTR("com.apple.syslog_relay"), NULL, &c);
    if (r) return fail("打开日志", r);
    // 每条日志以换行加 NUL 结尾，一条里可能有多行；只留镜投自己的。
    static char rec[65536];
    size_t len = 0;
    char buf[8192];
    time_t end = time(NULL) + seconds;
    while (time(NULL) < end) {
        long n = Receive(c, buf, sizeof buf);
        if (n <= 0) break;
        for (long i = 0; i < n; i++) {
            if (buf[i] && len < sizeof rec - 1) { rec[len++] = buf[i]; continue; }
            if (buf[i]) continue;
            rec[len] = 0;
            // 形如「Dec 23 12:00:00 设备名 Jingtou(库)[进程号] <级别>: 正文」，设备名不打印。
            char *p = strstr(rec, " Jingtou");
            char *lv = strstr(rec, "]");
            if (p && lv && p < lv) { char *t = rec; while (*t == '\n') t++; printf("%.15s%s", t, p); fflush(stdout); }
            len = 0;
        }
    }
    return 0;
}

int main(int argc, char **argv) {
    const char *cmd = argc > 1 ? argv[1] : "";
    int isInstall = !strcmp(cmd, "install") && argc > 2, isLog = !strcmp(cmd, "log") && argc > 2;
    if (!isInstall && !isLog && strcmp(cmd, "list")) { puts("用法：list | install <App> [all|ipad|iphone] | log <秒数>"); return 2; }
    const char *kind = isInstall && argc > 3 ? argv[3] : "all";
    if (!load()) { puts("这台 Mac 上没有可用的 MobileDevice 框架"); return 1; }
    void *sub = NULL;
    Subscribe(onDevice, 0, 0, NULL, &sub);
    CFRunLoopRunInMode(kCFRunLoopDefaultMode, 2, false);

    int matched = 0, bad = 0;
    for (int i = 0; i < nfound; i++) {
        Dev d = found[i];
        if (Connect(d)) continue;
        if (!IsPaired(d) || Validate(d)) {
            char m[64];
            str(CopyValue(d, NULL, CFSTR("ProductType")), m, sizeof m);
            printf("%s 还没信任这台电脑，跳过\n", m);
            Disconnect(d);
            continue;
        }
        if (StartSession(d)) { Disconnect(d); continue; }
        char model[64], ver[32];
        str(CopyValue(d, NULL, CFSTR("ProductType")), model, sizeof model);
        str(CopyValue(d, NULL, CFSTR("ProductVersion")), ver, sizeof ver);
        int major = atoi(ver);
        int want = major >= 15 && major < 17 && (!strcmp(kind, "all") || !strncasecmp(model, kind, strlen(kind)));
        if (want) {
            matched = 1;
            CFTypeRef dm = CopyValue(d, CFSTR("com.apple.security.mac.amfi"), CFSTR("DeveloperModeStatus"));
            int off = major >= 16 && dm && CFGetTypeID(dm) == CFBooleanGetTypeID() && !CFBooleanGetValue(dm);
            printf("%s（iOS %s）%s\n", model, ver, off ? "：开发者模式没开，装了也打不开" : "");
            fflush(stdout);
            if (isInstall) {
                CFURLRef url = CFURLCreateFromFileSystemRepresentation(NULL, (const UInt8 *)argv[2], strlen(argv[2]), true);
                CFURLRef abs = CFURLCopyAbsoluteURL(url);
                bad |= install(d, abs);
            } else if (isLog) {
                bad |= logs(d, atoi(argv[2]));
            }
        }
        StopSession(d);
        Disconnect(d);
    }
    return matched ? bad : 3;
}
