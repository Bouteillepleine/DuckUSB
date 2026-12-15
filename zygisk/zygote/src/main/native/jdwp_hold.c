// Holds the @jdwp-control name adbd's JDWP listener binds: same abstract namespace, same
// SOCK_SEQPACKET type, bound but never listening. Started before adbd, it makes adbd's bind fail
// (adb itself keeps serving), and every connect() to the name reads ECONNREFUSED, which is what
// a device with adbd stopped answers.
#include <errno.h>
#include <stddef.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <unistd.h>

int main(void) {
    static const char name[] = "jdwp-control";
    struct sockaddr_un addr;
    memset(&addr, 0, sizeof(addr));
    addr.sun_family = AF_UNIX;
    memcpy(addr.sun_path + 1, name, sizeof(name) - 1);
    socklen_t len = (socklen_t) (offsetof(struct sockaddr_un, sun_path) + sizeof(name));

    int fd = socket(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC, 0);
    if (fd < 0) return 1;
    if (bind(fd, (struct sockaddr *) &addr, len) < 0) return errno == EADDRINUSE ? 2 : 1;
    for (;;) pause();
}
