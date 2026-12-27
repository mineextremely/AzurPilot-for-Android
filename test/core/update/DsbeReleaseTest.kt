package com.azurpilot.ghio.core.manage

import org.junit.Assert.*
import org.junit.Test

class DsbeReleaseTest {
    private val index = """{"package":"com.azurpilot.dsbe","abi":"arm64-v8a","version":"2.1.4+ds.7","code":7,"sha256":"${"a".repeat(64)}","size":128}"""

    @Test fun immutableAsset() {
        val release = DsbeRelease.parse(index, "arm64-v8a")
        assertEquals(7L, release.code)
        assertEquals("${DsbeRelease.BASE}/download/dsbe-7/DSBE-arm64-v8a.apk", release.apk.url)
    }

    @Test fun rejectWrongIdentityAndMetadata() {
        for (bad in listOf(index.replace(".dsbe", ".ghio"), index.replace("ds.7", "ds.8"),
                index.replace("arm64-v8a", "x86_64"), index.replace("aaaa", "x"))) {
            assertThrows(IllegalArgumentException::class.java) { DsbeRelease.parse(bad, "arm64-v8a") }
        }
    }
}
