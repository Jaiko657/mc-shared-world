/* Loaded into the Rust server by test_rust_server.py. Once the file $STOP_ARMED
 * exists, it counts the calls that change files, and kills the server just
 * before call number $STOP_AT. It notes each in $STOP_LOG, so that the test
 * knows which files a power cut could have emptied. */
#define _GNU_SOURCE
#include <dlfcn.h>
#include <fcntl.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/types.h>
#include <unistd.h>

static int calls;

static void step(const char *what, const char *path) {
    const char *armed = getenv("STOP_ARMED");
    if (!armed || access(armed, F_OK))
        return;
    int n = __atomic_fetch_add(&calls, 1, __ATOMIC_SEQ_CST);
    if (n == atoi(getenv("STOP_AT")))
        kill(getpid(), SIGKILL);
    if (n > atoi(getenv("STOP_AT")))
        pause();
    char line[4300];
    int size = snprintf(line, sizeof line, "%s %s\n", what, path);
    int log = open(getenv("STOP_LOG"), O_WRONLY | O_APPEND | O_CREAT, 0600);
    if (write(log, line, size) != size)
        abort();
    close(log);
}

#define REAL(name) ((__typeof__(&name))dlsym(RTLD_NEXT, #name))

int rename(const char *from, const char *to) { step("rename", to); return REAL(rename)(from, to); }
int unlink(const char *path) { step("unlink", path); return REAL(unlink)(path); }
void sync(void) { step("sync", ""); REAL(sync)(); }
int fsync(int fd) { step("fsync", ""); return REAL(fsync)(fd); }
int fdatasync(int fd) { step("fdatasync", ""); return REAL(fdatasync)(fd); }
ssize_t pwrite64(int fd, const void *data, size_t size, off64_t at) {
    step("pwrite", "");
    return REAL(pwrite64)(fd, data, size, at);
}
