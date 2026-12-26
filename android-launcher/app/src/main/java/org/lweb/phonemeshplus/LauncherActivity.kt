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

/**
 * Native PhoneMesh launcher. Google Nearby Connections is attached only after
 * the Android runtime permissions required by the current OS are granted.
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
            text = "Router ready • checking Nearby permissions"
            textSize = 16f
            setPadding(0, 32, 0, 0)
        }
        root.addView(status)
        setContentView(root)

        startNearbyWhenPermitted()
    }

    private fun requiredNearbyPermissions(): Array<String> {
        val permissions = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            permissions += Manifest.permission.BLUETOOTH_SCAN
            permissions += Manifest.permission.BLUETOOTH_ADVERTISE
            permissions += Manifest.permission.BLUETOOTH_CONNECT
        } else {
            permissions += Manifest.permission.ACCESS_FINE_LOCATION
        }
        if (Build.VERSION.SDK_INT >= 33) {
            permissions += Manifest.permission.NEARBY_WIFI_DEVICES
        }
        return permissions.distinct().toTypedArray()
    }

    private fun startNearbyWhenPermitted() {
        val missing = requiredNearbyPermissions().filter {
            checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            status.text = "Nearby requires permissions: ${missing.joinToString()}"
            requestPermissions(missing.toTypedArray(), REQUEST_NEARBY_PERMISSIONS)
            return
        }
        try {
            transportManager.attach(NearbyConnectionsTransport(applicationContext))
            status.text = "Google Nearby Connections starting • waiting for peers"
        } catch (error: Exception) {
            status.text = "Nearby could not start: ${error.message ?: error.javaClass.simpleName}"
        }
    }

    @Deprecated("Use the Activity Result API in a later UI lifecycle pass")
    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQUEST_NEARBY_PERMISSIONS) return
        if (requiredNearbyPermissions().all {
                checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED
            }) {
            startNearbyWhenPermitted()
        } else {
            status.text = "Nearby unavailable • required permissions were not granted"
        }
    }

    override fun onDestroy() {
        if (::transportManager.isInitialized) transportManager.close()
        super.onDestroy()
    }

    companion object {
        private const val REQUEST_NEARBY_PERMISSIONS = 4102
    }
}
