package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MessageDraftRevisionFfi
import dev.ipf.marmotkit.RelayEndpointClassificationFfi
import dev.ipf.marmotkit.RelayEndpointPolicyFfi
import java.net.InetAddress

/** Allocates an opaque [MessageDraftRevisionFfi] handle for tests that never dereference native state. */
internal fun miscDraftRevisionStub(): MessageDraftRevisionFfi {
    val unsafeClass = Class.forName("sun.misc.Unsafe")
    val unsafe = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
    return unsafeClass
        .getMethod("allocateInstance", Class::class.java)
        .invoke(unsafe, MessageDraftRevisionFfi::class.java) as MessageDraftRevisionFfi
}

/** Public IPv4 literal constructed from raw bytes so tests never invoke real DNS. */
internal fun miscPublicInetAddress(): InetAddress = InetAddress.getByAddress(byteArrayOf(8, 8, 8, 8))

/** Classifies every relay endpoint as allowed for deterministic DNS-boundary tests. */
internal fun miscAllowEveryRelay(relays: List<String>): List<RelayEndpointClassificationFfi> =
    relays.map { RelayEndpointClassificationFfi(it, it, RelayEndpointPolicyFfi.ALLOWED) }

/** Builds a planned document collection operation for journal and state-transition tests. */
internal fun miscCollectionOperation(
    id: String = "op",
    account: String = "account",
    group: String = "group",
    count: Int = 3,
    itemPrefix: String = "item",
    uriFor: (Int, PlannedCollectionItem) -> String = { index, _ -> "content://p/$index/${"x".repeat(20)}" },
    nowMs: Long = 0L,
): AttachmentCollectionOperation {
    val planned = List(count) { PlannedCollectionItem("$itemPrefix$it", CollectionItemKind.DOCUMENT, 1L) }
    return AttachmentCollectionOperation(
        id = id,
        accountRef = account,
        groupIdHex = group,
        items = planned.mapIndexed { index, item -> CollectionItem(item.id, uriFor(index, item), item.kind) },
        chunks = planAttachmentChunks(id, planned),
        createdAtMs = nowMs,
        updatedAtMs = nowMs,
    )
}
