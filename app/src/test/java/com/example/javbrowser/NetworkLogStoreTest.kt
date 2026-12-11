package com.example.javbrowser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkLogStoreTest {
    @Test fun summarizesEachTransportSeparately() {
        NetworkLogStore.clear()
        try {
            NetworkLogStore.add(NetworkLogEntry(1L, "ech.example", "ECH", true, null, null))
            NetworkLogStore.add(NetworkLogEntry(2L, "h3.example", "Cronet", false, "h3", null))
            NetworkLogStore.add(NetworkLogEntry(3L, "plain.example", "OkHttp", false, null, null))
            NetworkLogStore.add(NetworkLogEntry(4L, "reset.example", "ECH", true, null, "CONNECTION_RESET"))

            val summary = NetworkLogStore.summary()
            assertEquals(1, summary.echSuccess)
            assertEquals(1, summary.cronetSuccess)
            assertEquals(1, summary.okHttpSuccess)
            assertEquals(1, summary.failures)
            assertEquals(4, summary.total)
            assertTrue(NetworkLogStore.formatAll().contains("ECH 成功 1 次"))
        } finally {
            NetworkLogStore.clear()
        }
    }
}
