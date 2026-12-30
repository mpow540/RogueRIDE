package dev.digitalducktape.openride.core.dashboard

import dev.digitalducktape.openride.core.data.Profile
import dev.digitalducktape.openride.core.data.Ride
import dev.digitalducktape.openride.core.data.RideSample
import dev.digitalducktape.openride.core.sensor.pelotonSpeedMphFromPower
import java.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

sealed interface UploadResult {
    data object Sent : UploadResult
    data object NotSignedIn : UploadResult
    data class Failed(val message: String) : UploadResult
}

/**
 * Sends a finished ride to the signed-in rider's dashboard; sending again updates, never duplicates.
 * A ride deleted on the bike is removed there too, now or, with no connection, later.
 */
class DashboardUploader(
    private val api: DashboardApi,
    private val store: DashboardStore,
    /** Outlives the screens: a delete carries on after the ride's summary closes. */
    private val scope: CoroutineScope,
    private val now: () -> Long = System::currentTimeMillis,
) {
    // One call at a time, so a ride deleted while it is still being sent is removed after it lands.
    private val turn = Mutex()

    suspend fun upload(profile: Profile, ride: Ride, samples: List<RideSample>): UploadResult = withContext(Dispatchers.IO) {
        turn.withLock {
            if (ride.startEpochMs in store.pendingDeletes(profile.id)) return@withLock UploadResult.Failed("This ride was deleted")
            signedIn(profile.id) { token ->
                api.uploadRide(token, rideJson(profile, ride, samples))
                store.markSent(profile.id, ride.startEpochMs)
            }
        }
    }

    /** Removes a deleted ride's copy from Health+, if it has or may be getting one. Returns at once. */
    fun removeDeletedRide(profileId: Long, rideStartMs: Long) {
        if (!store.login(profileId).signedIn && !store.isSent(profileId, rideStartMs)) return
        store.setPendingDelete(profileId, rideStartMs, true)
        scope.launch { sendDeletes(profileId) }
    }

    /** Tries again any removals that didn't get through, as the app starts. */
    fun retryDeletes() {
        scope.launch { withContext(Dispatchers.IO) { store.profilesWithPendingDeletes() }.forEach { sendDeletes(it) } }
    }

    /** Removes every ride waiting in [DashboardStore.pendingDeletes]; what fails stays there for the next try. */
    internal suspend fun sendDeletes(profileId: Long): UploadResult = withContext(Dispatchers.IO) {
        turn.withLock {
            signedIn(profileId) { token ->
                store.pendingDeletes(profileId).forEach {
                    api.deleteRide(token, it)
                    store.setPendingDelete(profileId, it, false)
                }
            }
        }
    }

    /** Runs [call] with a working access token for the rider, renewing it first when it has run out. */
    private fun signedIn(profileId: Long, call: (accessToken: String) -> Unit): UploadResult {
        var login = store.login(profileId)
        if (!login.signedIn) return UploadResult.NotSignedIn
        return try {
            if (login.accessToken == null || now() >= login.expiresAtMs - 60_000L) {
                login = api.refresh(login)
                store.setLogin(profileId, login)
            }
            call(login.accessToken!!)
            UploadResult.Sent
        } catch (e: java.io.IOException) {
            UploadResult.Failed(e.message ?: "Couldn't reach Health+")
        } catch (e: org.json.JSONException) {
            // A refused refresh means the login has run out: ask the rider to sign in again.
            store.setLogin(profileId, null)
            UploadResult.NotSignedIn
        }
    }

    internal fun rideJson(profile: Profile, ride: Ride, samples: List<RideSample>): JSONObject {
        val sorted = samples.sortedBy { it.tSec }
        val speeds = sorted.map { pelotonSpeedMphFromPower(it.power.toDouble()) }
        val distanceM = speeds.sumOf { it * 1609.344 / 3600.0 }
        val start = Instant.ofEpochMilli(ride.startEpochMs)
        val end = start.plusSeconds(ride.durationSec.toLong())
        val arr = JSONArray()
        sorted.forEach {
            arr.put(
                JSONObject().put("t", it.tSec).put("w", it.power).put("rpm", it.cadence).put("res", it.resistance)
                    .put("hr", it.heartRateBpm ?: JSONObject.NULL),
            )
        }
        return JSONObject()
            .put("source", "rogueride")
            .put("external_id", "${profile.id}-${ride.startEpochMs}")
            .put("rider_name", profile.name)
            .put("ride_type", if (ride.gamePlan != null) "games" else if (ride.videoId != null) "video" else "just_ride")
            .put("started_at", start.toString())
            .put("ended_at", end.toString())
            .put("duration_min", ride.durationSec / 60.0)
            .put("distance_m", distanceM)
            .put("avg_watts", ride.avgPower)
            .put("max_watts", ride.maxPower)
            .put("total_kj", ride.outputKj)
            .put("avg_cadence", ride.avgCadence)
            .put("max_cadence", ride.maxCadence)
            .put("avg_resistance", ride.avgResistance)
            .put("avg_speed_mph", if (speeds.isEmpty()) JSONObject.NULL else speeds.average())
            .put("kcal", ride.calories ?: JSONObject.NULL)
            .put("ftp", profile.ftp ?: JSONObject.NULL)
            .put("samples", arr)
    }
}
