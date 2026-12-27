#pragma once
#include <chrono>
#include <condition_variable>
#include <sys/mman.h>
#include <sys/syscall.h>
#include <linux/memfd.h>

namespace idroid::hostlink {

class SharedFrames {
 public:
  static constexpr uint32_t request = 0x31534b48;
  static constexpr uint32_t release = 0x52534b48;
  static constexpr uint32_t frame = 0x46534b48;
  static constexpr size_t capacity = 1125 * 2436 * 4;
  static constexpr size_t length = capacity * 2;
  std::mutex mutex;
  std::condition_variable available;
  uint32_t pending[2]{};
  bool requested = false;
  bool refresh = false;
  uint32_t serial = 0;
  uint8_t* base = nullptr;

  ~SharedFrames() {
    if (base) munmap(base, length);
  }

  bool connect(int socket) {
    int fd = static_cast<int>(syscall(SYS_memfd_create, "hakios-scanout", MFD_CLOEXEC | MFD_ALLOW_SEALING));
    if (fd < 0) return false;
    if (!ftruncate(fd, length) && !fcntl(fd, F_ADD_SEALS, F_SEAL_SHRINK | F_SEAL_GROW | F_SEAL_SEAL)) {
      void* mapping = mmap(nullptr, length, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
      if (mapping != MAP_FAILED) base = static_cast<uint8_t*>(mapping);
    }
    if (!base) {
      close(fd);
      return false;
    }
    uint32_t header[4] = {request, capacity, 2, 1};
    iovec io{header, sizeof(header)};
    alignas(cmsghdr) char control[CMSG_SPACE(sizeof(fd))]{};
    msghdr msg{};
    msg.msg_iov = &io;
    msg.msg_iovlen = 1;
    msg.msg_control = control;
    msg.msg_controllen = sizeof(control);
    auto* c = CMSG_FIRSTHDR(&msg);
    c->cmsg_level = SOL_SOCKET;
    c->cmsg_type = SCM_RIGHTS;
    c->cmsg_len = CMSG_LEN(sizeof(fd));
    memcpy(CMSG_DATA(c), &fd, sizeof(fd));
    ssize_t n;
    do n = sendmsg(socket, &msg, MSG_NOSIGNAL); while (n < 0 && errno == EINTR);
    close(fd);
    return n == sizeof(header);
  }

  void acknowledge(uint32_t seq) {
    std::lock_guard guard(mutex);
    if (!seq || pending[seq & 1] != seq) return;
    pending[seq & 1] = 0;
    available.notify_one();
  }

  void publish() {
    std::lock_guard guard(mutex);
    pending[serial & 1] = serial;
  }

  uint8_t* acquire() {
    if (++serial == 0) ++serial;
    std::unique_lock guard(mutex);
    if (!available.wait_for(guard, std::chrono::milliseconds(500), [&] { return !pending[serial & 1]; }))
      return nullptr;
    return base + (serial & 1) * capacity;
  }
};

}
