package com.aismartgallery.organizer

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import java.util.concurrent.TimeUnit

class MainActivity : AppCompatActivity() {
    private lateinit var status: TextView

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        val granted = result.values.any { it }
        if (granted) startOrganizer() else Toast.makeText(this, "Media access permission is required to scan your gallery.", Toast.LENGTH_LONG).show()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 64, 48, 40)
        }
        val heading = TextView(this).apply {
            text = "AI Smart Gallery Organizer"
            textSize = 25f
            setTextColor(0xFF183FA8.toInt())
        }
        val intro = TextView(this).apply {
            text = "Photos • Videos • GIFs\n\nThe app analyzes media online and renames the original file. It never deletes media. Each scan processes up to 5 files to reduce battery and data use."
            textSize = 16f
            setPadding(0, 24, 0, 24)
        }
        status = TextView(this).apply {
            text = "Status: Not running"
            textSize = 15f
            setPadding(0, 12, 0, 24)
        }
        val start = Button(this).apply {
            text = "Allow access & start scanning"
            setOnClickListener { requestMediaPermission() }
        }
        val scanNow = Button(this).apply {
            text = "Scan a small batch now"
            setOnClickListener {
                if (hasMediaPermission()) enqueueOneBatch() else requestMediaPermission()
            }
        }
        val stop = Button(this).apply {
            text = "Pause background scanning"
            setOnClickListener {
                WorkManager.getInstance(this@MainActivity).cancelUniqueWork(OrganizerWorker.PERIODIC_NAME)
                WorkManager.getInstance(this@MainActivity).cancelUniqueWork(OrganizerWorker.ONE_TIME_NAME)
                status.text = "Status: Paused. No more background batches will be scheduled."
            }
        }
        layout.addView(heading)
        layout.addView(intro)
        layout.addView(status)
        layout.addView(start)
        layout.addView(scanNow)
        layout.addView(stop)
        setContentView(layout)
    }

    private fun requestedPermissions(): Array<String> = if (Build.VERSION.SDK_INT >= 34) {
        arrayOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
    } else if (Build.VERSION.SDK_INT >= 33) {
        arrayOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO)
    } else {
        arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
    }

    private fun hasMediaPermission(): Boolean = requestedPermissions().any {
        ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
    }

    private fun requestMediaPermission() = permissionLauncher.launch(requestedPermissions())

    private fun startOrganizer() {
        val constraints = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
        val request = PeriodicWorkRequestBuilder<OrganizerWorker>(15, TimeUnit.MINUTES)
            .setConstraints(constraints)
            .build()
        WorkManager.getInstance(this).enqueueUniquePeriodicWork(
            OrganizerWorker.PERIODIC_NAME, ExistingPeriodicWorkPolicy.UPDATE, request
        )
        enqueueOneBatch()
        status.text = "Status: Running. Android may delay background batches to save battery."
        Toast.makeText(this, "Gallery organizer started", Toast.LENGTH_SHORT).show()
    }

    private fun enqueueOneBatch() {
        val constraints = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
        val request = OneTimeWorkRequestBuilder<OrganizerWorker>().setConstraints(constraints).build()
        WorkManager.getInstance(this).enqueueUniqueWork(OrganizerWorker.ONE_TIME_NAME, ExistingWorkPolicy.KEEP, request)
        status.text = "Status: A batch has been queued. Check again after it finishes."
    }
}
