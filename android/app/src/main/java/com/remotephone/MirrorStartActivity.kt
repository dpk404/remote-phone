package com.remotephone

import android.app.Activity
import android.app.KeyguardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts

/** Requests screen-capture consent on behalf of the Quick Settings tile. */
class MirrorStartActivity : ComponentActivity() {
    private val projectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val data = result.data
        if (result.resultCode == Activity.RESULT_OK && data != null) {
            val intent = Intent(this, ScreenCaptureService::class.java).apply {
                action = ScreenCaptureService.ACTION_START
                putExtra(ScreenCaptureService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(ScreenCaptureService.EXTRA_RESULT_DATA, data)
                putExtra(ScreenCaptureService.EXTRA_AUDIO, Prefs.audio(this@MirrorStartActivity))
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(intent) else startService(intent)
        } else {
            Toast.makeText(this, R.string.tile_denied, Toast.LENGTH_SHORT).show()
        }
        MirrorTileService.refresh(this)
        finish()
    }

    private val notificationPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { launchProjection() }

    private var waitingForUnlock = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (ScreenCaptureService.isActive()) {
            finish()
            return
        }
        // Recreated while waiting for the unlock: the old instance's dismiss callback never arrives, so start over
        if (savedInstanceState?.getBoolean("waiting_for_unlock") == false) return
        val keyguard = getSystemService(KeyguardManager::class.java)
        if (Build.VERSION.SDK_INT in Build.VERSION_CODES.O until Build.VERSION_CODES.UPSIDE_DOWN_CAKE && keyguard.isKeyguardLocked) {
            waitingForUnlock = true
            // shortcut: asked at once, Android 13 hides the PIN prompt again while this launch settles; 1 s is measured on emulators only
            window.decorView.postDelayed({
                // Screen turned off during the wait: asking now would bring the consent up at the next unlock
                if (!getSystemService(PowerManager::class.java).isInteractive) return@postDelayed finish()
                // The user may have unlocked within that second, for example with a fingerprint
                if (!keyguard.isKeyguardLocked) return@postDelayed askNotifications()
                keyguard.requestDismissKeyguard(this, object : KeyguardManager.KeyguardDismissCallback() {
                    override fun onDismissSucceeded() = askNotifications()
                    override fun onDismissCancelled() = finish()
                    override fun onDismissError() = finish()
                })
            }, 1000)
        } else {
            askNotifications()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean("waiting_for_unlock", waitingForUnlock)
    }

    private fun askNotifications() {
        // noHistory finishes this activity if the screen turns off during the wait, and a dead launcher throws
        if (isFinishing || isDestroyed) return
        waitingForUnlock = false
        // Same request as MainActivity: without it a tile-only start shows no notification to approve computers
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermission.launch(android.Manifest.permission.POST_NOTIFICATIONS)
        } else {
            launchProjection()
        }
    }

    private fun launchProjection() {
        val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        projectionLauncher.launch(manager.createScreenCaptureIntent())
    }
}
