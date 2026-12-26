package dev.ipf.whitenoise.android.amber

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import dev.ipf.whitenoise.android.translation.certificateHash

/**
 * Per-account NIP-55 signer package and signing-certificate pin store backed by [Nip55.PREFS_FILE].
 *
 * Each account is keyed by its trimmed lowercase pubkey hex (`signer_package_name:<pubkey>` and
 * `signer_certificate_sha256:<pubkey>`). Pre-upgrade legacy global keys are read only as a fallback
 * when no per-account entry exists yet, migrated one-way into per-account entries without allowing
 * a new login or another account to overwrite an existing account's binding, and removed once
 * migrated or when no accounts remain.
 */
@Suppress("TooManyFunctions") // Owns per-account NIP-55 package/certificate persistence, migration, and cleanup.
internal object Nip55SignerBindings {
    private val lock = Any()

    internal fun normalizeAccountPubkey(accountPubkey: String?): String? =
        accountPubkey
            ?.trim()
            ?.lowercase()
            ?.takeIf { it.isNotEmpty() }

    private fun packageKey(pubkey: String): String = "${Nip55.PREFS_KEY_PACKAGE_PREFIX}$pubkey"

    private fun certificateKey(pubkey: String): String = "${Nip55.PREFS_KEY_CERTIFICATE_PREFIX}$pubkey"

    private data class ResolvedBinding(
        val packageName: String,
        val certificatePin: String?,
        val fromLegacy: Boolean,
    )

    private fun prefs(context: Context) = context.getSharedPreferences(Nip55.PREFS_FILE, Context.MODE_PRIVATE)

    private fun resolveLocked(
        context: Context,
        normalizedPubkey: String,
    ): ResolvedBinding? {
        val store = prefs(context)
        val pkgKey = packageKey(normalizedPubkey)
        return if (store.contains(pkgKey)) {
            store.getString(pkgKey, null)?.takeIf { it.isNotEmpty() }?.let { accountPkg ->
                val accountCert = store.getString(certificateKey(normalizedPubkey), null)?.takeIf { it.isNotEmpty() }
                ResolvedBinding(accountPkg, accountCert, fromLegacy = false)
            }
        } else {
            store.getString(Nip55.PREFS_KEY_PACKAGE, null)?.takeIf { it.isNotEmpty() }?.let { legacyPkg ->
                val legacyCert = store.getString(Nip55.PREFS_KEY_CERTIFICATE, null)?.takeIf { it.isNotEmpty() }
                ResolvedBinding(legacyPkg, legacyCert, fromLegacy = true)
            }
        }
    }

    fun savedSignerPackage(
        context: Context,
        accountPubkey: String,
    ): String? {
        val normalized = normalizeAccountPubkey(accountPubkey) ?: return null
        return synchronized(lock) { resolveLocked(context, normalized)?.packageName }
    }

    /** Whether a signer is saved for [accountPubkey] itself, not only inherited from the device-wide preference. */
    fun hasOwnSignerBinding(
        context: Context,
        accountPubkey: String,
    ): Boolean {
        val normalized = normalizeAccountPubkey(accountPubkey) ?: return false
        return synchronized(lock) { resolveLocked(context, normalized)?.fromLegacy == false }
    }

    fun savedSignerCertificate(
        context: Context,
        accountPubkey: String,
    ): String? {
        val normalized = normalizeAccountPubkey(accountPubkey) ?: return null
        return synchronized(lock) { resolveLocked(context, normalized)?.certificatePin }
    }

    fun readSignerCertificatePin(
        context: Context,
        packageName: String,
    ): String? = readSignerCertificates(context, packageName)?.let(::signerCertificatePin)

    fun verifyExpectedSignerCertificate(
        context: Context,
        packageName: String,
        expectedPin: String?,
    ): Boolean {
        val pin = expectedPin?.takeIf { it.isNotEmpty() } ?: return false
        val installed = readSignerCertificates(context, packageName)
        return decideSignerCertificate(pin, installed) != SignerCertificateDecision.Refuse
    }

    fun saveSignerPackage(
        context: Context,
        accountPubkey: String,
        packageName: String,
    ): Boolean {
        val normalized = normalizeAccountPubkey(accountPubkey) ?: return false
        val pin = readSignerCertificatePin(context, packageName)
        return synchronized(lock) {
            if (pin == null) {
                clearAccountKeysLocked(context, normalized)
                false
            } else {
                prefs(context)
                    .edit()
                    .putString(packageKey(normalized), packageName)
                    .putString(certificateKey(normalized), pin)
                    .commit()
            }
        }
    }

    fun clearSignerPackage(
        context: Context,
        accountPubkey: String,
    ) {
        val normalized = normalizeAccountPubkey(accountPubkey) ?: return
        synchronized(lock) { clearAccountKeysLocked(context, normalized) }
    }

    fun clearSignerPackage(
        context: Context,
        accountPubkey: String,
        packageName: String,
    ) {
        val normalized = normalizeAccountPubkey(accountPubkey) ?: return
        synchronized(lock) {
            val resolved = resolveLocked(context, normalized)
            if (resolved?.packageName == packageName) {
                if (resolved.fromLegacy) {
                    clearLegacyKeysLocked(context)
                } else {
                    clearAccountKeysLocked(context, normalized)
                }
            }
        }
    }

    fun clearAllSignerPackages(context: Context) {
        synchronized(lock) {
            val store = prefs(context)
            if (store.all.isEmpty()) return
            check(store.edit().clear().commit()) { "external signer cleanup not saved" }
        }
    }

    fun migrateLegacySignerBindings(
        context: Context,
        accountPubkeys: Collection<String>,
    ) {
        val normalizedAccounts = accountPubkeys.mapNotNull(::normalizeAccountPubkey).distinct()
        synchronized(lock) {
            val store = prefs(context)
            val hasLegacy = store.contains(Nip55.PREFS_KEY_PACKAGE) || store.contains(Nip55.PREFS_KEY_CERTIFICATE)
            if (!hasLegacy) return
            val legacyPkg = store.getString(Nip55.PREFS_KEY_PACKAGE, null)?.takeIf { it.isNotEmpty() }
            val legacyCert = store.getString(Nip55.PREFS_KEY_CERTIFICATE, null)?.takeIf { it.isNotEmpty() }
            val editor = store.edit()
            val unmigrated =
                if (legacyPkg != null) normalizedAccounts.filterNot { store.contains(packageKey(it)) } else emptyList()
            unmigrated.forEach { pubkey ->
                editor.putString(packageKey(pubkey), legacyPkg)
                legacyCert?.let { editor.putString(certificateKey(pubkey), it) }
            }
            editor.remove(Nip55.PREFS_KEY_PACKAGE).remove(Nip55.PREFS_KEY_CERTIFICATE)
            clearedSentinelKeys(store.all).forEach(editor::remove)
            check(editor.commit()) { "legacy external signer migration not saved" }
        }
    }

    fun removeAccountBindings(
        context: Context,
        removeAccount: (String) -> Boolean,
        clearLegacy: Boolean,
    ) {
        synchronized(lock) {
            val store = prefs(context)
            val entries = store.all
            val removedKeys =
                entries.keys.filter { key ->
                    val pubkey = accountPubkeyFromPrefsKey(key)
                    when {
                        pubkey != null -> removeAccount(pubkey)
                        clearLegacy && (key == Nip55.PREFS_KEY_PACKAGE || key == Nip55.PREFS_KEY_CERTIFICATE) -> true
                        else -> false
                    }
                } + if (clearLegacy) clearedSentinelKeys(entries) else emptyList()
            if (removedKeys.isEmpty()) return
            val editor = store.edit()
            removedKeys.distinct().forEach(editor::remove)
            check(editor.commit()) { "external signer cleanup not saved" }
        }
    }

    fun verifySignerCertificate(
        context: Context,
        accountPubkey: String,
        packageName: String,
    ): Boolean {
        val normalized = normalizeAccountPubkey(accountPubkey) ?: return false
        val installed = readSignerCertificates(context, packageName)
        return synchronized(lock) {
            val resolved = resolveLocked(context, normalized)
            if (resolved == null || resolved.packageName != packageName) {
                false
            } else {
                val decision = decideSignerCertificate(resolved.certificatePin, installed)
                applyCertificateDecisionLocked(context, normalized, packageName, resolved, decision)
                decision != SignerCertificateDecision.Refuse
            }
        }
    }

    @Suppress("ReturnCount")
    fun launchMatchesPinnedSigner(
        context: Context,
        accountPubkey: String?,
        packageName: String,
        signingIn: Boolean,
        expectedCertificatePin: String? = null,
    ): Boolean {
        if (!expectedCertificatePin.isNullOrEmpty()) {
            return verifyExpectedSignerCertificate(context, packageName, expectedCertificatePin)
        }
        if (signingIn) return true
        val normalized = normalizeAccountPubkey(accountPubkey) ?: return false
        val installed = readSignerCertificates(context, packageName)
        return synchronized(lock) {
            val resolved = resolveLocked(context, normalized) ?: return false
            val pin = resolved.certificatePin ?: return false
            resolved.packageName == packageName &&
                decideSignerCertificate(pin, installed) != SignerCertificateDecision.Refuse
        }
    }

    private fun applyCertificateDecisionLocked(
        context: Context,
        normalized: String,
        packageName: String,
        resolved: ResolvedBinding,
        decision: SignerCertificateDecision,
    ) {
        when (decision) {
            is SignerCertificateDecision.Pin ->
                pinCertificateLocked(context, normalized, packageName, decision.pin, resolved.fromLegacy)
            SignerCertificateDecision.Trusted ->
                if (resolved.fromLegacy) {
                    pinCertificateLocked(context, normalized, packageName, resolved.certificatePin, clearLegacy = true)
                }
            SignerCertificateDecision.Refuse -> refuseCertificateLocked(context, normalized, packageName)
        }
    }

    private fun pinCertificateLocked(
        context: Context,
        normalized: String,
        packageName: String,
        pin: String?,
        clearLegacy: Boolean,
    ) {
        val store = prefs(context)
        val editor = store.edit().putString(packageKey(normalized), packageName)
        pin?.let { editor.putString(certificateKey(normalized), it) }
        if (clearLegacy) {
            editor.remove(Nip55.PREFS_KEY_PACKAGE).remove(Nip55.PREFS_KEY_CERTIFICATE)
            clearedSentinelKeys(store.all).forEach(editor::remove)
        }
        check(editor.commit()) { "external signer pin update not saved" }
    }

    private fun refuseCertificateLocked(
        context: Context,
        normalized: String,
        packageName: String,
    ) {
        val store = prefs(context)
        val legacyPkg = store.getString(Nip55.PREFS_KEY_PACKAGE, null)
        val legacyMatches = legacyPkg == packageName
        val legacySurvives = !legacyMatches && !legacyPkg.isNullOrEmpty()
        val editor = store.edit().remove(certificateKey(normalized))
        if (legacySurvives) editor.putString(packageKey(normalized), "") else editor.remove(packageKey(normalized))
        if (legacyMatches) {
            editor.remove(Nip55.PREFS_KEY_PACKAGE).remove(Nip55.PREFS_KEY_CERTIFICATE)
            clearedSentinelKeys(store.all).forEach(editor::remove)
        }
        check(editor.commit()) { "external signer pin update not saved" }
    }

    private fun clearedSentinelKeys(entries: Map<String, *>): List<String> =
        entries.entries.mapNotNull { (key, value) ->
            key.takeIf { key.startsWith(Nip55.PREFS_KEY_PACKAGE_PREFIX) && value == "" }
        }

    private fun accountPubkeyFromPrefsKey(key: String): String? =
        when {
            key.startsWith(Nip55.PREFS_KEY_PACKAGE_PREFIX) ->
                key.removePrefix(Nip55.PREFS_KEY_PACKAGE_PREFIX).takeIf { it.isNotEmpty() }
            key.startsWith(Nip55.PREFS_KEY_CERTIFICATE_PREFIX) ->
                key.removePrefix(Nip55.PREFS_KEY_CERTIFICATE_PREFIX).takeIf { it.isNotEmpty() }
            else -> null
        }

    private fun clearAccountKeysLocked(
        context: Context,
        normalizedPubkey: String,
    ) {
        val store = prefs(context)
        val pkgKey = packageKey(normalizedPubkey)
        val certKey = certificateKey(normalizedPubkey)
        val hasLegacy = !store.getString(Nip55.PREFS_KEY_PACKAGE, null).isNullOrEmpty()
        if (!hasLegacy && !store.contains(pkgKey) && !store.contains(certKey)) return
        val editor = store.edit().remove(certKey)
        if (hasLegacy) editor.putString(pkgKey, "") else editor.remove(pkgKey)
        check(editor.commit()) { "external signer cleanup not saved" }
    }

    private fun clearLegacyKeysLocked(context: Context) {
        val store = prefs(context)
        val sentinels = clearedSentinelKeys(store.all)
        val hasLegacy = store.contains(Nip55.PREFS_KEY_PACKAGE) || store.contains(Nip55.PREFS_KEY_CERTIFICATE)
        if (!hasLegacy && sentinels.isEmpty()) return
        val editor =
            store
                .edit()
                .remove(Nip55.PREFS_KEY_PACKAGE)
                .remove(Nip55.PREFS_KEY_CERTIFICATE)
        sentinels.forEach(editor::remove)
        check(editor.commit()) { "legacy external signer cleanup not saved" }
    }

    private fun readSignerCertificates(
        context: Context,
        packageName: String,
    ): SignerCertificates? =
        runCatching {
            val manager = context.packageManager
            val info =
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    manager.getPackageInfo(
                        packageName,
                        PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong()),
                    )
                } else {
                    @Suppress("DEPRECATION")
                    manager.getPackageInfo(packageName, PackageManager.GET_SIGNING_CERTIFICATES)
                }
            val signing = info.signingInfo ?: return@runCatching null
            val current = signing.apkContentsSigners.orEmpty().map { certificateHash(it.toByteArray()) }
            val lineage =
                if (signing.hasMultipleSigners()) {
                    current
                } else {
                    signing.signingCertificateHistory?.map { certificateHash(it.toByteArray()) } ?: current
                }
            SignerCertificates(current, lineage, signing.hasMultipleSigners())
        }.getOrNull()
}
