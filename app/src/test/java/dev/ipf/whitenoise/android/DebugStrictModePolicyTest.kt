package dev.ipf.whitenoise.android

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test

class DebugStrictModePolicyTest {
    @After
    fun resetBridge() {
        RuntimePolicyHooks.resetForTest()
    }

    @Test
    fun runtimeHooksDelegateSlowCallsAndScopedDiskReadExemptions() {
        val events = mutableListOf<String>()
        RuntimePolicyHooks.install(
            object : RuntimePolicyBridge {
                override fun noteSlowCall(operation: String) {
                    events += "slow:$operation"
                }

                override fun <T> allowThreadDiskReads(block: () -> T): T {
                    events += "disk:start"
                    return block().also { events += "disk:end" }
                }
            },
        )

        RuntimePolicyHooks.noteSlowCall("ffi")
        val result = RuntimePolicyHooks.allowThreadDiskReads { "theme" }

        assertEquals("theme", result)
        assertEquals(listOf("slow:ffi", "disk:start", "disk:end"), events)
    }
}
