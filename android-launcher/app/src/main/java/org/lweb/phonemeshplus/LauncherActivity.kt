package org.lweb.phonemeshplus

import android.app.Activity
import android.os.Bundle
import android.widget.LinearLayout
import android.widget.TextView
import org.lweb.phonemeshplus.mesh.HopRouter

/**
 * Minimal native launcher for the raw PhoneMesh router.
 * Transport readiness is reported only after a transport is attached.
 */
class LauncherActivity : Activity() {
    private lateinit var status: TextView
    private lateinit var router: HopRouter

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        router = HopRouter(
            onLocalPacket = { packet ->
                runOnUiThread {
                    status.text = "Received ${packet.type.name} • hops ${packet.hopCount} • id ${packet.packetId.toULong().toString(16)}"
                }
            },
            onReceiveResult = { transportId, result ->
                if (result.status == HopRouter.ReceiveStatus.INVALID ||
                    result.status == HopRouter.ReceiveStatus.LOCAL_DELIVERY_FAILED ||
                    result.status == HopRouter.ReceiveStatus.RELAY_FAILED ||
                    result.status == HopRouter.ReceiveStatus.PARTIALLY_RELAYED
                ) {
                    runOnUiThread {
                        status.text = "Ingress $transportId: ${result.status} ${result.error ?: result.failedOn}"
                    }
                }
            },
            onTransportError = { transportId, error ->
                runOnUiThread {
                    status.text = "Transport $transportId error: ${error.message ?: error.javaClass.simpleName}"
                }
            }
        )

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
            text = "Router ready • no transports attached"
            textSize = 16f
            setPadding(0, 32, 0, 0)
        }
        root.addView(status)
        setContentView(root)
    }

    override fun onDestroy() {
        router.activeTransportIds().forEach(router::detach)
        super.onDestroy()
    }
}
