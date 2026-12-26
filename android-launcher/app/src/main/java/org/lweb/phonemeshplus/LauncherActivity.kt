package org.lweb.phonemeshplus

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.LinearLayout
import android.widget.TextView
import org.lweb.phonemeshplus.mesh.HopRouter
import org.lweb.phonemeshplus.mesh.NearbyConnectionsTransport
import org.lweb.phonemeshplus.mesh.PhoneMeshTransportManager
import org.lweb.phonemeshplus.mesh.WifiAwareTransport

/**
 * Native PhoneMesh launcher. Google Nearby Connections and Wi-Fi Aware are
 * attached independently after the required Android runtime permissions.
 */
class LauncherActivity : Activity() {
    private lateinit var status: TextView
    private lateinit var router: HopRouter
    private lateinit var transportManager: PhoneMeshTransportManager

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        router = HopRouter(
            onLocalPacket = { packet ->
                runOnUiThread {
                    status.text = "Received ${packet.type.name} • hops ${packet.hopCount} • id ${packet.packetId.toULong().toString(16)}"
                }
            },
            onReceiveResult = { transportId, result ->
                runOnUiThread {
                    status.text = "Ingress $transportId: ${result.status} ${result.error ?: result.failedOn}"
                }
            },
            onTransportError = { transportId, error ->
                runOnUiThread {
                    status.text = "Transport $transportId error: ${error.message ?: error.javaClass.simpleName}"
                }
            }
        )
        transportManager = PhoneMeshTransportManager(router)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 48, 40, 40)
        }
        root.addView(TextView(this).apply {
            text = "PhoneMesh+"
            textSize = 28f
        })
        root.addView(TextView(this).apply {
            text = "Native multi-hop router"
            textSize = 14f
        })
        status = TextView(this).apply {
            text = "Router ready • checking native radio permissions"
            textSize = 16f
            setPadding(0, 32, 0, 0)
        }
        root.addView(status)
        setContentView(root)

        startTransportsWhenPermitted()
    }

    private fun requiredTransportPermissions(): Array<String> {
        val permissions = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            permissions += Manifest.permission.BLUETOOTH_SCAN
            permissions += Manifest.permission.BLUETOOTH_ADVERTISE
            permissions += Manifest.permission.BLUETOOTH_CONNECT
        }
        if (Build.VERSION.SDK_INT <= 32) {
            // Wi-Fi Aware discovery on Android 12L and earlier is covered by
            // fine-location permission; API 33+ uses NEARBY_WIFI_DEVICES.
            permissions += Manifest.permission.ACCESS_FINE_LOCATION
        }
        if (Build.VERSION.SDK_INT >= 33) {
            permissions += Manifest.permission.NEARBY_WIFI_DEVICES
        }
        return permissions.distinct().toTypedArray()
    }

    private fun startTransportsWhenPermitted() {
        val missing = requiredTransportPermissions().filter {
            checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            status.text = "Nearby transports require permissions: ${missing.joinToString()}"
            requestPermissions(missing.toTypedArray(), REQUEST_TRANSPORT_PERMISSIONS)
            return
        }

        try {
            transportManager.attach(NearbyConnectionsTransport(applicationContext))
            status.text = "Google Nearby Connections starting • waiting for peers"
        } catch (error: Exception) {
            status.text = "Google Nearby could not start: ${error.message ?: error.javaClass.simpleName}"
        }

        if (packageManager.hasSystemFeature("android.hardware.wifi.aware")) {
            try {
                transportManager.attach(WifiAwareTransport(applicationContext))
                status.text = "Native transports starting • Nearby Connections + Wi-Fi Aware"
            } catch (error: Exception) {
                status.text = "Wi-Fi Aware unavailable: ${error.message ?: error.javaClass.simpleName}"
            }
        } else {
            status.text = "Google Nearby starting • this device has no Wi-Fi Aware feature"
        }
    }

    @Deprecated("Use the Activity Result API in a later UI lifecycle pass")
    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQUEST_TRANSPORT_PERMISSIONS) return
        if (requiredTransportPermissions().all {
                checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED
            }) {
            startTransportsWhenPermitted()
        } else {
            status.text = "Native transports unavailable • required permissions were not granted"
        }
    }

    override fun onDestroy() {
        if (::transportManager.isInitialized) transportManager.close()
        super.onDestroy()
    }

    companion object {
        private const val REQUEST_TRANSPORT_PERMISSIONS = 4102
    }
}
