package org.lweb.phonemeshplus.audio

import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.lweb.phonemeshplus.adapters.MeshSqliteStore
import org.lweb.phonemeshplus.adapters.Rp13HopEngine
import org.lweb.phonemeshplus.adapters.Rp13MnpContract

@RunWith(RobolectricTestRunner::class)
class OpusResourceStoreTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private lateinit var store: OpusResourceStore

    @Before fun setUp() {
        context.deleteDatabase(OpusResourceStore.DATABASE_NAME)
        store = OpusResourceStore(context)
    }

    @After fun tearDown() {
        store.close()
        context.deleteDatabase(OpusResourceStore.DATABASE_NAME)
    }

    private fun validOggOpus(): ByteArray = ByteArray(80).apply {
        this[0] = 0x4f
        this[1] = 0x67
        this[2] = 0x67
        this[3] = 0x53
        "OpusHead".toByteArray(Charsets.US_ASCII).copyInto(this, 28)
    }

    @Test fun savesAndReloadsBlobByVerifiedSha256() {
        val bytes = validOggOpus()
        val hash = store.saveVerifiedOgg(bytes, 1_700_000_000L)!!
        assertEquals(store.sha256Hex(bytes), hash)
        assertArrayEquals(bytes, store.loadVerifiedOgg(hash, 1_700_000_001L))
        assertTrue(store.hasValidResource(hash.uppercase(), 1_700_000_001L))
    }

    @Test fun expiresAtSevenDayBoundaryAndPurges() {
        val hash = store.saveVerifiedOgg(validOggOpus(), 1_700_000_000L)!!
        assertNotNull(store.loadVerifiedOgg(hash, 1_700_604_799L))
        assertNull(store.loadVerifiedOgg(hash, 1_700_604_800L))
        assertEquals(0, store.purgeExpired(1_700_604_800L))
    }

    @Test fun replacesExpiredContentAddressedRowWhenSameBlobIsSavedAgain() {
        val bytes = validOggOpus()
        val first = store.saveVerifiedOgg(bytes, 100L, 10L)!!
        val second = store.saveVerifiedOgg(bytes, 110L, 20L)!!
        assertEquals(first, second)
        assertArrayEquals(bytes, store.loadVerifiedOgg(second, 111L))
    }

    @Test fun rejectsMalformedHashInvalidTtlOversizeAndNonOggInput() {
        assertNull(store.saveVerifiedOgg(ByteArray(80), 100L))
        assertNull(store.saveVerifiedOgg(validOggOpus(), 100L, 0L))
        assertNull(store.saveVerifiedOgg(validOggOpus(), 100L, 604_801L))
        assertNull(store.saveVerifiedOgg(validOggOpus(), Long.MAX_VALUE, 1L))
        assertNull(store.loadVerifiedOgg("not-a-sha256", 100L))
        assertNull(store.loadVerifiedOgg("a".repeat(64), -1L))
        assertNull(store.saveVerifiedOgg(ByteArray(OpusResourceStore.MAX_BLOB_BYTES + 1), 100L))
    }

    @Test fun rejectsBlobWhoseStoredBytesNoLongerMatchItsAddress() {
        val hash = store.saveVerifiedOgg(validOggOpus(), 100L)!!
        val corrupt = validOggOpus().also { it[79] = 1 }
        store.writableDatabase.execSQL(
            "UPDATE opus_blobs SET ogg_bytes=? WHERE sha256_hex=?",
            arrayOf(corrupt, hash)
        )
        assertNull(store.loadVerifiedOgg(hash, 101L))
        assertFalse(store.hasValidResource(hash, 101L))
    }

    @Test fun hopEngineRequiresTheExactVerifiedCidForResourceFlaggedFrame() {
        val bytes = validOggOpus()
        val cidStore = CidResourceStore(context)
        val cid = cidStore.putByCid(bytes, 100L)!!
        val core = ByteArray(13) { (it + 1).toByte() }
        val hopDb = MeshSqliteStore(context)
        try {
            val engine = Rp13HopEngine(hopDb)
            val packet = Rp13MnpContract.attachMnpBridge(
                core,
                Rp13MnpContract.MnpBridge(
                    remainingHops = 2,
                    sosPriority = false,
                    hasResourceBlob = true,
                    hopClass = Rp13MnpContract.HopClass.STORE_CARRY_FORWARD
                )
            )
            val result = engine.receive(
                packet, 101L, 300L, emptyList(), { true },
                expectedResourceCid = cid,
                cidReady = { candidate -> cidStore.hasVerifiedCid(candidate, 101L) }
            )
            assertEquals(Rp13HopEngine.Status.ACCEPTED_LOCAL_ONLY, result.status)
            assertEquals(0, result.queuedTargets)

            val wrongCid = "0".repeat(64)
            val rejected = engine.receive(
                packet, 102L, 300L, emptyList(), { true },
                expectedResourceCid = wrongCid,
                cidReady = { candidate -> cidStore.hasVerifiedCid(candidate, 102L) }
            )
            assertEquals(Rp13HopEngine.Status.RESOURCE_NOT_READY, rejected.status)

            val unresolved = engine.receive(
                packet, 103L, 300L, emptyList(), { true },
                expectedResourceCid = null,
                cidReady = { candidate -> cidStore.hasVerifiedCid(candidate, 103L) }
            )
            assertEquals(Rp13HopEngine.Status.RESOURCE_NOT_READY, unresolved.status)
        } finally {
            hopDb.close()
            cidStore.close()
            context.deleteDatabase(CidResourceStore.DATABASE_NAME)
        }
    }
}
