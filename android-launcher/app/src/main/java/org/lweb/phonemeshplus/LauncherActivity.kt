package org.lweb.phonemeshplus

import android.app.Activity
import android.os.Bundle
import android.widget.TextView

/** Minimal installable shell; transport services are started only by explicit user action. */
class LauncherActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(TextView(this).apply {
            text = "PhoneMesh+\nRP13 transport adapter module installed.\nNo mesh connection is active."
            textSize = 18f
            setPadding(32, 48, 32, 32)
        })
    }
}
