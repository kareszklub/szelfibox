package com.example.szelfiboxapp

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {

    private lateinit var statusView: TextView

    private val permissionRequest =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
            if (result[Manifest.permission.CAMERA] == true) {
                startCameraService()
            } else {
                ServiceStatus.still = "Camera permission denied"
                render()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        statusView = findViewById(R.id.status)

        findViewById<Button>(R.id.capture).setOnClickListener {
            CameraService.instance?.takePhoto(0)
        }
        findViewById<Button>(R.id.stop).setOnClickListener {
            stopService(Intent(this, CameraService::class.java))
            ServiceStatus.client = "service stopped"
            render()
        }
    }

    override fun onStart() {
        super.onStart()
        ServiceStatus.onChange = { render() }
        render()
        ensurePermissionsThenStart()
    }

    override fun onStop() {
        ServiceStatus.onChange = null
        super.onStop()
    }

    private fun ensurePermissionsThenStart() {
        val needed = buildList {
            add(Manifest.permission.CAMERA)
            if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
        }.filter { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }

        if (needed.isEmpty()) startCameraService() else permissionRequest.launch(needed.toTypedArray())
    }

    private fun startCameraService() {
        ContextCompat.startForegroundService(this, Intent(this, CameraService::class.java))
    }

    private fun render() = runOnUiThread { statusView.text = ServiceStatus.text() }
}
