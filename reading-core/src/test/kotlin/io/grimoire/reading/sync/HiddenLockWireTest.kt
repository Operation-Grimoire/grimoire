package io.grimoire.reading.sync

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** The hidden-categories lock on the wire, as the service's model writes it. */
class HiddenLockWireTest {
    private class Wire : SyncTransport {
        val requests = ArrayList<SyncHttpRequest>()
        private val answers = ArrayDeque<String>()
        val remote = HttpSyncRemote("https://sync.example/", { "token" }, this)

        fun answer(body: String) = answers.addLast(body)

        override suspend fun send(request: SyncHttpRequest): SyncHttpResponse {
            requests += request
            return SyncHttpResponse(200, answers.removeFirst())
        }
    }

    private fun json(text: String) = Json.parseToJsonElement(text)

    private val pin = HiddenPin.hash("2468", ByteArray(16) { it.toByte() })
    private val pinJson =
        """{"algorithm":"pbkdf2-sha256","iterations":310000,"salt":"AAECAwQFBgcICQoLDA0ODw","verifier":"PWr8NDWg72tfA6E2UezL_2M2K2tHBpG-5K5iGYNJb5M"}"""
    private val stamp = Hlc(1_700_000_000_000, 3, DEVICE)
    private val hlc = """{"wallMillis":1700000000000,"counter":3,"deviceId":"$DEVICE"}"""
    private val record = HiddenLockRecord(true, pin, 12, stamp)
    private val recordJson = """{"enabled":true,"pin":$pinJson,"seq":12,"hlc":$hlc}"""
    private val time = "2026-12-15T01:27:46.612Z"
    private val millis = 1_797_298_066_612L

    @Test fun aLockAloneGoesWithNoMutations() = runBlocking {
        val wire = Wire()
        wire.answer("""{"results":[],"serverTime":"$time","hiddenLock":{"applied":{"record":$recordJson}}}""")
        val response = wire.remote.push(DEVICE, "push-1", emptyList(), StampedHiddenLock(HiddenLock.enabled(pin), stamp))

        assertEquals(
            json("""{"clientToken":"push-1","deviceId":"$DEVICE","mutations":[],"hiddenLock":{"hlc":$hlc,"enabled":true,"pin":$pinJson}}"""),
            json(wire.requests.single().body!!),
        )
        assertEquals(PushResponse(emptyList(), millis, HiddenLockResult.Accepted(EditResult.Outcome.APPLIED, record)), response)
    }

    @Test fun aRemovedLockGoesWithNoPin() = runBlocking {
        val wire = Wire()
        val off = """{"enabled":false,"seq":13,"hlc":$hlc}"""
        wire.answer("""{"results":[],"serverTime":"$time","hiddenLock":{"alreadyApplied":{"record":$off}}}""")
        val response = wire.remote.push(DEVICE, "push-2", emptyList(), StampedHiddenLock(HiddenLock.DISABLED, stamp))

        assertEquals(
            json("""{"clientToken":"push-2","deviceId":"$DEVICE","mutations":[],"hiddenLock":{"hlc":$hlc,"enabled":false}}"""),
            json(wire.requests.single().body!!),
        )
        assertEquals(
            HiddenLockResult.Accepted(EditResult.Outcome.ALREADY_APPLIED, HiddenLockRecord(false, null, 13, stamp)),
            response.hiddenLock,
        )
    }

    @Test fun aPushWithoutALockSendsNoField() = runBlocking {
        val wire = Wire()
        wire.answer("""{"results":[],"serverTime":"$time"}""")
        val response = wire.remote.push(DEVICE, "push-3", emptyList())
        assertEquals(json("""{"clientToken":"push-3","deviceId":"$DEVICE","mutations":[]}"""), json(wire.requests.single().body!!))
        assertNull(response.hiddenLock)
    }

    @Test fun aMalformedLockIsNeverSent() {
        val wire = Wire()
        for (lock in listOf(HiddenLock(true, null), HiddenLock(false, pin), HiddenLock(true, pin.copy(salt = "short")))) {
            assertThrows(IllegalArgumentException::class.java) {
                runBlocking { wire.remote.push(DEVICE, "push", emptyList(), StampedHiddenLock(lock, stamp)) }
            }
        }
        assertTrue(wire.requests.isEmpty())
    }

    @Test fun everyOutcomeOfALockIsRead() = runBlocking {
        val wire = Wire()
        val answers = mapOf(
            """{"applied":{"record":$recordJson}}""" to HiddenLockResult.Accepted(EditResult.Outcome.APPLIED, record),
            """{"alreadyApplied":{"record":$recordJson}}""" to HiddenLockResult.Accepted(EditResult.Outcome.ALREADY_APPLIED, record),
            """{"superseded":{"record":$recordJson}}""" to HiddenLockResult.Accepted(EditResult.Outcome.SUPERSEDED, record),
            """{"rejected":{"reason":"clock_ahead","serverTime":"$time"}}""" to HiddenLockResult.Rejected(Rejection.CLOCK_AHEAD, millis),
            """{"rejected":{"reason":"something_new"}}""" to HiddenLockResult.Rejected(Rejection.OTHER),
            // An outcome this version does not know is not taken as accepted.
            """{"merged":{"record":$recordJson}}""" to HiddenLockResult.Rejected(Rejection.OTHER),
        )
        for ((answer, expected) in answers) {
            wire.answer("""{"results":[],"serverTime":"$time","hiddenLock":$answer}""")
            val response = wire.remote.push(DEVICE, "push", emptyList(), StampedHiddenLock(HiddenLock.enabled(pin), stamp))
            assertEquals(answer, expected, response.hiddenLock)
        }
    }

    @Test fun aPullCarriesTheLockAndMayMoveWithNoChanges() = runBlocking {
        val wire = Wire()
        wire.answer("""{"changes":[],"cursor":"c1.1.12","upToDate":true,"serverTime":"$time","hiddenLock":$recordJson}""")
        assertEquals(PullResponse(emptyList(), "c1.1.12", true, millis, record), wire.remote.pull(DEVICE, "c1.1.11", 100))

        wire.answer("""{"changes":[],"cursor":"c1.1.12","upToDate":true,"serverTime":"$time"}""")
        assertNull(wire.remote.pull(DEVICE, "c1.1.12", 100).hiddenLock)
    }

    @Test fun aLockThatBreaksTheModelIsRefused() {
        val malformed = listOf(
            // On with no PIN, and off with one.
            """{"enabled":true,"seq":1,"hlc":$hlc}""",
            """{"enabled":false,"pin":$pinJson,"seq":1,"hlc":$hlc}""",
            """{"enabled":true,"pin":${pinJson.replace("310000", "5")},"seq":1,"hlc":$hlc}""",
            """{"enabled":true,"pin":$pinJson,"hlc":$hlc}""",
            """{"enabled":"yes","seq":1,"hlc":$hlc}""",
        )
        for (lock in malformed) {
            val wire = Wire()
            wire.answer("""{"changes":[],"cursor":"c","upToDate":true,"serverTime":"$time","hiddenLock":$lock}""")
            assertEquals(
                lock, RemoteFailure.UNAVAILABLE,
                assertThrows(SyncRemoteException::class.java) { runBlocking { wire.remote.pull(DEVICE, null, 10) } }.failure,
            )
        }
    }

    @Test fun aLockOfAnAlgorithmThisVersionDoesNotKnowIsPassedOver() = runBlocking {
        val wire = Wire()
        val newer = pinJson.replace("pbkdf2-sha256", "argon2id")
        wire.answer(
            """{"changes":[],"cursor":"c1.1.2","upToDate":true,"serverTime":"$time","hiddenLock":{"enabled":true,"pin":$newer,"seq":2,"hlc":$hlc}}""",
        )
        assertNull(wire.remote.pull(DEVICE, null, 10).hiddenLock)
    }

    private companion object {
        val DEVICE = "dev_" + "a".repeat(26)
    }
}
