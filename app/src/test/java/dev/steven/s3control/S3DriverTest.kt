package dev.steven.s3control

import dev.steven.s3control.audio.BellConverter
import dev.steven.s3control.audio.ClipSlot
import dev.steven.s3control.ble.AlarmStage
import dev.steven.s3control.ble.BellTone
import dev.steven.s3control.ble.BikeCipher
import dev.steven.s3control.ble.BikeFamily
import dev.steven.s3control.ble.BikeRefusedException
import dev.steven.s3control.ble.BikeSession
import dev.steven.s3control.ble.BikeState
import dev.steven.s3control.ble.BikeStatus
import dev.steven.s3control.ble.DriverHost
import dev.steven.s3control.ble.Gatt
import dev.steven.s3control.ble.GattClient
import dev.steven.s3control.ble.GattException
import dev.steven.s3control.ble.GattPort
import dev.steven.s3control.ble.LightMode
import dev.steven.s3control.ble.Link
import dev.steven.s3control.ble.LockState
import dev.steven.s3control.ble.S2Gatt
import dev.steven.s3control.ble.S3Driver
import dev.steven.s3control.ble.ShiftJournal
import dev.steven.s3control.ble.ShiftMode
import dev.steven.s3control.ble.ShiftPoints
import dev.steven.s3control.ble.ShiftProfiles
import dev.steven.s3control.ble.SpeedLimit
import dev.steven.s3control.ble.SpeedPlusStore
import dev.steven.s3control.ble.Texts
import dev.steven.s3control.ble.UnitSystem
import dev.steven.s3control.ble.crc32BigEndian
import dev.steven.s3control.data.BikeCredentials
import dev.steven.s3control.data.VanMoofApi
import dev.steven.s3control.ride.EventLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.UUID

/**
 * JVM tests for [S3Driver], [BikeSession] and [VanMoofApi.parseCustomerData] against [FakeS3], an encrypted
 * fake S3 behind [GattPort] that hands out fresh 2-byte challenges, verifies [BikeCipher] auth and per-write
 * nonces, and models S3 firmware read-backs, flash delays and OAD uploads.
 */
class S3DriverTest {
    private val key = "4142434445464748494a4b4c4d4e4f50"

    private val s3Bike = BikeCredentials(
        id = 101, name = "My S3", ownerName = "Alex", mac = "74:D2:85:AB:CD:EF",
        encryptionKey = key, userKeyId = 1, modelName = "S3 2022", bleProfile = "ELECTRIFIED_2021",
    )

    private val texts = object : Texts {
        override fun get(id: Int, vararg args: Any): String = if (args.isEmpty()) "#$id" else "#$id${args.toList()}"
    }

    private fun msg(id: Int, vararg args: Any) = texts.get(id, *args)

    private class FakeS3(keyHex: String, private val expectedKeyId: Int = 1) : GattPort {
        private val cipher = BikeCipher(keyHex)

        override var isReady: Boolean = true
        override var mtu: Int = 23

        val services: MutableSet<UUID> = mutableSetOf(
            Gatt.SECURITY, Gatt.FIRMWARE, Gatt.DEFENSE, Gatt.MOVEMENT,
            Gatt.INFO, Gatt.STATE, Gatt.SOUND, Gatt.LIGHT, Gatt.MAINTENANCE,
        )

        val characteristics: MutableSet<UUID> = mutableSetOf(
            Gatt.CHALLENGE.id, Gatt.KEY_INDEX.id, Gatt.BACKUP_CODE.id,
            Gatt.FIRMWARE_METADATA.id, Gatt.FIRMWARE_BLOCK.id, Gatt.OAD_STATUS.id,
            Gatt.LOCK_STATE.id, Gatt.UNLOCK_REQUEST.id, Gatt.ALARM_STATE.id, Gatt.ALARM_MODE.id,
            Gatt.DISTANCE.id, Gatt.SPEED.id, Gatt.UNIT_SYSTEM.id, Gatt.POWER_LEVEL.id,
            Gatt.SPEED_LIMIT.id, Gatt.E_SHIFTER_GEAR.id, Gatt.E_SHIFT_POINTS.id, Gatt.E_SHIFTER_MODE.id,
            Gatt.MOTOR_BATTERY_LEVEL.id, Gatt.MOTOR_BATTERY_STATE.id,
            Gatt.MODEL.id, Gatt.BIKE_FIRMWARE.id, Gatt.BLE_FIRMWARE.id, Gatt.FRAME_NUMBER.id,
            Gatt.MODULE_MODE.id, Gatt.MODULE_STATE.id, Gatt.ERRORS.id, Gatt.WHEEL_SIZE.id,
            Gatt.BUTTONS.id, Gatt.SUPPLY_OK.id,
            Gatt.PLAY_SOUND.id, Gatt.BELL_SOUND.id,
            Gatt.LIGHT_MODE.id,
            Gatt.LOG_MODE.id, Gatt.LOG_SIZE.id, Gatt.LOG_BLOCK.id,
        )

        var authenticated = false
        private var challengeCounter = 0x100
        private var pendingNonce: ByteArray? = null

        var lockState = LockState.LOCKED.code
        var alarmState = 2
        var alarmMode = 1
        var speedRaw = 0
        var faultBytes = ByteArray(8)
        var wheelSize = 28
        var powerLevel = 2
        var boostInMotion = true
        var speedLimit = SpeedLimit.EU.code
        var regionLock = 0
        var battery = 84
        var chargeState = 0
        var moduleMode = BikeStatus.READY.code
        var moduleState = 0
        var bellSound = BellTone.BELL.code
        var lightMode = LightMode.AUTO.code
        var unitSystem = UnitSystem.METRIC.code
        var shiftMode = ShiftMode.AUTO.code
        val shiftPointsByRegion: MutableMap<Int, ShiftPoints> = mutableMapOf(
            SpeedLimit.EU.code to ShiftProfiles.FACTORY,
            SpeedLimit.US.code to ShiftProfiles.FLAT,
            SpeedLimit.JP.code to ShiftProfiles.FACTORY_SLOT2,
        )
        var lastPlayedSound: Int? = null
        var lastBackupCode: ByteArray? = null
        var lastMetadata: ByteArray? = null
        val uploadedBlocks = ByteArrayOutputStream()
        val blockSizes = mutableListOf<Int>()

        // Fault injection hooks for tests.
        var failReadsRemaining = 0
        var failPowerWrite = false
        var ignoreBoostFlagWrite = false
        var delayedSpeedLimitReads = 0
        private var pendingSpeedLimit: Int? = null
        var rejectSpeedLimit = false
        var delayedWheelReads = 0
        private var pendingWheelSize: Int? = null
        var rejectWheelSize = false
        var refreshes = 0

        fun sealForPush(plain: ByteArray): ByteArray {
            val pad = if (plain.size % 16 == 0 && plain.isNotEmpty()) 0 else 16 - (plain.size % 16)
            return cipher.encrypt(plain + ByteArray(pad))
        }

        override fun hasService(service: UUID): Boolean = service in services

        override fun hasCharacteristic(service: UUID, characteristic: UUID): Boolean =
            service in services && characteristic in characteristics

        override fun properties(service: UUID, characteristic: UUID): Int = 0x1A // READ | WRITE | NOTIFY

        override suspend fun requestMtu(wanted: Int): Int {
            mtu = wanted
            return mtu
        }

        override fun refreshCache(): Boolean {
            refreshes++
            return true
        }

        override suspend fun rediscover(): Boolean = true

        override suspend fun enableNotifications(service: UUID, characteristic: UUID) {
            assertTrue(hasCharacteristic(service, characteristic))
        }

        override suspend fun read(service: UUID, characteristic: UUID): ByteArray {
            if (!hasCharacteristic(service, characteristic)) throw GattException("missing $characteristic")
            if (characteristic == Gatt.CHALLENGE.id) {
                challengeCounter++
                val n = byteArrayOf(((challengeCounter ushr 8) and 0xFF).toByte(), (challengeCounter and 0xFF).toByte())
                pendingNonce = n
                return n
            }
            if (failReadsRemaining > 0) {
                failReadsRemaining--
                throw GattException("transient read failure")
            }
            val ch = Gatt.find(characteristic) ?: throw GattException("unknown $characteristic")
            val plain: ByteArray = when (ch) {
                Gatt.LOCK_STATE -> byteArrayOf(lockState.toByte())
                Gatt.ALARM_STATE -> byteArrayOf(alarmState.toByte())
                Gatt.ALARM_MODE -> byteArrayOf(alarmMode.toByte())
                Gatt.SPEED -> byteArrayOf(
                    (speedRaw and 0xFF).toByte(),
                    ((speedRaw ushr 8) and 0xFF).toByte(),
                    0, 0,
                )
                Gatt.DISTANCE -> byteArrayOf(0xE8.toByte(), 0x03, 0, 0) // 100.0 km
                Gatt.ERRORS -> faultBytes.copyOf(8)
                Gatt.WHEEL_SIZE -> {
                    val v = if (delayedWheelReads > 0) {
                        delayedWheelReads--
                        if (delayedWheelReads == 0 && pendingWheelSize != null) {
                            val current = wheelSize
                            wheelSize = pendingWheelSize!!
                            pendingWheelSize = null
                            current
                        } else wheelSize
                    } else wheelSize
                    byteArrayOf(v.toByte())
                }
                Gatt.POWER_LEVEL -> byteArrayOf(powerLevel.toByte(), if (boostInMotion) 1 else 0)
                Gatt.SPEED_LIMIT -> {
                    val code = if (delayedSpeedLimitReads > 0) {
                        delayedSpeedLimitReads--
                        if (delayedSpeedLimitReads == 0 && pendingSpeedLimit != null) {
                            val prev = speedLimit
                            speedLimit = pendingSpeedLimit!!
                            pendingSpeedLimit = null
                            prev
                        } else speedLimit
                    } else speedLimit
                    byteArrayOf(code.toByte(), regionLock.toByte())
                }
                Gatt.MOTOR_BATTERY_LEVEL -> byteArrayOf(battery.toByte())
                Gatt.MOTOR_BATTERY_STATE -> byteArrayOf(chargeState.toByte())
                Gatt.MODULE_MODE -> byteArrayOf(moduleMode.toByte())
                Gatt.MODULE_STATE -> byteArrayOf(moduleState.toByte())
                Gatt.BELL_SOUND -> byteArrayOf(bellSound.toByte())
                Gatt.LIGHT_MODE -> byteArrayOf(lightMode.toByte())
                Gatt.UNIT_SYSTEM -> byteArrayOf(unitSystem.toByte())
                Gatt.E_SHIFTER_GEAR -> byteArrayOf(1)
                Gatt.E_SHIFTER_MODE -> byteArrayOf(shiftMode.toByte())
                Gatt.E_SHIFT_POINTS -> (shiftPointsByRegion[speedLimit] ?: ShiftProfiles.FACTORY).encode()
                Gatt.BIKE_FIRMWARE -> "1.09.03".toByteArray()
                Gatt.BLE_FIRMWARE -> "2.04.01".toByteArray()
                Gatt.MODEL -> "S3 2022".toByteArray()
                Gatt.FRAME_NUMBER -> "ES30001".toByteArray()
                Gatt.BUTTONS -> byteArrayOf(0, 0)
                Gatt.SUPPLY_OK -> byteArrayOf(1)
                else -> byteArrayOf(0)
            }
            return if (ch.encrypted) sealForPush(plain) else plain
        }

        override suspend fun write(service: UUID, characteristic: UUID, value: ByteArray, withResponse: Boolean) {
            if (!hasCharacteristic(service, characteristic)) throw GattException("missing $characteristic")
            if (characteristic == Gatt.KEY_INDEX.id) {
                val nonce = pendingNonce ?: fail("KEY_INDEX written without reading CHALLENGE").let { return }
                pendingNonce = null
                assertArrayEquals("auth payload must seal fresh challenge + userKeyId", cipher.authPayload(nonce, expectedKeyId), value)
                authenticated = true
                return
            }
            if (characteristic == Gatt.FIRMWARE_BLOCK.id) {
                assertTrue("must authenticate before streaming OAD blocks", authenticated)
                uploadedBlocks.write(value)
                blockSizes += value.size
                return
            }
            val ch = Gatt.find(characteristic) ?: fail("unknown write target $characteristic").let { return }
            val payload = if (ch.encrypted) {
                assertTrue("must authenticate before encrypted write to ${ch.short}", authenticated)
                val nonce = pendingNonce ?: fail("encrypted write to ${ch.short} did not read a fresh CHALLENGE").let { return }
                pendingNonce = null
                assertTrue("ciphertext must be AES block-aligned", value.isNotEmpty() && value.size % 16 == 0)
                val dec = cipher.decrypt(value)
                assertArrayEquals("write to ${ch.short} must carry the latest 2-byte challenge nonce", nonce, dec.copyOfRange(0, nonce.size))
                dec.copyOfRange(nonce.size, dec.size)
            } else {
                value
            }

            when (ch) {
                Gatt.LOCK_STATE -> {
                    val cmd = payload[0].toInt() and 0xFF
                    lockState = if (cmd == 1) LockState.LOCKED.code else LockState.UNLOCKED.code
                }
                Gatt.POWER_LEVEL -> {
                    if (failPowerWrite) throw GattException("power write failed")
                    powerLevel = payload[0].toInt() and 0xFF
                    if (!ignoreBoostFlagWrite) {
                        boostInMotion = (payload[1].toInt() and 0xFF) != 0
                    }
                }
                Gatt.SPEED_LIMIT -> {
                    val wanted = payload[0].toInt() and 0xFF
                    if (!rejectSpeedLimit) {
                        if (delayedSpeedLimitReads > 0) pendingSpeedLimit = wanted else speedLimit = wanted
                    }
                }
                Gatt.WHEEL_SIZE -> {
                    val wanted = payload[0].toInt() and 0xFF
                    if (!rejectWheelSize) {
                        if (delayedWheelReads > 0) pendingWheelSize = wanted else wheelSize = wanted
                    }
                }
                Gatt.MODULE_STATE -> moduleState = payload[0].toInt() and 0xFF
                Gatt.BELL_SOUND -> bellSound = payload[0].toInt() and 0xFF
                Gatt.PLAY_SOUND -> lastPlayedSound = payload[0].toInt() and 0xFF
                Gatt.LIGHT_MODE -> lightMode = payload[0].toInt() and 0xFF
                Gatt.ALARM_MODE -> alarmMode = payload[0].toInt() and 0xFF
                Gatt.UNIT_SYSTEM -> unitSystem = payload[0].toInt() and 0xFF
                Gatt.BACKUP_CODE -> {
                    lastBackupCode = payload.copyOfRange(0, 3)
                    val clearing = lastBackupCode!!.all { it == (-1).toByte() }
                    alarmMode = if (clearing) 0 else 1
                }
                Gatt.FIRMWARE_METADATA -> {
                    lastMetadata = payload.copyOfRange(0, 9)
                    uploadedBlocks.reset()
                    blockSizes.clear()
                }
                Gatt.LOG_MODE -> Unit
                else -> Unit
            }
        }
    }

    private class FakeHost(initial: BikeState) : DriverHost {
        override var state: BikeState = initial
        override var paused: Boolean = false
        override val scope: CoroutineScope = CoroutineScope(Dispatchers.Unconfined)
        val logs = mutableListOf<Triple<EventLog.Kind, String, String?>>()
        var unlockRequests = 0

        override fun update(reduce: (BikeState) -> BikeState) {
            state = reduce(state)
        }

        override fun transition(reduce: (BikeState) -> BikeState): Pair<BikeState, BikeState> {
            val before = state
            state = reduce(before)
            return before to state
        }

        override fun recordChanges(before: BikeState, after: BikeState) {}

        override fun log(kind: EventLog.Kind, message: String, detail: String?, code: EventLog.Code?) {
            logs += Triple(kind, message, detail)
        }

        override fun onUnlockRequest() {
            unlockRequests++
        }

        override suspend fun <T> withCommandLock(block: suspend () -> T): T = block()
    }

    private class Rig(
        val fake: FakeS3,
        val host: FakeHost,
        val driver: S3Driver,
        val speedStore: SpeedPlusStore,
        val shiftJournal: ShiftJournal,
    )

    private fun rig(bike: BikeCredentials = s3Bike, fake: FakeS3 = FakeS3(key, bike.userKeyId)): Rig {
        val host = FakeHost(BikeState(bike = bike, family = BikeFamily.S3, link = Link.READY))
        val speedStore = SpeedPlusStore.inMemory()
        val shiftJournal = ShiftJournal.inMemory()
        val driver = S3Driver(
            gatt = fake,
            host = host,
            shiftJournal = shiftJournal,
            speedPlusStore = speedStore,
            text = texts,
            timing = S3Driver.Timing.ZERO,
        )
        return Rig(fake, host, driver, speedStore, shiftJournal)
    }

    // --- Authentication, session nonces & service checks --------------------------------------

    @Test
    fun authenticateSealsChallengeWithUserKeyIdAndStartsLink() = runBlocking {
        val r = rig()
        r.driver.prepare()
        assertEquals(517, r.fake.mtu)
        val conn = r.driver.authenticate(s3Bike)
        assertTrue(r.fake.authenticated)
        conn.start()

        assertEquals("1.9.3", r.host.state.firmware)
        assertEquals(28, r.host.state.wheelSize)
        assertEquals(84, r.host.state.battery)
        assertEquals(LockState.LOCKED, r.host.state.lock)
        assertEquals(ShiftProfiles.FACTORY, r.host.state.shiftPoints)
    }

    @Test
    fun prepareRefreshesCacheAndRefusesLegacyOrUnknownBikeOnSharedService() = runBlocking {
        val s1Creds = s3Bike.copy(bleProfile = "ELECTRIFIED_2016", modelName = "Electrified S")
        val fake = FakeS3(key)
        fake.services.clear()
        fake.services += S2Gatt.SERVICE
        val r = rig(bike = s1Creds, fake = fake)
        try {
            r.driver.prepare()
            fail("expected BikeRefusedException when S3 service is absent and S1/S2 service is present on legacy profile")
        } catch (e: BikeRefusedException) {
            assertEquals(1, fake.refreshes)
            assertEquals(msg(R.string.core_error_legacy_unsupported), e.message)
        }
    }

    @Test
    fun bikeSessionConsumesOneFreshNoncePerWriteAndRetriesTransientReadWhileReady() = runBlocking {
        val fake = FakeS3(key)
        val session = BikeSession(fake, s3Bike, texts)
        session.authenticate()

        // First read fails transiently while link is still ready; retry succeeds.
        fake.failReadsRemaining = 1
        val lockBytes = session.read(Gatt.LOCK_STATE)
        assertEquals(LockState.LOCKED.code, lockBytes[0].toInt())

        // Each encrypted write automatically fetches a fresh challenge nonce under the session mutex.
        session.write(Gatt.LIGHT_MODE, byteArrayOf(LightMode.OFF.code.toByte()))
        session.write(Gatt.LIGHT_MODE, byteArrayOf(LightMode.ON.code.toByte()))
        assertEquals(LightMode.ON.code, fake.lightMode)

        // When link is down, read fails immediately without retrying.
        fake.isReady = false
        fake.failReadsRemaining = 3
        try {
            session.read(Gatt.LOCK_STATE)
            fail("expected GattException when link is down")
        } catch (_: GattException) {
            assertEquals(2, fake.failReadsRemaining)
        }
    }

    // --- Power level & boost-in-motion (5534) -------------------------------------------------

    @Test
    fun setPowerLevelPreservesDisabledBoostFlagevenWhenUncached() = runBlocking {
        val r = rig()
        r.fake.powerLevel = 1
        r.fake.boostInMotion = false // Rider turned boost-in-motion off in Bike-Lab
        val conn = r.driver.authenticate(s3Bike)

        // State starts with powerBoostInMotion == null (e.g. right after connect before poll).
        assertNull(r.host.state.powerBoostInMotion)
        conn.setPowerLevel(4)

        assertEquals(4, r.fake.powerLevel)
        assertFalse("changing assist level must not silently re-enable boost-in-motion", r.fake.boostInMotion)
        assertEquals(4, r.host.state.powerLevel)
        assertEquals(false, r.host.state.powerBoostInMotion)
    }

    @Test
    fun setBoostInMotionConfirmsReadbackAndAlwaysInvokesCallbackOnFailure() = runBlocking {
        val r = rig()
        r.fake.powerLevel = 3
        r.fake.boostInMotion = true
        val conn = r.driver.authenticate(s3Bike)

        // 1. Successful toggle reads level fresh if needed and confirms byte 1.
        var callbackErr: String? = "unset"
        conn.setBoostInMotion(false) { callbackErr = it }
        assertNull(callbackErr)
        assertFalse(r.fake.boostInMotion)
        assertEquals(3, r.fake.powerLevel)

        // 2. Firmware ignores byte 1 -> driver throws AND calls onDone with error so LabOp.BOOST never wedges.
        r.fake.ignoreBoostFlagWrite = true
        callbackErr = null
        try {
            conn.setBoostInMotion(true) { callbackErr = it }
            fail("expected rejection when read-back keeps boost flag false")
        } catch (_: GattException) {
            assertEquals(msg(R.string.labx_error_not_confirmed), callbackErr)
        }
        r.fake.ignoreBoostFlagWrite = false

        // 3. GATT write throws -> callback still fires once with error.
        r.fake.failPowerWrite = true
        callbackErr = null
        try {
            conn.setBoostInMotion(true) { callbackErr = it }
            fail("expected write failure")
        } catch (_: GattException) {
            assertEquals("power write failed", callbackErr)
        }
    }

    // --- Lock, wake & wheel-size standstill guards --------------------------------------------

    @Test
    fun lockReadsFreshSpeedWhenUncachedAndRefusesWhileMoving() = runBlocking {
        val r = rig()
        r.fake.lockState = LockState.UNLOCKED.code
        val conn = r.driver.authenticate(s3Bike)

        // Mid-ride reconnect: speedKmh is null in host.state, but bike reports 18 km/h on fresh read.
        r.fake.speedRaw = 18
        assertNull(r.host.state.speedKmh)
        try {
            conn.lock()
            fail("lock() must refuse when fresh SPEED read shows the bike is rolling")
        } catch (e: GattException) {
            assertEquals(msg(R.string.shell_hero_lock_parked), e.message)
            assertEquals(LockState.UNLOCKED.code, r.fake.lockState)
        }

        // Also refuses when SPEED is 0 but fault bit 48 (wheelMoving) is active.
        r.fake.speedRaw = 0
        r.fake.faultBytes = ByteArray(8).apply { this[6] = 1 } // bit 48
        r.host.update { it.copy(speedKmh = null, speedRawKmh = null, faultCodes = emptyList()) }
        try {
            conn.lock()
            fail("lock() must refuse when fault bit 48 reports wheel rotation")
        } catch (e: GattException) {
            assertEquals(msg(R.string.shell_hero_lock_parked), e.message)
        }

        // Parked: lock succeeds.
        r.fake.faultBytes = ByteArray(8)
        r.host.update { it.copy(speedKmh = 0, speedRawKmh = 0, faultCodes = emptyList()) }
        conn.lock()
        assertEquals(LockState.LOCKED, r.host.state.lock)
        assertEquals(LockState.LOCKED.code, r.fake.lockState)
    }

    @Test
    fun wakeAndSetWheelSizeRefuseWhileMovingAndWheelSizeRetriesFlashDelay() = runBlocking {
        val r = rig()
        val conn = r.driver.authenticate(s3Bike)
        r.host.update { it.copy(speedKmh = 14, speedRawKmh = 14) }

        try {
            conn.wake()
            fail("wake() must refuse while moving")
        } catch (e: GattException) {
            assertEquals(msg(R.string.core_error_wake_riding), e.message)
        }

        try {
            conn.setWheelSize(24)
            fail("setWheelSize() must refuse while moving")
        } catch (e: GattException) {
            assertEquals(msg(R.string.speedplus_error_rolling), e.message)
        }

        // Parked: setWheelSize retries across delayed flash persistence (2 initial reads + 2 retry reads).
        r.host.update { it.copy(speedKmh = 0, speedRawKmh = 0) }
        r.fake.delayedWheelReads = 4
        conn.setWheelSize(24)
        assertEquals(24, r.host.state.wheelSize)
        assertEquals(24, r.fake.wheelSize)
    }

    // --- Region speed limit & shift-point slot reread -----------------------------------------

    @Test
    fun setSpeedLimitRetriesFlashDelayRereadsRegionShiftPointsAndReportsRegionLock() = runBlocking {
        val r = rig()
        val conn = r.driver.authenticate(s3Bike)
        conn.start()
        assertEquals(SpeedLimit.EU, r.host.state.speedLimit)
        assertEquals(ShiftProfiles.FACTORY, r.host.state.shiftPoints)

        // Switching to US takes 3 stale reads while mainware persists config, then updates shiftPoints to US slot.
        r.fake.delayedSpeedLimitReads = 4
        conn.setSpeedLimit(SpeedLimit.US)
        assertEquals(SpeedLimit.US, r.host.state.speedLimit)
        assertEquals(ShiftProfiles.FLAT, r.host.state.shiftPoints)

        // Region-locked bike (regionLock == 2) maps to core_error_region_locked.
        r.fake.rejectSpeedLimit = true
        r.fake.regionLock = 2
        try {
            conn.setSpeedLimit(SpeedLimit.NO_LIMIT)
            fail("expected region lock refusal")
        } catch (e: GattException) {
            assertEquals(msg(R.string.core_error_region_locked, SpeedLimit.NO_LIMIT.kmh), e.message)
        }
    }

    // --- Shipping imminent notification vs polled read ----------------------------------------

    @Test
    fun moduleState2FlagsShippingImminentOnlyWhenPushed() = runBlocking {
        val r = rig()
        r.fake.moduleState = 2
        val conn = r.driver.authenticate(s3Bike)

        // Polled read during start() must NOT flag shippingImminent.
        conn.start()
        assertFalse(r.host.state.shippingImminent)

        // Pushed notification of 5562 == 2 DOES flag shippingImminent.
        conn.onNotification(GattClient.Notification(Gatt.MODULE_STATE.id, r.fake.sealForPush(byteArrayOf(2))))
        assertTrue(r.host.state.shippingImminent)
    }

    // --- Bell & clip OAD upload framing -------------------------------------------------------

    @Test
    fun uploadBellAndUploadClipFrameMetadataAndStreamMtuSizedBlocks() = runBlocking {
        val r = rig()
        r.driver.prepare() // sets MTU = 517 -> chunk = 240
        val conn = r.driver.authenticate(s3Bike)

        val payload = BellConverter.vmSound(BellConverter.wav(ShortArray(300) { (it * 50).toShort() }, 44_100))
        var bellDone: Boolean? = null
        conn.uploadBell(payload) { bellDone = it }

        assertEquals(true, bellDone)
        assertFalse(r.host.paused)
        assertNull(r.host.state.upload)
        assertEquals(BellTone.FOGHORN, r.host.state.bell)
        assertEquals(BellTone.FOGHORN.code, r.fake.bellSound)
        assertArrayEquals(payload, r.fake.uploadedBlocks.toByteArray())
        assertEquals(listOf(240, 240, 192), r.fake.blockSizes)

        val size = payload.size
        val expectedBellHeader = byteArrayOf(0x19, 0, 0, (size ushr 8).toByte(), (size and 0xFF).toByte()) + crc32BigEndian(payload)
        assertArrayEquals(expectedBellHeader, r.fake.lastMetadata)

        // ClipSlot upload (LOCK = 0x0C -> filetype 0x0D).
        val clipMeta = ClipSlot.metadata(ClipSlot.LOCK, payload)
        val progresses = mutableListOf<Float>()
        var clipDone: Boolean? = null
        conn.uploadClip(clipMeta, payload, onProgress = { progresses += it }, onDone = { clipDone = it })

        assertEquals(true, clipDone)
        assertArrayEquals(clipMeta, r.fake.lastMetadata)
        assertArrayEquals(payload, r.fake.uploadedBlocks.toByteArray())
        assertTrue("first progress report must fire only after block 1 (> 0f)", progresses.first() > 0f)
        assertEquals(1f, progresses.last())

        // Pushed OAD_STATUS 0x16 (bad checksum) fails the upload instead of reporting success.
        var badDone: Boolean? = null
        // The reason must be in the state when onDone(false) fires: BikeLab.uploadClip reads it right there.
        var errorAtDone: String? = null
        try {
            lateinit var cBad: S3Driver.Connection
            val badFake = object : GattPort by r.fake {
                override suspend fun write(service: UUID, characteristic: UUID, value: ByteArray, withResponse: Boolean) {
                    r.fake.write(service, characteristic, value, withResponse)
                    if (characteristic == Gatt.FIRMWARE_BLOCK.id) {
                        cBad.onNotification(GattClient.Notification(Gatt.OAD_STATUS.id, r.fake.sealForPush(byteArrayOf(0x16))))
                    }
                }
            }
            val rBad = rig(fake = r.fake)
            val dBad = S3Driver(badFake, rBad.host, rBad.shiftJournal, rBad.speedStore, texts, S3Driver.Timing.ZERO)
            cBad = dBad.authenticate(s3Bike)
            cBad.uploadClip(clipMeta, payload, onProgress = {}, onDone = { badDone = it; errorAtDone = rBad.host.state.lastCommandError })
            fail("expected pushed OAD error 0x16 to fail uploadClip")
        } catch (e: GattException) {
            assertEquals(false, badDone)
            assertEquals(msg(R.string.core_oad_bad_checksum), errorAtDone)
            assertEquals(msg(R.string.core_oad_bad_checksum), e.message)
        }
    }

    // --- VanMoofApi customer data parser ------------------------------------------------------

    @Test
    fun parseCustomerDataExtractsAccountBikesNormalizesMacAndSkipsIncompleteOnes() {
        val json = JSONObject(
            """
            {
              "data": {
                "bikeDetails": [
                  {
                    "id": 138001,
                    "name": "City S3",
                    "ownerName": "Alex",
                    "macAddress": "74-d2-85-11-22-33",
                    "frameNumber": "ES3123456",
                    "modelName": "VanMoof S3",
                    "bleProfile": "ELECTRIFIED_2021",
                    "modelColor": { "primary": "#1E2226", "secondary": "#00A3E0" },
                    "links": { "thumbnail": "https://example.invalid/s3.png" },
                    "key": {
                      "encryptionKey": "AABBCCDDEEFF00112233445566778899",
                      "userKeyId": 2
                    }
                  },
                  {
                    "id": 2001,
                    "name": "Pending Factory Bike",
                    "macAddress": "74:D2:85:00:00:01"
                  },
                  {
                    "id": 3001,
                    "name": "Cloud S5",
                    "key": { "encryptionKey": "00112233445566778899aabbccddeeff", "userKeyId": 1 }
                  }
                ]
              }
            }
            """.trimIndent(),
        )

        val parsed = VanMoofApi.parseCustomerData(json)
        assertEquals(1, parsed.bikes.size)
        assertEquals(listOf("Pending Factory Bike", "Cloud S5"), parsed.skipped)

        val b = parsed.bikes.single()
        assertEquals(138001L, b.id)
        assertEquals("City S3", b.name)
        assertEquals("74:D2:85:11:22:33", b.mac)
        assertEquals("aabbccddeeff00112233445566778899", b.encryptionKey)
        assertEquals(2, b.userKeyId)
        assertEquals("ELECTRIFIED_2021", b.bleProfile)
        assertTrue(b.fromAccount)
    }
}
