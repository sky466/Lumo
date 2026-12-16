/*
 * crashcatch.c —— 捕获 native 崩溃信号并把现场写进日志文件。
 *
 * 为什么需要它：播放闪退最可能是 native 层 SIGSEGV（FFmpeg 软解／渲染），
 * 这种崩溃不走 Java 的 UncaughtExceptionHandler，crash.log 里什么都没有。
 * 这里装 sigaction，把 signal、si_code、tid、fault address、PC/LR/SP
 * 拼成一行、单次 write() 写进应用私有目录的日志文件，再恢复默认处理并
 * raise(sig)，让系统同时留下 tombstone。
 *
 * 信号处理里只做 async-signal-safe 的事：固定长度字面量拼装（不用 strlen）、
 * 原子重入闩锁、单次 write。Java 侧在启动播放前会先把 /proc/self/maps 里
 * 各 .so 的加载基址写进日志，于是从 pc 值就能算出落在哪个库的哪个偏移。
 */
#define _GNU_SOURCE 1
#include <jni.h>
#include <signal.h>
#include <fcntl.h>
#include <unistd.h>
#include <string.h>
#include <stdint.h>
#include <sys/syscall.h>
#include <ucontext.h>

static int log_fd = -1;
static int installed = 0;
static char alt_stack[64 * 1024];
static volatile sig_atomic_t in_handler = 0;

/* ---- 行拼装：全部固定长度，不用 strlen ---- */
#define APPEND_LIT(buf, pos, cap, lit) append_mem(buf, pos, cap, lit, sizeof(lit) - 1)

static void append_mem(char *buf, int *pos, int cap, const char *s, int len) {
    int i;
    for (i = 0; i < len && *pos < cap - 1; i++) {
        buf[(*pos)++] = s[i];
    }
}

static void append_hex(char *buf, int *pos, int cap, uintptr_t v) {
    char tmp[20];
    int i = 0;
    int shift;
    int started = 0;
    tmp[i++] = '0';
    tmp[i++] = 'x';
    for (shift = (int) (sizeof(uintptr_t) * 8) - 4; shift >= 0; shift -= 4) {
        int d = (int) ((v >> shift) & 0xF);
        if (d != 0) started = 1;
        if (started || shift == 0) {
            tmp[i++] = (char) (d < 10 ? ('0' + d) : ('a' + d - 10));
        }
    }
    append_mem(buf, pos, cap, tmp, i);
}

static void append_dec(char *buf, int *pos, int cap, long v) {
    char tmp[24];
    int i = 0;
    int neg = 0;
    unsigned long u;
    if (v < 0) {
        neg = 1;
        u = (unsigned long) (-(v + 1)) + 1;
    } else {
        u = (unsigned long) v;
    }
    if (u == 0) tmp[i++] = '0';
    while (u > 0) {
        tmp[i++] = (char) ('0' + (int) (u % 10));
        u /= 10;
    }
    if (neg) append_mem(buf, pos, cap, "-", 1);
    while (i > 0) {
        i--;
        append_mem(buf, pos, cap, &tmp[i], 1);
    }
}

static void handler(int sig, siginfo_t *info, void *ctx) {
    /* 重入闩锁：第二个信号直接交回默认处理，不再拼行 */
    if (__sync_lock_test_and_set(&in_handler, 1)) {
        struct sigaction dfl;
        memset(&dfl, 0, sizeof(dfl));
        dfl.sa_handler = SIG_DFL;
        sigaction(sig, &dfl, NULL);
        raise(sig);
        _exit(128 + sig);
    }

    char buf[512];
    int pos = 0;
    int cap = (int) sizeof(buf);

    APPEND_LIT(buf, &pos, cap, "\n[CRASH] signal=");
    append_dec(buf, &pos, cap, sig);
    APPEND_LIT(buf, &pos, cap, " (");
    switch (sig) {
        case SIGSEGV: APPEND_LIT(buf, &pos, cap, "SIGSEGV"); break;
        case SIGBUS:  APPEND_LIT(buf, &pos, cap, "SIGBUS");  break;
        case SIGILL:  APPEND_LIT(buf, &pos, cap, "SIGILL");  break;
        case SIGFPE:  APPEND_LIT(buf, &pos, cap, "SIGFPE");  break;
        case SIGABRT: APPEND_LIT(buf, &pos, cap, "SIGABRT"); break;
        default:      APPEND_LIT(buf, &pos, cap, "other");   break;
    }
    APPEND_LIT(buf, &pos, cap, ") si_code=");
    append_dec(buf, &pos, cap, info ? (long) info->si_code : 0);
    APPEND_LIT(buf, &pos, cap, " tid=");
#ifdef SYS_gettid
    append_dec(buf, &pos, cap, (long) syscall(SYS_gettid));
#else
    append_dec(buf, &pos, cap, (long) getpid());
#endif
    APPEND_LIT(buf, &pos, cap, " fault_addr=");
    append_hex(buf, &pos, cap, info ? (uintptr_t) info->si_addr : (uintptr_t) 0);
#if defined(__arm__)
    if (ctx) {
        ucontext_t *uc = (ucontext_t *) ctx;
        APPEND_LIT(buf, &pos, cap, " pc=");
        append_hex(buf, &pos, cap, (uintptr_t) uc->uc_mcontext.arm_pc);
        APPEND_LIT(buf, &pos, cap, " lr=");
        append_hex(buf, &pos, cap, (uintptr_t) uc->uc_mcontext.arm_lr);
        APPEND_LIT(buf, &pos, cap, " sp=");
        append_hex(buf, &pos, cap, (uintptr_t) uc->uc_mcontext.arm_sp);
    }
#elif defined(__aarch64__)
    if (ctx) {
        ucontext_t *uc = (ucontext_t *) ctx;
        APPEND_LIT(buf, &pos, cap, " pc=");
        append_hex(buf, &pos, cap, (uintptr_t) uc->uc_mcontext.pc);
        APPEND_LIT(buf, &pos, cap, " lr=");
        append_hex(buf, &pos, cap, (uintptr_t) uc->uc_mcontext.regs[30]);
        APPEND_LIT(buf, &pos, cap, " sp=");
        append_hex(buf, &pos, cap, (uintptr_t) uc->uc_mcontext.sp);
    }
#endif
    APPEND_LIT(buf, &pos, cap, "\n");

    if (log_fd >= 0 && pos > 0) {
        ssize_t r = write(log_fd, buf, (size_t) pos);
        (void) r;
    }

    /* 交回默认处理并重新 raise，让系统留下 tombstone */
    {
        struct sigaction dfl;
        memset(&dfl, 0, sizeof(dfl));
        dfl.sa_handler = SIG_DFL;
        sigaction(sig, &dfl, NULL);
    }
    raise(sig);
    _exit(128 + sig);
}

static int install_one(int sig, int use_alt_stack) {
    struct sigaction sa;
    memset(&sa, 0, sizeof(sa));
    sa.sa_sigaction = handler;
    sa.sa_flags = SA_SIGINFO | (use_alt_stack ? SA_ONSTACK : 0);
    memset(&sa.sa_mask, 0xFF, sizeof(sa.sa_mask)); /* sigfillset 头文件声明 API21+，手动填满 */
    return sigaction(sig, &sa, NULL) == 0;
}

JNIEXPORT jint JNI_OnLoad(JavaVM *vm, void *reserved) {
    (void) vm;
    (void) reserved;
    return JNI_VERSION_1_6;
}

/* 返回 1 = 已装好；0 = 失败（Java 侧可重试） */
JNIEXPORT jint JNICALL
Java_com_letvcast_player_CrashCatcher_nativeInit(JNIEnv *env, jclass clazz, jstring path) {
    (void) clazz;
    if (installed) return 1;
    if (log_fd < 0 && path != NULL) {
        const char *p = (*env)->GetStringUTFChars(env, path, NULL);
        if (p != NULL) {
#ifdef O_CLOEXEC
            log_fd = open(p, O_WRONLY | O_APPEND | O_CREAT | O_CLOEXEC, 0600);
#else
            log_fd = open(p, O_WRONLY | O_APPEND | O_CREAT, 0600);
#endif
            (*env)->ReleaseStringUTFChars(env, path, p);
        }
    }
    if (log_fd < 0) return 0;

    stack_t ss;
    ss.ss_sp = alt_stack;
    ss.ss_size = sizeof(alt_stack);
    ss.ss_flags = 0;
    int use_alt_stack = sigaltstack(&ss, NULL) == 0;

    int ok = 1;
    ok = install_one(SIGSEGV, use_alt_stack) && ok;
    ok = install_one(SIGBUS, use_alt_stack) && ok;
    ok = install_one(SIGILL, use_alt_stack) && ok;
    ok = install_one(SIGFPE, use_alt_stack) && ok;
    ok = install_one(SIGABRT, use_alt_stack) && ok;
    if (!ok) return 0;

    installed = 1;
    {
        static const char msg[] = "[CRASH-CATCH] signal handler installed\n";
        ssize_t r = write(log_fd, msg, sizeof(msg) - 1);
        (void) r;
    }
    return 1;
}
