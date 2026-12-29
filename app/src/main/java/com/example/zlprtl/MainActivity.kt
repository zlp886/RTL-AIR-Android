package com.example.zlprtl

import android.content.Intent
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.hardware.usb.UsbManager
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.widget.TextViewCompat
import com.example.zlprtl.databinding.ActivityMainBinding
import com.example.zlprtl.sdr.ReceiveMode
import com.example.zlprtl.sdr.SdrReceiver
import com.google.android.material.color.MaterialColors

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Restores the receive mode chosen last time before anything displays it.
        SdrReceiver.loadSettings(this)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        // The window is drawn edge to edge: keep the panes clear of system bars and cutouts.
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        val night = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK ==
            Configuration.UI_MODE_NIGHT_YES
        WindowCompat.getInsetsController(window, binding.root).apply {
            isAppearanceLightStatusBars = !night
            isAppearanceLightNavigationBars = !night
        }

        setUpFeatureList()

        if (savedInstanceState == null) {
            startReceiverIfDongleAttached(intent)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        startReceiverIfDongleAttached(intent)
    }

    /** The dongle does one thing at a time: each row of the feature list is a receive mode. */
    private fun setUpFeatureList() {
        val rows = mapOf(
            ReceiveMode.ADSB to binding.featureAdsb,
            ReceiveMode.AIS to binding.featureAis,
            ReceiveMode.APRS to binding.featureAprs,
        )
        for ((mode, row) in rows) {
            row.setOnClickListener { SdrReceiver.setMode(this, mode) }
        }
        SdrReceiver.mode.observe(this) { selected ->
            for ((mode, row) in rows) {
                val isSelected = mode == selected
                row.setBackgroundResource(if (isSelected) R.drawable.bg_feature_selected else 0)
                val color = MaterialColors.getColor(
                    row,
                    if (isSelected) {
                        com.google.android.material.R.attr.colorOnPrimary
                    } else {
                        android.R.attr.textColorPrimary
                    }
                )
                row.setTextColor(color)
                TextViewCompat.setCompoundDrawableTintList(row, ColorStateList.valueOf(color))
            }
        }
    }

    /** Plugging in the dongle launches this activity; start receiving right away. */
    private fun startReceiverIfDongleAttached(intent: Intent?) {
        if (intent?.action == UsbManager.ACTION_USB_DEVICE_ATTACHED) {
            SdrReceiver.start(this)
        }
    }
}
