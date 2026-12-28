# MediaWorkerDomainTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/media/sandbox/MediaWorkerDomainTest.kt)

## Invariant

A worker generation serves one data-access domain for life, even under concurrency; different domains are admitted in parallel; eviction, crash, deadline, input-cap and idle retirement pass the Binder-death fence before the domain is served again; a request waiting for a worker holds no descriptors; account reset retires every generation.

## Owning primitive or boundary

`media/sandbox/MediaWorkerPool.kt` and `media/sandbox/IsolatedMediaTransport.kt`
