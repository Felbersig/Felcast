package com.felcast.sender

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.felcast.sender.databinding.ActivityMainBinding

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding

    private val projectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            val svc = Intent(this, CastService::class.java).apply {
                action = CastService.ACTION_START
                putExtra(CastService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(CastService.EXTRA_RESULT_DATA, result.data)
                putExtra(CastService.EXTRA_HOST, binding.txtHost.text.toString().trim())
            }
            ContextCompat.startForegroundService(this, svc)
        } else {
            setStatus(getString(R.string.status_denied))
        }
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { granted ->
        if (granted[Manifest.permission.RECORD_AUDIO] == false) {
            setStatus(getString(R.string.status_no_audio))
        }
        requestProjection()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.btnAction.setOnClickListener {
            if (CastService.isRunning) stopCasting() else beginCasting()
        }

        CastService.statusListener = { text -> runOnUiThread { setStatus(text) } }
    }

    override fun onResume() {
        super.onResume()
        refreshButton()
    }

    override fun onDestroy() {
        if (isFinishing) CastService.statusListener = null
        super.onDestroy()
    }

    private fun beginCasting() {
        val needed = buildList {
            if (ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED
            ) add(Manifest.permission.RECORD_AUDIO)

            if (Build.VERSION.SDK_INT >= 33 &&
                ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) add(Manifest.permission.POST_NOTIFICATIONS)
        }

        if (needed.isNotEmpty()) {
            permissionLauncher.launch(needed.toTypedArray())
        } else {
            requestProjection()
        }
    }

    private fun requestProjection() {
        val pm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        projectionLauncher.launch(pm.createScreenCaptureIntent())
    }

    private fun stopCasting() {
        startService(Intent(this, CastService::class.java).setAction(CastService.ACTION_STOP))
        refreshButton()
    }

    private fun setStatus(text: String) {
        binding.txtStatus.text = text
        refreshButton()
    }

    private fun refreshButton() {
        binding.btnAction.setText(if (CastService.isRunning) R.string.btn_stop else R.string.btn_start)
    }
}
