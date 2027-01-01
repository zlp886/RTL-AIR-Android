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
import android.widget.TextView
import androidx.core.widget.TextViewCompat
import androidx.fragment.app.Fragment
import com.example.zlprtl.ui.iss.IssFragment
import com.example.zlprtl.databinding.ActivityMainBinding
import com.example.zlprtl.sdr.ReceiveMode
import com.example.zlprtl.sdr.SdrReceiver
import com.example.zlprtl.ui.airband.AirbandFragment
import com.example.zlprtl.ui.aircraft.AircraftFragment
import com.example.zlprtl.ui.sstv.SstvFragment
import com.google.android.material.color.MaterialColors

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding

    // The space station screen needs no dongle, so it is not a receive mode: it is shown
    // over whatever the receiver is doing, which carries on.
    private var showingIss = false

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

        showingIss = savedInstanceState?.getBoolean(STATE_SHOWING_ISS) ?: false
        setUpFeatureList()

        if (savedInstanceState == null) {
            startReceiverIfDongleAttached(intent)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        startReceiverIfDongleAttached(intent)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_SHOWING_ISS, showingIss)
    }

    /**
     * The dongle does one thing at a time: each row of the feature list is a receive mode,
     * except the space station information, which only computes.
     */
    private fun setUpFeatureList() {
        val rows = mapOf(
            ReceiveMode.ADSB to binding.featureAdsb,
            ReceiveMode.AIS to binding.featureAis,
            ReceiveMode.APRS to binding.featureAprs,
            ReceiveMode.AIRBAND to binding.featureAirband,
            ReceiveMode.SSTV to binding.featureSstv,
        )
        val render = {
            val selected = SdrReceiver.mode.value ?: ReceiveMode.ADSB
            showScreenFor(selected)
            for ((mode, row) in rows) highlight(row, !showingIss && mode == selected)
            highlight(binding.featureIss, showingIss)
        }
        for ((mode, row) in rows) {
            row.setOnClickListener {
                showingIss = false
                SdrReceiver.setMode(this, mode)
                // Choosing the mode already in use changes nothing the observer would see.
                render()
            }
        }
        binding.featureIss.setOnClickListener {
            showingIss = true
            render()
        }
        SdrReceiver.mode.observe(this) { render() }
    }

    private fun highlight(row: TextView, isSelected: Boolean) {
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

    /** Voice and pictures have their own screens; the other modes share the map screen. */
    private fun showScreenFor(mode: ReceiveMode) {
        val wanted = when {
            showingIss -> IssFragment::class.java
            else -> screenOf(mode)
        }
        val current = supportFragmentManager.findFragmentById(R.id.feature_container)
        if (current?.javaClass == wanted) return
        supportFragmentManager.beginTransaction()
            .setReorderingAllowed(true)
            .replace(R.id.feature_container, wanted, null)
            // At once, so that asking again before it has happened does not replace twice.
            .commitNow()
    }

    private fun screenOf(mode: ReceiveMode): Class<out Fragment> = when (mode) {
            ReceiveMode.AIRBAND -> AirbandFragment::class.java
            ReceiveMode.SSTV -> SstvFragment::class.java
            else -> AircraftFragment::class.java
    }

    /** Plugging in the dongle launches this activity; start receiving right away. */
    private fun startReceiverIfDongleAttached(intent: Intent?) {
        if (intent?.action == UsbManager.ACTION_USB_DEVICE_ATTACHED) {
            SdrReceiver.start(this)
        }
    }

    private companion object {
        const val STATE_SHOWING_ISS = "showing_iss"
    }
}
