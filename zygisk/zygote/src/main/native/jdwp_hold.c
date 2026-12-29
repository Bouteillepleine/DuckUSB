#include <errno.h>
#include <stddef.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <time.h>
#include <unistd.h>

static void nap(long ms) {
    struct timespec ts = { ms / 1000, (ms % 1000) * 1000000L };
    nanosleep(&ts, NULL);
}

int main(void) {
    static const char name[] = "jdwp-control";
    struct sockaddr_un addr;
    memset(&addr, 0, sizeof(addr));
    addr.sun_family = AF_UNIX;
    memcpy(addr.sun_path + 1, name, sizeof(name) - 1);
    socklen_t len = (socklen_t) (offsetof(struct sockaddr_un, sun_path) + sizeof(name));

    int fd = socket(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC, 0);
    if (fd < 0) return 1;
    for (long waited = 0;; ) {
        if (bind(fd, (struct sockaddr *) &addr, len) == 0) break;
        if (errno != EADDRINUSE) return 1;
        long step = waited < 30000 ? 10 : 250;
        nap(step);
        waited += step;
    }
    for (;;) pause();
}
