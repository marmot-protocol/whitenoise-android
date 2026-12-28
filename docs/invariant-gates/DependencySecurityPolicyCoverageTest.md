# DependencySecurityPolicyCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/DependencySecurityPolicyCoverageTest.kt)

## Invariant

Guava's security floor stays at or above 33.7.2, and the Gradle floor and CI verifier both treat its `-android` and `-jre` editions as releases: a raised request keeps its edition, and a prerelease of the fix is still refused.

## Owning primitive or boundary

`gradle/dependency-security.json`, `gradle/dependency-security.settings.gradle` and `scripts/verify_dependency_security.py`
