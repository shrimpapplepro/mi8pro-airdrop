package com.th0rgal.razrairdrop

import android.Manifest
import android.bluetooth.BluetoothManager
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertisingSet
import android.bluetooth.le.AdvertisingSetCallback
import android.bluetooth.le.AdvertisingSetParameters
import android.bluetooth.le.BluetoothLeAdvertiser
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import java.security.SecureRandom

/**
 * Sends Apple's AirDrop Bluetooth advertisement, which makes nearby iPhones,
 * iPads and Macs open AirDrop and answer.
 *
 * A receiver opens AirDrop when it notices a sender, and closes it 20 to 33 s
 * after it last noticed that sender. Two things about that (macOS 27):
 *
 * - It notices an unchanging advertisement once, so the random tag in it
 *   changes every few seconds while someone is choosing or sending.
 * - It tells senders apart by their Bluetooth address, and closes AirDrop when
 *   it loses one, even while it hears another. Android gives each advertising
 *   set its own address, so there is one set, which is paused and resumed
 *   instead of stopped and started, and removed only once receivers have
 *   forgotten it.
 */
object AirDropBleWake {
    private const val TAG = "AirDropBleWake"
    private const val APPLE_COMPANY_ID = 0x004C
    private const val NEW_TAG_MS = 5_000L
    private const val FORGOTTEN_MS = 60_000L
    private const val ANSWER_MS = 1_500L

    private enum class Level { OFF, LOW, HIGH }

    private val lock = Any()
    private val random = SecureRandom()
    private val handler = Handler(Looper.getMainLooper())

    private var advertiser: BluetoothLeAdvertiser? = null
    private var callback: AdvertisingSetCallback? = null
    /** Null until the set has started. */
    private var set: AdvertisingSet? = null
    private var level = Level.OFF
    /** The set said it is advertising since we last asked it to. */
    private var confirmed = false

    private var shareActive = false
    private var sendActive = false
    private var discoverableActive = false

    private val newTag = object : Runnable {
        override fun run() {
            synchronized(lock) {
                if (level != Level.HIGH) return
                onSet("Changing the tag") { it.setAdvertisingData(advertisement()) }
                handler.postDelayed(this, NEW_TAG_MS)
            }
        }
    }
    private val removeSet = Runnable { synchronized(lock) { removeLocked() } }

    /** Version 3 of the AirDrop advertisement: a random tag and no contact hashes ("Everyone"). */
    private fun advertisement(): AdvertiseData {
        val payload = ByteArray(20)
        payload[0] = 0x05
        payload[1] = 0x12
        payload[2] = 0x40
        ByteArray(3).also(random::nextBytes).copyInto(payload, destinationOffset = 3)
        payload[10] = 0x03
        return AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .setIncludeTxPowerLevel(false)
            .addManufacturerData(APPLE_COMPANY_ID, payload)
            .build()
    }

    private fun parameters(level: Level): AdvertisingSetParameters =
        AdvertisingSetParameters.Builder()
            .setLegacyMode(true)
            .setConnectable(true)
            .setScannable(true)
            .setInterval(
                if (level == Level.HIGH) AdvertisingSetParameters.INTERVAL_LOW
                else AdvertisingSetParameters.INTERVAL_MEDIUM,
            )
            .setTxPowerLevel(
                if (level == Level.HIGH) AdvertisingSetParameters.TX_POWER_HIGH
                else AdvertisingSetParameters.TX_POWER_MEDIUM,
            )
            .build()

    fun hasPermission(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            return ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.BLUETOOTH_ADVERTISE,
            ) == PackageManager.PERMISSION_GRANTED
        }
        return true
    }

    /** The share sheet is open. */
    fun setShareActive(context: Context, active: Boolean): Boolean = synchronized(lock) {
        shareActive = active
        syncLocked(context.applicationContext)
    }

    /** A transfer is on its way: the receiver has to stay open until it has the request. */
    fun setSendActive(context: Context, active: Boolean): Boolean = synchronized(lock) {
        sendActive = active
        syncLocked(context.applicationContext)
    }

    fun setDiscoverableActive(context: Context, active: Boolean): Boolean = synchronized(lock) {
        discoverableActive = active
        syncLocked(context.applicationContext)
    }

    internal fun startInternal(context: Context, lowPower: Boolean = false): Boolean = synchronized(lock) {
        val low = lowPower && !shareActive && !sendActive
        startLocked(context.applicationContext, if (low) Level.LOW else Level.HIGH)
    }

    internal fun stopInternal() = synchronized(lock) { pauseLocked() }

    private fun syncLocked(appContext: Context): Boolean = when {
        shareActive || sendActive -> {
            AirDropWakeService.sync(appContext, active = true, lowPower = false)
            startLocked(appContext, Level.HIGH)
        }
        discoverableActive -> {
            AirDropWakeService.sync(appContext, active = true, lowPower = true)
            true
        }
        else -> {
            AirDropWakeService.sync(appContext, active = false, lowPower = true)
            false
        }
    }

    private fun startLocked(appContext: Context, wanted: Level): Boolean {
        if (!hasPermission(appContext)) {
            Log.w(TAG, "BLUETOOTH_ADVERTISE not granted; skipping Apple BLE wake")
            removeLocked()
            return false
        }
        val btManager = appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter = btManager?.adapter
        if (adapter == null || !adapter.isEnabled) {
            Log.w(TAG, "Bluetooth adapter disabled; skipping Apple BLE wake")
            forgetLocked()
            return false
        }

        handler.removeCallbacks(removeSet)
        if (callback != null) {
            if (level != wanted) {
                level = wanted
                // Still starting: onAdvertisingSetStarted does this.
                if (set != null) retuneLocked(appContext)
            }
            return true
        }

        val adv = adapter.bluetoothLeAdvertiser ?: run {
            Log.w(TAG, "BLE advertising unsupported on this adapter")
            return false
        }
        val cb = object : AdvertisingSetCallback() {
            override fun onAdvertisingSetStarted(started: AdvertisingSet?, txPower: Int, status: Int) {
                synchronized(lock) {
                    if (callback !== this) return
                    if (status == ADVERTISE_SUCCESS && started != null) {
                        set = started
                        confirmed = true
                        Log.i(TAG, "advertising ($wanted)")
                        if (level != wanted) retuneLocked(appContext)
                    } else {
                        Log.w(TAG, "advertising failed: code=$status")
                        forgetLocked()
                    }
                }
            }

            override fun onAdvertisingEnabled(set: AdvertisingSet?, enable: Boolean, status: Int) {
                synchronized(lock) {
                    if (callback === this && enable && status == ADVERTISE_SUCCESS) confirmed = true
                }
            }
        }
        return runCatching {
            @Suppress("MissingPermission")
            adv.startAdvertisingSet(parameters(wanted), advertisement(), null, null, null, cb)
            advertiser = adv
            callback = cb
            level = wanted
            rotateLocked()
            true
        }.getOrElse { e ->
            Log.w(TAG, "Failed to start advertising ($wanted)", e)
            forgetLocked()
            false
        }
    }

    /** Bring the running or paused set to [level], keeping its address. */
    private fun retuneLocked(appContext: Context) {
        val now = level
        onSet("Changing to $now") {
            it.enableAdvertising(false, 0, 0)
            if (now != Level.OFF) {
                it.setAdvertisingParameters(parameters(now))
                it.setAdvertisingData(advertisement())
                confirmed = false
                it.enableAdvertising(true, 0, 0)
            }
        }
        Log.i(TAG, "advertising ($now)")
        rotateLocked()
        if (now != Level.OFF) {
            // Bluetooth may have been off and on since: then the set is gone.
            val asked = callback
            handler.postDelayed({
                synchronized(lock) {
                    if (callback === asked && level == now && !confirmed) {
                        Log.w(TAG, "the advertising set doesn't answer; starting another")
                        removeLocked()
                        startLocked(appContext, now)
                    }
                }
            }, ANSWER_MS)
        }
    }

    private fun rotateLocked() {
        handler.removeCallbacks(newTag)
        if (level == Level.HIGH) handler.postDelayed(newTag, NEW_TAG_MS)
    }

    private fun pauseLocked() {
        if (callback == null || level == Level.OFF) return
        level = Level.OFF
        handler.removeCallbacks(newTag)
        if (set != null) {
            onSet("Pausing") { it.enableAdvertising(false, 0, 0) }
            Log.i(TAG, "advertising paused")
        }
        handler.removeCallbacks(removeSet)
        handler.postDelayed(removeSet, FORGOTTEN_MS)
    }

    private fun removeLocked() {
        val adv = advertiser
        val cb = callback
        forgetLocked()
        if (adv != null && cb != null) {
            runCatching {
                @Suppress("MissingPermission")
                adv.stopAdvertisingSet(cb)
                Log.i(TAG, "advertising set removed")
            }
        }
    }

    private fun forgetLocked() {
        handler.removeCallbacks(newTag)
        handler.removeCallbacks(removeSet)
        advertiser = null
        callback = null
        set = null
        level = Level.OFF
        confirmed = false
    }

    @Suppress("MissingPermission")
    private inline fun onSet(what: String, action: (AdvertisingSet) -> Unit) {
        val it = set ?: return
        runCatching { action(it) }.onFailure { e -> Log.w(TAG, "$what failed", e) }
    }
}
