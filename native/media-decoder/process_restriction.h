#pragma once
// Shared by the FFmpeg engine and the codec-free still-image/animation restriction library.
// This filter stacks restrictions on Android's existing filter; it never replaces it.
#include <cerrno>
#include <cstddef>
#include <cstdint>
#include <linux/audit.h>
#include <linux/filter.h>
#include <linux/seccomp.h>
#include <sched.h>
#include <sys/prctl.h>
#include <sys/syscall.h>
#include <unistd.h>
#include "seccomp_filter.h"

static_assert(__BYTE_ORDER__ == __ORDER_LITTLE_ENDIAN__, "media sandbox requires LE syscall arguments");
static_assert(offsetof(seccomp_data, nr) == 0 && offsetof(seccomp_data, arch) == 4 &&
              offsetof(seccomp_data, args) == 16 && sizeof(((seccomp_data*)nullptr)->args[0]) == 8,
              "seccomp syscall data layout changed");
static_assert(__NR_clone == kSandboxClone && __NR_clone3 == kSandboxClone3 &&
              __NR_execve == kSandboxExecve && __NR_execveat == kSandboxExecveat &&
              __NR_seccomp == kSandboxSeccomp, "NDK syscall numbers differ from the emitted filter");
static_assert((BPF_LD | BPF_W | BPF_ABS) == 0x20 && (BPF_JMP | BPF_JEQ | BPF_K) == 0x15 &&
              (BPF_JMP | BPF_JSET | BPF_K) == 0x45 && (BPF_ALU | BPF_AND | BPF_K) == 0x54 &&
              (BPF_RET | BPF_K) == 0x06, "classic BPF instruction encoding changed");
static_assert((CLONE_THREAD | CLONE_VM | CLONE_SIGHAND) == 0x10900, "NDK clone thread mask changed");
static_assert(SECCOMP_FILTER_FLAG_TSYNC == 1 && SECCOMP_SET_MODE_FILTER == 1 &&
              SECCOMP_RET_ALLOW == 0x7fff0000U && SECCOMP_RET_ERRNO == 0x00050000U &&
              SECCOMP_RET_KILL_PROCESS == 0x80000000U && EPERM == 1, "seccomp action ABI changed");
#if defined(__aarch64__)
static_assert(AUDIT_ARCH_AARCH64 == kSandboxAuditArch, "unexpected AArch64 audit architecture");
#elif defined(__arm__)
static_assert(AUDIT_ARCH_ARM == kSandboxAuditArch, "unexpected ARM audit architecture");
#elif defined(__i386__)
static_assert(AUDIT_ARCH_I386 == kSandboxAuditArch, "unexpected x86 audit architecture");
#elif defined(__x86_64__)
static_assert(AUDIT_ARCH_X86_64 == kSandboxAuditArch, "unexpected x86_64 audit architecture");
static_assert(__X32_SYSCALL_BIT == 0x40000000, "x32 syscall marker changed");
#endif
#ifdef __NR_fork
static_assert(__NR_fork == kSandboxFork, "NDK fork number differs from emitted filter");
#else
static_assert(kSandboxFork == -1, "missing NDK fork syscall declaration");
#endif
#ifdef __NR_vfork
static_assert(__NR_vfork == kSandboxVfork, "NDK vfork number differs from emitted filter");
#else
static_assert(kSandboxVfork == -1, "missing NDK vfork syscall declaration");
#endif

/** Install the reviewed seccomp filter for all existing threads; only an exact TSYNC success may admit JNI loading. */
inline bool installMediaProcessFilter() {
    if (prctl(PR_SET_NO_NEW_PRIVS, 1L, 0L, 0L, 0L) != 0) return false;
    sock_fprog program{static_cast<unsigned short>(sizeof(kMediaProcessFilter) / sizeof(sock_filter)),
                       const_cast<sock_filter*>(kMediaProcessFilter)};
    // A positive offending TID is failure too. Never fall back to a thread-local filter.
    return syscall(__NR_seccomp, SECCOMP_SET_MODE_FILTER, SECCOMP_FILTER_FLAG_TSYNC, &program) == 0;
}
