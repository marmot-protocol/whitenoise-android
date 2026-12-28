# HostSafetyTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/core/HostSafetyTest.kt)

## Invariant

Every non-public, loopback, special-use, malformed IPv6, or embedded-private IPv4 host literal and resolved address fails closed as unsafe while ordinary public hostnames and global unicast addresses remain allowed.

## Owning primitive or boundary

`core/HostSafety.kt` (`isPrivateOrLoopbackHost`, `isPrivateOrLoopbackAddress`)
