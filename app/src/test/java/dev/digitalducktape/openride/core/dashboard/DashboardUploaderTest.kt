package dev.digitalducktape.openride.core.dashboard

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.digitalducktape.openride.core.data.Profile
import dev.digitalducktape.openride.core.data.Ride
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DashboardUploaderTest {

    private class FakeApi : DashboardApi {
        val rides = mutableSetOf<String>()
        var offline = false
        var uploadStarted: CountDownLatch? = null
        var finishUpload: CountDownLatch? = null
        override fun signIn(email: String, password: String) = login
        override fun refresh(login: DashboardLogin) = login
        override fun uploadRide(accessToken: String, ride: JSONObject) {
            uploadStarted?.countDown()
            finishUpload?.await(5, TimeUnit.SECONDS)
            rides += ride.getString("external_id")
        }
        override fun deleteRide(accessToken: String, rideStartMs: Long) {
            if (offline) throw IOException("offline")
            rides.removeAll { it.endsWith("-$rideStartMs") }
        }
    }

    private val api = FakeApi()
    private val store = SharedPrefsDashboardStore(ApplicationProvider.getApplicationContext())
    private val profile = Profile(id = 1, name = "Matt", avatarEmoji = "🚴", avatarColor = 0, weightKg = null, ftp = null)

    private fun uploader(scope: CoroutineScope) = DashboardUploader(api, store, scope)

    private fun ride(startMs: Long) = Ride(
        id = startMs, profileId = 1, startEpochMs = startMs, durationSec = 600, avgCadence = 80, maxCadence = 90,
        avgPower = 150, maxPower = 200, avgResistance = 40, outputKj = 90.0, calories = 80,
    )

    @Test
    fun `deleting a ride removes its copy and no other`() {
        store.setLogin(1, login)
        runBlocking {
            val uploader = uploader(this)
            uploader.upload(profile, ride(1000), emptyList())
            uploader.upload(profile, ride(2000), emptyList())
            uploader.removeDeletedRide(1, 1000)
        }
        assertEquals(setOf("1-2000"), api.rides)
        assertTrue(store.profilesWithPendingDeletes().isEmpty())
    }

    @Test
    fun `a delete that fails is kept and tried again`() {
        store.setLogin(1, login)
        api.offline = true
        runBlocking {
            val uploader = uploader(this)
            uploader.upload(profile, ride(1000), emptyList())
            uploader.removeDeletedRide(1, 1000)
        }
        assertEquals(setOf(1000L), store.pendingDeletes(1))
        assertEquals(setOf("1-1000"), api.rides)

        api.offline = false
        runBlocking { uploader(this).retryDeletes() }
        assertTrue(store.pendingDeletes(1).isEmpty())
        assertTrue(api.rides.isEmpty())
    }

    @Test
    fun `a ride deleted while it is being sent does not stay behind`() {
        store.setLogin(1, login)
        api.uploadStarted = CountDownLatch(1)
        api.finishUpload = CountDownLatch(1)
        runBlocking {
            val uploader = uploader(this)
            val sending = async(Dispatchers.Default) { uploader.upload(profile, ride(1000), emptyList()) }
            assertTrue(api.uploadStarted!!.await(5, TimeUnit.SECONDS))
            uploader.removeDeletedRide(1, 1000)
            api.finishUpload!!.countDown()
            sending.await()
        }
        assertTrue(api.rides.isEmpty())
    }

    @Test
    fun `a rider who never used Health+ sends nothing`() {
        runBlocking { uploader(this).removeDeletedRide(1, 1000) }
        assertTrue(store.profilesWithPendingDeletes().isEmpty())
    }

    private companion object {
        val login = DashboardLogin(email = "rider@example.com", accessToken = "a", refreshToken = "r", expiresAtMs = Long.MAX_VALUE)
    }
}
