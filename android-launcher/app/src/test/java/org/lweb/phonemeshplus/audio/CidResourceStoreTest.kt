package org.lweb.phonemeshplus.audio

import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class CidResourceStoreTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private lateinit var store: CidResourceStore

    @Before fun setUp() {
        context.deleteDatabase(CidResourceStore.DATABASE_NAME)
        store = CidResourceStore(context)
    }

    @After fun tearDown() {
        store.close()
        context.deleteDatabase(CidResourceStore.DATABASE_NAME)
    }

    @Test fun cidIsSha256OfExactBodyBytesAndRoundTrips() {
        val body = "exact immutable resource bytes".toByteArray()
        val cid = store.putByCid(body, 1_700_000_000L)!!
        assertEquals(store.cidFor(body), cid)
        assertArrayEquals(body, store.getVerifiedByCid(cid, 1_700_000_001L))
        assertTrue(store.hasVerifiedCid(cid.uppercase(), 1_700_000_001L))
    }

    @Test fun ridAndCidAreNotInterchangeable() {
        val canonicalUri = "lweb://media.example/voice/notice.ogg"
        val body = "encrypted media body".toByteArray()
        val rid = store.cidFor(canonicalUri.toByteArray(Charsets.UTF_8))
        val cid = store.putByCid(body, 100L)!!
        assertNotEquals(rid, cid)
        assertFalse(store.hasVerifiedCid(rid, 101L))
        assertTrue(store.hasVerifiedCid(cid, 101L))
    }

    @Test fun rejectsMalformedCidAndInvalidWrites() {
        assertNull(store.getVerifiedByCid("not-a-cid", 100L))
        assertNull(store.getVerifiedByCid("a".repeat(63), 100L))
        assertFalse(store.hasVerifiedCid("a".repeat(64), -1L))
        assertNull(store.putByCid(ByteArray(0), 100L))
        assertNull(store.putByCid(ByteArray(CidResourceStore.MAX_BLOB_BYTES + 1), 100L))
        assertNull(store.putByCid(byteArrayOf(1), 100L, 0L))
        assertNull(store.putByCid(byteArrayOf(1), 100L, 604_801L))
        assertNull(store.putByCid(byteArrayOf(1), Long.MAX_VALUE, 1L))
    }

    @Test fun expiresAtSevenDayBoundary() {
        val cid = store.putByCid(byteArrayOf(1, 2, 3), 1_700_000_000L)!!
        assertNotNull(store.getVerifiedByCid(cid, 1_700_604_799L))
        assertNull(store.getVerifiedByCid(cid, 1_700_604_800L))
    }

    @Test fun corruptedBytesFailCidVerification() {
        val body = byteArrayOf(1, 2, 3, 4)
        val cid = store.putByCid(body, 100L)!!
        val corrupt = byteArrayOf(1, 2, 3, 5)
        store.writableDatabase.execSQL(
            "UPDATE cid_blobs SET body_bytes=? WHERE cid_hex=?",
            arrayOf(corrupt, cid)
        )
        assertNull(store.getVerifiedByCid(cid, 101L))
        assertFalse(store.hasVerifiedCid(cid, 101L))
    }
}
