package com.remotestream.camera

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.core.content.ContextCompat
import com.remotestream.camera.service.LocationReporter
import com.remotestream.camera.ui.screens.MainScreen
import com.remotestream.camera.ui.theme.RemoteCameraStreamerTheme
import com.remotestream.camera.ui.viewmodel.CameraViewModel

class MainActivity : ComponentActivity() {

    private val viewModel: CameraViewModel by viewModels()

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { permissions ->
        val cameraGranted = permissions[Manifest.permission.CAMERA] == true
        val micGranted = permissions[Manifest.permission.RECORD_AUDIO] == true

        if (cameraGranted && micGranted) {
            viewModel.reconnectSignaling()
        } else {
            Toast.makeText(
                this,
                "Camera and Microphone permissions are required for remote streaming.",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private val locationPermissions = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        if (LocationReporter.hasForegroundPermission(this)) requestLocationAccess()
    }

    private val backgroundLocationPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { viewModel.reconnectSignaling() }

    private val callLogPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (!granted) {
            Toast.makeText(this, "Call log access is unavailable. Check the app's Android permissions.", Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        checkAndRequestPermissions()

        setContent {
            RemoteCameraStreamerTheme {
                MainScreen(
                    viewModel = viewModel,
                    onLocationPermissions = ::requestLocationAccess,
                    onCallLogPermission = { callLogPermission.launch(Manifest.permission.READ_CALL_LOG) }
                )
            }
        }
    }

    private fun requestLocationAccess() {
        when {
            !LocationReporter.hasForegroundPermission(this) -> locationPermissions.launch(
                arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
            )
            Build.VERSION.SDK_INT == Build.VERSION_CODES.Q &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_BACKGROUND_LOCATION) !=
                PackageManager.PERMISSION_GRANTED ->
                backgroundLocationPermission.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
            !LocationReporter.canShareInBackground(this) -> startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))
            )
        }
    }

    private fun checkAndRequestPermissions() {
        val permissions = mutableListOf(
            Manifest.permission.CAMERA,
            Manifest.permission.RECORD_AUDIO
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            permissions.add(Manifest.permission.POST_NOTIFICATIONS)
        }

        val missing = permissions.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }

        if (missing.isNotEmpty()) {
            permissionLauncher.launch(missing.toTypedArray())
        } else {
            viewModel.reconnectSignaling()
        }
    }

    override fun onResume() {
        super.onResume()
        viewModel.reconnectSignaling()
    }

    override fun onStop() {
        super.onStop()
        Log.i("MainActivity", "[${System.currentTimeMillis()}] MainActivity.onStop() — socket remains in CameraStreamingService")
    }

}
