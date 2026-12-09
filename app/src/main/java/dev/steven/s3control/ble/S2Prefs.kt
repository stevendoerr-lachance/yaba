package dev.steven.s3control.ble

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * S2 test mode (the S2 plan A1 "Test", B2): while it is off, the S2 driver refuses every command not yet
 * confirmed on a real S2 (remote lock, mute, backup code, off-road region, alarm, a wake from anything but
 * standby), and the feature set leaves them out. It does nothing for an S3. Stored on its own, next to the other
 * BLE stores, not in the app settings. Also the bike's own region from before the off-road test, per bike, so the
 * way back survives a restart.
 */
class S2Prefs(context: Context) {
    private val prefs = context.getSharedPreferences("s2", Context.MODE_PRIVATE)
    private val _testMode = MutableStateFlow(prefs.getBoolean(KEY_TEST_MODE, false))

    val testMode: StateFlow<Boolean> = _testMode.asStateFlow()

    fun setTestMode(on: Boolean) {
        prefs.edit().putBoolean(KEY_TEST_MODE, on).apply()
        _testMode.value = on
    }

    /** The region the bike [mac] reported when the off-road test was sent; null if YABA never saw one. */
    fun regionBeforeOffroad(mac: String): SpeedLimit? =
        roadRegion(prefs.getString(KEY_OFFROAD_FROM + mac, null)?.let { name -> SpeedLimit.entries.firstOrNull { it.name == name } })

    /** Right before the off-road test: keeps [current] if it is a road region, else forgets an older one. */
    fun rememberRegionBeforeOffroad(mac: String, current: SpeedLimit?) {
        val road = roadRegion(current)
        prefs.edit().apply { if (road != null) putString(KEY_OFFROAD_FROM + mac, road.name) else remove(KEY_OFFROAD_FROM + mac) }.apply()
    }

    companion object {
        private const val KEY_TEST_MODE = "testMode"
        private const val KEY_OFFROAD_FROM = "offroadFrom."

        /** [limit] if it is a region a road bike has (JP, EU, US); null for off-road or unknown. */
        fun roadRegion(limit: SpeedLimit?): SpeedLimit? = limit?.takeIf { it != SpeedLimit.NO_LIMIT }

        /**
         * Where the test page's way back from off-road goes: the bike's own region, remembered when the test was
         * sent. Unknown (the test ran on another phone, or the app data was cleared): every road region, for the
         * rider to pick, instead of a guessed EU that caps a US or JP bike.
         */
        fun backFromOffroad(remembered: SpeedLimit?): List<SpeedLimit> =
            roadRegion(remembered)?.let { listOf(it) } ?: listOf(SpeedLimit.JP, SpeedLimit.EU, SpeedLimit.US)
    }
}
