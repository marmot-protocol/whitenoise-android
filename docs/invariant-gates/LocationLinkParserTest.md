# LocationLinkParserTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/share/LocationLinkParserTest.kt)

## Invariant

Explicit-coordinate HTTPS links from Google Maps, Apple Maps, OpenStreetMap, and Kagi Maps parse locally in linear time with pin-over-viewport precedence, strict range/host validation, prose preservation, and strict bare-link detection while rejecting lookalike hosts, redirect short links, and embedded URLs.

## Owning primitive or boundary

`ui/conversation/share/LocationLinkParser.kt` and `LocationShare.kt`
