# Translation provider privacy warning

Owner direction (2026-10-13): compatible publisher releases remain usable with an explicit privacy/security warning. This replaces the earlier logging-based block for this adapter. Offline Translator 0.8.3–0.8.7 can log message text and translations. Signer verification and on-device processing do not establish how the provider handles plaintext.

The warning is visible before the manual Translate action and beside global/chat automatic controls. Automatic translation starts Off. Earlier preview automatic opt-ins reset once before a renewed choice; language targets and Off preferences survive. White Noise stores no message payload in these platform preferences and keeps its own translation results transient. Missing/incompatible providers are scoped translation failures, not app bootstrap locks.

[The upstream logging fix](https://github.com/DavidVentura/offline-translator/pull/350) tracks the provider behavior. The warning applies to every compatible release.

# Offline Translator Binder contract

The four files in `app/src/main/aidl/dev/davidv/translator/` reproduce only the
interoperability declarations from Offline Translator release 0.8.3, pinned at
[`eb0341f0f0498bb54b11c8cac665e6f740a2a0c1`](https://github.com/DavidVentura/offline-translator/tree/eb0341f0f0498bb54b11c8cac665e6f740a2a0c1/app/src/main/aidl/dev/davidv/translator).
The implementation, translation models and app are separate installations.
These declarations retain GPL-3.0-only attribution; the license is retained at
`third_party/offline-translator/LICENSE`. White Noise uses AGPL-3.0-only.

The adapter pins the documented publisher certificate SHA-256
`2b3806e745d809018a51be58d0635ffc74cc9733439407ab1ed0424a4db3e1fb`
and accepts stable versions 0.8.3 and later by numeric version. The adapter resolves an exported, enabled service within
`dev.davidv.translator`, and binds the explicit component with action
`dev.davidv.translator.ITranslationService`. The bound service must expose the same Binder descriptor.
Package updates invalidate active conversation requests. Newer releases need to preserve the Binder
contract and the known language directions. The declarations, service implementation and
manifest are unchanged between the pinned 0.8.3 source and releases
[0.8.4](https://github.com/DavidVentura/offline-translator/tree/403fa10370bd65d01659b6c9c7ecf6e5b3e98983) and
[0.8.5](https://github.com/DavidVentura/offline-translator/tree/bc7cf607450d18ff44c95233c1605f90b6beb078).
Releases [0.8.6](https://github.com/DavidVentura/offline-translator/tree/8a6707756528b878f6b5cf6e5ffc9b5ed71f315e) and
[0.8.7](https://github.com/DavidVentura/offline-translator/tree/e7716c6859e3d90b8883c667c1a3cfeef407df08)
keep the same Binder declarations and exported service. Their GitHub arm64 APKs
verify against the pinned certificate.
The F-Droid 0.8.5 arm64 APK (version code 302) has SHA256
`e44fc1bf41a284692230a2666ba779808b4e1b810de8a206d933c8832d038000`
and the same verified publisher certificate. The public test certificate in
`app/src/test/resources/translation/offline-translator-public.crt` comes from
the verified 0.8.3 artifact and exercises the real certificate pin.

Open Offline Translator launches the installed app without message text or
language extras. When the app is missing, Install Offline Translator opens the
publisher's Zapstore listing on devices that support its reviewed arm64 APK.
The verified GitHub release is the fallback and provides an ARMv7 APK. Every
translation submission passes signer, minimum-version and explicit-service checks.

The 0.8.3–0.8.5 service looks up explicit languages before awaiting its asynchronous
catalog initialization. An unresolved target silently becomes the engine's default.
The client first submits empty text with empty language codes on the verified
binding and waits for its callback. The service emits that callback after its
language-availability wait, so the subsequent message request resolves the selected
source and target against the loaded catalog. The empty result or expected detection
failure is discarded; other failures stop the request before message text is sent.
Both submissions revalidate the package identity and share the overall deadline.
Starting with 0.8.6, the service loads its catalog during `onCreate`, before binding.
The client sends one request with the selected languages after verifying the package. This path
assumes a newer service also finishes catalog initialization before it exposes the Binder.
Cancellation, service death and package changes retire the callback and binding.

The picker and adapter share the catalog codes from the inspected releases. Requests are checked against
the minimum release for each direction. Later releases use the same known directions. Older releases require an update to
translate from or into Afrikaans, or into Belarusian, Marathi or Urdu. Implicit
device targets use the 0.8.5 target set to keep defaults usable after upgrading
White Noise alone. The API exposes neither the language catalog nor returned-language metadata.
Qualification must use a selected target different from the engine default, with
both explicit and automatically detected source languages and a cold service.

The service takes source text, source language, target language and a callback.
Empty source means automatic detection. Its error parcel contains an enum and
nullable language/message strings. Only enum values become app-owned stable
failure codes; engine error text is discarded. The API has no installed-pack
list, model installation or remote cancellation operation. Cancellation retires
our callback and binding; it cannot stop the engine's native work. The synchronous
Binder submission also cannot be forcibly interrupted by coroutine cancellation.
Do not interpret app deadlines as proof of remote cancellation.

An unavailable target uses the generic engine-error path. The app offers model
management without claiming a dedicated target-model diagnostic. Source and
translated text remain conversation-owned transient state and never enter MDK,
preferences, files, diagnostics or logs.

Real-engine execution with installed packs, Binder compatibility and device
lifecycle behavior still require the candidate qualification recorded in the
manual release guide. Source inspection and fake-provider tests do not certify
those results.

## Perfect Offline Translator Binder contract

Before sending text, White Noise checks the `app.offlinetranslator` package, its pinned signing certificate, the exact service component, the `app.offlinetranslator.aidl.ITranslationService` Binder descriptor, and the v1 protocol. It requires a minimum package version of 1.5.8.

The provider reports installed model availability and supported language codes. White Noise consults both before submitting text and enforces a limit of 8,000 UTF-16 code units. It matches callbacks to request IDs, requests cancellation when possible, and discards provider diagnostic messages.

Download a model inside Perfect Offline Translator.

[AIDL declarations at v1.7.1](https://github.com/wilderko/perfect-offline-translator/tree/8e4d02e1caff1cea8ac2a47ae3a551898a872cca/android/app/src/main/aidl/app/offlinetranslator/aidl)

License: `app/src/main/assets/perfect-offline-translator-license.txt`. The pinned signing certificate from the arm64 v1.7.1 release is in `app/src/test/resources/translation/perfect-translator-public.crt`.
