/*
 * SaggaOS — Lightweight Android ARM64 Pseudoterminal (PTY) JNI Bridge
 * Inspired by termux/termux-app (termux-exec / termux.c)
 * License: LGPL-2.1 (see LICENSE in repository root)
 */

#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <signal.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/wait.h>
#include <termios.h>
#include <unistd.h>

static char **to_c_string_array(JNIEnv *env, jobjectArray jarr) {
    jsize len = jarr ? (*env)->GetArrayLength(env, jarr) : 0;
    char **out = (char **) calloc((size_t) len + 1, sizeof(char *));
    if (!out) return NULL;
    for (jsize i = 0; i < len; i++) {
        jstring jstr = (jstring) (*env)->GetObjectArrayElement(env, jarr, i);
        const char *utf = (*env)->GetStringUTFChars(env, jstr, NULL);
        out[i] = utf ? strdup(utf) : strdup("");
        if (utf) (*env)->ReleaseStringUTFChars(env, jstr, utf);
        (*env)->DeleteLocalRef(env, jstr);
    }
    out[len] = NULL;
    return out;
}

static void free_c_string_array(char **arr) {
    if (!arr) return;
    for (size_t i = 0; arr[i] != NULL; i++) {
        free(arr[i]);
    }
    free(arr);
}

JNIEXPORT jintArray JNICALL
Java_com_saggaos_app_terminal_SaggaPtyNative_createSubprocess(
        JNIEnv *env,
        jobject thiz,
        jstring jcmd,
        jstring jcwd,
        jobjectArray jargs,
        jobjectArray jenvp,
        jint rows,
        jint cols) {
    (void) thiz;

    int ptm = open("/dev/ptmx", O_RDWR | O_CLOEXEC);
    if (ptm < 0) return NULL;

    if (grantpt(ptm) != 0 || unlockpt(ptm) != 0) {
        close(ptm);
        return NULL;
    }

    char devname[128];
    if (ptsname_r(ptm, devname, sizeof(devname)) != 0) {
        close(ptm);
        return NULL;
    }

    // Enable UTF-8 mode on master PTY
    struct termios tios;
    if (tcgetattr(ptm, &tios) == 0) {
        tios.c_iflag |= IUTF8;
        tcsetattr(ptm, TCSANOW, &tios);
    }

    struct winsize sz = {
            .ws_row = (unsigned short) (rows > 0 ? rows : 24),
            .ws_col = (unsigned short) (cols > 0 ? cols : 80),
            .ws_xpixel = 0,
            .ws_ypixel = 0
    };
    ioctl(ptm, TIOCSWINSZ, &sz);

    const char *cmd = (*env)->GetStringUTFChars(env, jcmd, NULL);
    const char *cwd = jcwd ? (*env)->GetStringUTFChars(env, jcwd, NULL) : NULL;
    char **argv = to_c_string_array(env, jargs);
    char **envp = to_c_string_array(env, jenvp);

    pid_t pid = fork();
    if (pid < 0) {
        if (cmd) (*env)->ReleaseStringUTFChars(env, jcmd, cmd);
        if (cwd) (*env)->ReleaseStringUTFChars(env, jcwd, cwd);
        free_c_string_array(argv);
        free_c_string_array(envp);
        close(ptm);
        return NULL;
    }

    if (pid == 0) {
        // Child process
        close(ptm);
        setsid();

        int pts = open(devname, O_RDWR);
        if (pts < 0) _exit(126);

        ioctl(pts, TIOCSCTTY, 0);
        dup2(pts, STDIN_FILENO);
        dup2(pts, STDOUT_FILENO);
        dup2(pts, STDERR_FILENO);
        if (pts > STDERR_FILENO) close(pts);

        if (cwd && cwd[0] != '\0') {
            (void) chdir(cwd);
        }

        // Reset default signal handlers
        signal(SIGINT, SIG_DFL);
        signal(SIGQUIT, SIG_DFL);
        signal(SIGPIPE, SIG_DFL);
        signal(SIGCHLD, SIG_DFL);

        execve(cmd, argv, envp);
        _exit(127);
    }

    // Parent process
    if (cmd) (*env)->ReleaseStringUTFChars(env, jcmd, cmd);
    if (cwd) (*env)->ReleaseStringUTFChars(env, jcwd, cwd);
    free_c_string_array(argv);
    free_c_string_array(envp);

    jint result_buf[2] = {(jint) ptm, (jint) pid};
    jintArray result = (*env)->NewIntArray(env, 2);
    if (result) {
        (*env)->SetIntArrayRegion(env, result, 0, 2, result_buf);
    }
    return result;
}

JNIEXPORT void JNICALL
Java_com_saggaos_app_terminal_SaggaPtyNative_setPtyWindowSize(
        JNIEnv *env,
        jobject thiz,
        jint fd,
        jint rows,
        jint cols) {
    (void) env;
    (void) thiz;
    struct winsize sz = {
            .ws_row = (unsigned short) (rows > 0 ? rows : 24),
            .ws_col = (unsigned short) (cols > 0 ? cols : 80),
            .ws_xpixel = 0,
            .ws_ypixel = 0
    };
    ioctl(fd, TIOCSWINSZ, &sz);
}

JNIEXPORT jint JNICALL
Java_com_saggaos_app_terminal_SaggaPtyNative_waitFor(
        JNIEnv *env,
        jobject thiz,
        jint pid) {
    (void) env;
    (void) thiz;
    int status = 0;
    if (waitpid(pid, &status, 0) < 0) return -1;
    if (WIFEXITED(status)) return WEXITSTATUS(status);
    if (WIFSIGNALED(status)) return 128 + WTERMSIG(status);
    return -1;
}

JNIEXPORT void JNICALL
Java_com_saggaos_app_terminal_SaggaPtyNative_closeFd(
        JNIEnv *env,
        jobject thiz,
        jint fd) {
    (void) env;
    (void) thiz;
    if (fd >= 0) close(fd);
}
