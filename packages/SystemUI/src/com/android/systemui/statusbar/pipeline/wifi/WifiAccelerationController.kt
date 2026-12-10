/*
 * Copyright (C) 2026 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.systemui.statusbar.pipeline.wifi

import android.content.Context
import android.database.ContentObserver
import android.net.ConnectivityManager
import android.net.MacAddress
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.ScanResult
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSpecifier
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import com.android.systemui.CoreStartable
import com.android.systemui.dagger.SysUISingleton
import com.android.systemui.dagger.qualifiers.Application
import com.android.systemui.statusbar.pipeline.wifi.data.repository.WifiRepository
import com.android.systemui.statusbar.pipeline.wifi.shared.model.WifiNetworkModel
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Manages Dual-band Wi-Fi (Multi-Internet STA+STA) and Wi-Fi + Mobile Data Boost
 * based on user toggles in Settings.Global.
 */
@SysUISingleton
class WifiAccelerationController
@Inject
constructor(
    private val context: Context,
    private val wifiManager: WifiManager?,
    private val connectivityManager: ConnectivityManager,
    private val wifiRepository: WifiRepository,
    @Application private val scope: CoroutineScope,
) : CoreStartable {

    private var dualWifiCallback: ConnectivityManager.NetworkCallback? = null
    private var requestedDualBand: Int = ScanResult.UNSPECIFIED
    private var requestedDualBssid: String? = null
    private var cellularBoostCallback: ConnectivityManager.NetworkCallback? = null
    private var lastPrimaryActive: Boolean = false

    override fun start() {
        val resolver = context.contentResolver
        val observer =
            object : ContentObserver(Handler(Looper.getMainLooper())) {
                override fun onChange(selfChange: Boolean) {
                    reconcileState()
                }
            }
        resolver.registerContentObserver(
            Settings.Global.getUriFor(KEY_DUAL_WIFI),
            false,
            observer,
        )
        resolver.registerContentObserver(
            Settings.Global.getUriFor(KEY_DUAL_WIFI_SECONDARY_SSID),
            false,
            observer,
        )
        resolver.registerContentObserver(
            Settings.Global.getUriFor(KEY_DUAL_WIFI_SECONDARY_BSSID),
            false,
            observer,
        )
        resolver.registerContentObserver(
            Settings.Global.getUriFor(KEY_CELLULAR_BOOST),
            false,
            observer,
        )

        scope.launch {
            wifiRepository.wifiNetwork.collect { model ->
                lastPrimaryActive = model is WifiNetworkModel.Active
                reconcileState()
            }
        }
    }

    @Synchronized
    private fun reconcileState() {
        val resolver = context.contentResolver
        val dualWifiEnabled = Settings.Global.getInt(resolver, KEY_DUAL_WIFI, 0) == 1
        val cellularBoostEnabled = Settings.Global.getInt(resolver, KEY_CELLULAR_BOOST, 0) == 1

        reconcileDualWifi(dualWifiEnabled && lastPrimaryActive, dualWifiEnabled)
        reconcileCellularBoost(cellularBoostEnabled && lastPrimaryActive)
    }

    private fun reconcileDualWifi(shouldRequest: Boolean, settingEnabled: Boolean) {
        val wm = wifiManager ?: return
        if (!wm.isStaConcurrencyForMultiInternetSupported) {
            releaseDualWifiRequest()
            return
        }

        try {
            val targetMode =
                if (settingEnabled) {
                    WifiManager.WIFI_MULTI_INTERNET_MODE_MULTI_AP
                } else {
                    WifiManager.WIFI_MULTI_INTERNET_MODE_DISABLED
                }
            if (wm.staConcurrencyForMultiInternetMode != targetMode) {
                wm.setStaConcurrencyForMultiInternetMode(targetMode)
            }
        } catch (e: SecurityException) {
            Log.w(TAG, "Failed to update Multi-Internet mode", e)
            return
        } catch (e: RuntimeException) {
            Log.w(TAG, "Error updating Multi-Internet mode", e)
            return
        }

        if (!shouldRequest) {
            releaseDualWifiRequest()
            return
        }

        val primaryFreq = getPrimaryWifiFrequency(wm)
        if (primaryFreq < 0) {
            return
        }
        val targetBand =
            when {
                primaryFreq in 2400..2500 -> ScanResult.WIFI_BAND_5_GHZ
                primaryFreq >= 4900 -> ScanResult.WIFI_BAND_24_GHZ
                else -> ScanResult.UNSPECIFIED
            }
        if (targetBand == ScanResult.UNSPECIFIED) {
            releaseDualWifiRequest()
            return
        }
        val resolver = context.contentResolver
        val preferredSsid =
            Settings.Global.getString(resolver, KEY_DUAL_WIFI_SECONDARY_SSID)?.trim().orEmpty()
        val storedBssid =
            Settings.Global.getString(resolver, KEY_DUAL_WIFI_SECONDARY_BSSID)?.trim().orEmpty()
        val targetBssid = resolveSecondaryBssid(wm, targetBand, preferredSsid, storedBssid)

        if (dualWifiCallback != null &&
                requestedDualBand == targetBand &&
                requestedDualBssid == targetBssid) {
            return
        }

        releaseDualWifiRequest()
        val specifierBuilder = WifiNetworkSpecifier.Builder().setBand(targetBand)
        if (!targetBssid.isNullOrEmpty()) {
            try {
                specifierBuilder.setBssid(MacAddress.fromString(targetBssid))
            } catch (e: IllegalArgumentException) {
                Log.w(TAG, "Ignoring invalid secondary BSSID: $targetBssid", e)
            }
        }
        val specifier = specifierBuilder.build()
        val request =
            NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .setNetworkSpecifier(specifier)
                .build()
        val callback =
            object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    if (network != connectivityManager.activeNetwork) {
                        _isDualWifiActive.value = true
                        Log.d(TAG, "Secondary Multi-Internet Wi-Fi available: net=$network band=$targetBand")
                    }
                }

                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                    if (network != connectivityManager.activeNetwork &&
                            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                        _isDualWifiActive.value = true
                    }
                }

                override fun onLost(network: Network) {
                    _isDualWifiActive.value = false
                    Log.d(TAG, "Secondary Multi-Internet Wi-Fi lost")
                }

                override fun onUnavailable() {
                    _isDualWifiActive.value = false
                    Log.d(TAG, "Secondary Multi-Internet Wi-Fi unavailable for band=$targetBand")
                }
            }
        try {
            connectivityManager.requestNetwork(request, callback)
            dualWifiCallback = callback
            requestedDualBand = targetBand
            requestedDualBssid = targetBssid
        } catch (e: RuntimeException) {
            Log.w(TAG, "Failed to request secondary Wi-Fi network", e)
        }
    }

    private fun releaseDualWifiRequest() {
        dualWifiCallback?.let { cb ->
            try {
                connectivityManager.unregisterNetworkCallback(cb)
            } catch (e: IllegalArgumentException) {
                // Already unregistered
            }
        }
        dualWifiCallback = null
        requestedDualBand = ScanResult.UNSPECIFIED
        requestedDualBssid = null
        _isDualWifiActive.value = false
    }

    private fun getPrimaryWifiFrequency(wm: WifiManager): Int {
        val activeNet = connectivityManager.activeNetwork
        val caps = activeNet?.let { connectivityManager.getNetworkCapabilities(it) }
        if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
            val info = caps.transportInfo as? WifiInfo
            if (info != null && info.frequency > 0) {
                return info.frequency
            }
        }
        // Keep current request stable if activeNetwork lacked WifiInfo while dual-STA is active.
        if (dualWifiCallback != null) {
            return -1
        }
        @Suppress("DEPRECATION")
        return wm.connectionInfo?.frequency ?: 0
    }

    @Suppress("DEPRECATION")
    private fun resolveSecondaryBssid(
        wm: WifiManager,
        targetBand: Int,
        preferredSsid: String,
        storedBssid: String,
    ): String? {
        if (preferredSsid.isEmpty()) return null
        val match =
            try {
                wm.scanResults
                    ?.asSequence()
                    ?.filter { sr ->
                        val ssid = sr.SSID?.trim('"') ?: ""
                        val inTargetBand =
                            when (targetBand) {
                                ScanResult.WIFI_BAND_24_GHZ -> sr.frequency in 2400..2500
                                ScanResult.WIFI_BAND_5_GHZ -> sr.frequency >= 4900
                                else -> false
                            }
                        ssid == preferredSsid && inTargetBand && !sr.BSSID.isNullOrEmpty()
                    }
                    ?.maxByOrNull { it.level }
            } catch (e: SecurityException) {
                null
            }
        return match?.BSSID ?: storedBssid.takeIf { it.isNotEmpty() }
    }

    private fun reconcileCellularBoost(shouldEnable: Boolean) {
        if (!shouldEnable) {
            releaseCellularBoostRequest()
            return
        }
        if (cellularBoostCallback != null) {
            return
        }
        val request =
            NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
        val callback =
            object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    _isCellularBoostActive.value = true
                }

                override fun onLost(network: Network) {
                    _isCellularBoostActive.value = false
                }

                override fun onUnavailable() {
                    _isCellularBoostActive.value = false
                }
            }
        try {
            connectivityManager.requestNetwork(request, callback)
            cellularBoostCallback = callback
        } catch (e: RuntimeException) {
            Log.w(TAG, "Failed to request cellular boost network", e)
            _isCellularBoostActive.value = false
        }
    }

    private fun releaseCellularBoostRequest() {
        cellularBoostCallback?.let { cb ->
            try {
                connectivityManager.unregisterNetworkCallback(cb)
            } catch (e: IllegalArgumentException) {
                // Already unregistered
            }
        }
        cellularBoostCallback = null
        _isCellularBoostActive.value = false
    }

    companion object {
        private const val TAG = "WifiAccelerationCtrl"
        const val KEY_DUAL_WIFI = "wifi_acceleration_dual_wifi"
        const val KEY_CELLULAR_BOOST = "wifi_acceleration_cellular_boost"
        const val KEY_DUAL_WIFI_SECONDARY_SSID = "wifi_acceleration_dual_wifi_secondary_ssid"
        const val KEY_DUAL_WIFI_SECONDARY_BSSID = "wifi_acceleration_dual_wifi_secondary_bssid"

        private val _isDualWifiActive = MutableStateFlow(false)
        val isDualWifiActive: StateFlow<Boolean> = _isDualWifiActive.asStateFlow()

        private val _isCellularBoostActive = MutableStateFlow(false)
        val isCellularBoostActive: StateFlow<Boolean> = _isCellularBoostActive.asStateFlow()
    }
}
