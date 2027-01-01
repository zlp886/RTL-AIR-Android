package com.example.zlprtl.ui.airband

import android.os.Bundle
import android.os.SystemClock
import android.text.InputType
import android.text.format.DateUtils
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.Fragment
import androidx.lifecycle.ViewModelProvider
import androidx.recyclerview.widget.RecyclerView
import com.example.zlprtl.R
import com.example.zlprtl.databinding.FragmentAirbandBinding
import com.example.zlprtl.databinding.ItemAircraftBinding
import com.example.zlprtl.sdr.AirbandAudio
import com.example.zlprtl.sdr.AirbandChannel
import com.example.zlprtl.sdr.AirbandChannels
import com.example.zlprtl.sdr.SdrReceiver
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Air traffic control voice: the tuned frequency with its controls in the centre and the
 * channel list on the right. Tapping a channel tunes to it; any other frequency can be
 * typed in. What is heard can be recorded.
 */
class AirbandFragment : Fragment() {

    private var _binding: FragmentAirbandBinding? = null

    // This property is only valid between onCreateView and
    // onDestroyView.
    private val binding get() = _binding!!

    private lateinit var viewModel: AirbandViewModel
    private var gainSteps: List<Int> = emptyList()

    // Redraws the length of the running recording once a second.
    private val recordingTicker = object : Runnable {
        override fun run() {
            renderRecording()
            _binding?.root?.postDelayed(this, 1000)
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        viewModel = ViewModelProvider(this).get(AirbandViewModel::class.java)
        _binding = FragmentAirbandBinding.inflate(inflater, container, false)
        val root: View = binding.root

        setUpChannels()
        setUpRecording()
        setUpGainControls()

        binding.buttonEnterFrequency.setOnClickListener { showFrequencyInput() }

        viewModel.squelch.observe(viewLifecycleOwner) { binding.checkboxSquelch.isChecked = it }
        binding.checkboxSquelch.setOnCheckedChangeListener { _, checked ->
            SdrReceiver.setSquelch(requireContext(), checked)
        }

        viewModel.signal.observe(viewLifecycleOwner) { renderSignal() }
        viewModel.status.observe(viewLifecycleOwner) { status ->
            binding.textStatus.text =
                listOf(getString(status.messageRes), status.detail).filter { it.isNotEmpty() }
                    .joinToString(" ")
            binding.buttonToggle.setText(
                if (status.running) R.string.action_stop else R.string.action_start
            )
            // Reception lives in this process, so keep the tablet awake while it runs.
            root.keepScreenOn = status.running
            binding.buttonToggle.setOnClickListener {
                if (status.running) {
                    SdrReceiver.stop(requireContext())
                } else {
                    SdrReceiver.start(requireContext())
                }
            }
            renderSignal()
        }
        return root
    }

    /** The list on the right; the channel being listened to is highlighted. */
    private fun setUpChannels() {
        val adapter = ChannelAdapter(AirbandChannels.ALL) { channel ->
            viewModel.pick(channel.number)
            SdrReceiver.setAirbandFrequency(requireContext(), channel.hz)
        }
        binding.recyclerviewChannels.adapter = adapter
        binding.recyclerviewChannels.itemAnimator = null

        val render = {
            val hz = viewModel.frequencyHz.value
            val channel = currentChannel()
            adapter.selectedNumber = channel?.number
            binding.textFrequency.text =
                getString(R.string.airband_frequency, hz?.let(::formatMhz).orEmpty())
            binding.textChannel.text = if (channel != null) {
                getString(R.string.airband_channel, channel.number, channel.name)
            } else {
                getString(R.string.airband_channel_manual)
            }
        }
        viewModel.frequencyHz.observe(viewLifecycleOwner) { render() }
        viewModel.pickedChannel.observe(viewLifecycleOwner) { render() }

        // Bring the channel in use into view when the screen opens.
        currentChannel()?.let { channel ->
            binding.recyclerviewChannels.scrollToPosition(AirbandChannels.ALL.indexOf(channel))
        }
    }

    /**
     * The listed channel on the tuned frequency: the one the user tapped if it is still
     * tuned in, otherwise the first with that frequency. Null for a typed-in frequency
     * that is not in the list.
     */
    private fun currentChannel(): AirbandChannel? {
        val hz = viewModel.frequencyHz.value
        val matching = AirbandChannels.ALL.filter { it.hz == hz }
        return matching.firstOrNull { it.number == viewModel.pickedChannel.value }
            ?: matching.firstOrNull()
    }

    private fun setUpRecording() {
        binding.buttonRecord.setOnClickListener {
            val recording = viewModel.recordingSince.value != null
            if (!recording && viewModel.status.value?.running != true) {
                Toast.makeText(
                    requireContext(), R.string.airband_record_needs_receiver, Toast.LENGTH_SHORT
                ).show()
            } else {
                SdrReceiver.toggleRecording(requireContext())
            }
        }
        viewModel.recordingSince.observe(viewLifecycleOwner) { since ->
            binding.root.removeCallbacks(recordingTicker)
            if (since != null) recordingTicker.run() else renderRecording()
        }
        viewModel.recordingResult.observe(viewLifecycleOwner) { result ->
            if (result == null) return@observe
            val message = if (result.name != null) {
                getString(R.string.airband_record_saved, AirbandAudio.RECORDINGS_PATH, result.name)
            } else {
                getString(R.string.airband_record_failed)
            }
            Toast.makeText(requireContext(), message, Toast.LENGTH_LONG).show()
            SdrReceiver.clearRecordingResult()
        }
    }

    private fun renderRecording() {
        val binding = _binding ?: return
        val since = viewModel.recordingSince.value
        binding.buttonRecord.text = if (since != null) {
            val seconds = (SystemClock.elapsedRealtime() - since) / 1000
            getString(R.string.airband_record_stop, DateUtils.formatElapsedTime(seconds))
        } else {
            getString(R.string.airband_record)
        }
    }

    private fun renderSignal() {
        val signal = viewModel.signal.value ?: return
        if (viewModel.status.value?.running != true) {
            binding.textSignal.setText(R.string.airband_signal_idle)
            binding.progressSignal.progress = 0
            return
        }
        binding.textSignal.text = getString(
            if (signal.present) R.string.airband_signal_present else R.string.airband_signal_absent,
            signal.levelDb
        )
        // The meter spans the levels that occur in practice.
        val fraction = (signal.levelDb - METER_FLOOR_DB) / (METER_TOP_DB - METER_FLOOR_DB)
        binding.progressSignal.progress = (fraction.coerceIn(0f, 1f) * 100).roundToInt()
    }

    private fun showFrequencyInput() {
        val context = requireContext()
        val input = EditText(context).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            setHint(R.string.airband_frequency_hint)
            setText(viewModel.frequencyHz.value?.let(::formatMhz).orEmpty())
            setSelectAllOnFocus(true)
        }
        val margin = resources.getDimensionPixelSize(R.dimen.pane_padding)
        val container = FrameLayout(context).apply {
            setPadding(margin, margin, margin, 0)
            addView(input)
        }
        AlertDialog.Builder(context)
            .setTitle(R.string.aprs_frequency_input_title)
            .setView(container)
            .setPositiveButton(R.string.action_ok) { _, _ ->
                val range = SdrReceiver.TUNING_RANGE_HZ
                val hz = input.text.toString().trim().toDoubleOrNull()
                    ?.takeIf { it.isFinite() && it < Int.MAX_VALUE / 1e6 }
                    ?.let { (it * 1e6).roundToInt() }
                if (hz != null && hz in range) {
                    viewModel.pick(null)
                    SdrReceiver.setAirbandFrequency(context, hz)
                } else {
                    Toast.makeText(
                        context,
                        getString(
                            R.string.aprs_frequency_invalid,
                            range.first / 1_000_000, range.last / 1_000_000
                        ),
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
        input.requestFocus()
    }

    private fun setUpGainControls() {
        SdrReceiver.loadSettings(requireContext())

        binding.checkboxAutoGain.setOnCheckedChangeListener { _, checked ->
            val current = viewModel.gain.value ?: return@setOnCheckedChangeListener
            SdrReceiver.setGain(requireContext(), current.copy(auto = checked))
        }
        binding.sliderGain.addOnChangeListener { _, value, fromUser ->
            val current = viewModel.gain.value
            val step = gainSteps.getOrNull(value.toInt())
            if (fromUser && current != null && step != null) {
                SdrReceiver.setGain(requireContext(), current.copy(tenthDb = step))
            }
        }
        viewModel.gainSteps.observe(viewLifecycleOwner) {
            gainSteps = it
            renderGain()
        }
        viewModel.gain.observe(viewLifecycleOwner) { renderGain() }
    }

    private fun renderGain() {
        val setting = viewModel.gain.value ?: return
        if (gainSteps.size < 2) return
        val index = gainSteps.indices.minBy { kotlin.math.abs(gainSteps[it] - setting.tenthDb) }

        // Keep the value inside the range while the range itself changes.
        binding.sliderGain.value = 0f
        binding.sliderGain.valueTo = (gainSteps.size - 1).toFloat()
        binding.sliderGain.value = index.toFloat()
        binding.sliderGain.isEnabled = !setting.auto
        binding.checkboxAutoGain.isChecked = setting.auto
        binding.textGain.text = if (setting.auto) {
            getString(R.string.gain_value_auto)
        } else {
            getString(R.string.gain_value, gainSteps[index] / 10.0)
        }
    }

    /** Megahertz with three decimals, or four when the frequency needs them. */
    private fun formatMhz(hz: Int): String =
        String.format(Locale.US, "%.4f", hz / 1e6).let { if (it.endsWith("0")) it.dropLast(1) else it }

    override fun onDestroyView() {
        binding.root.removeCallbacks(recordingTicker)
        super.onDestroyView()
        _binding = null
    }

    private class ChannelAdapter(
        private val channels: List<AirbandChannel>,
        private val onClick: (AirbandChannel) -> Unit,
    ) : RecyclerView.Adapter<ChannelViewHolder>() {

        var selectedNumber: Int? = null
            set(value) {
                if (field == value) return
                val previous = field
                field = value
                channels.forEachIndexed { index, channel ->
                    if (channel.number == previous || channel.number == value) {
                        notifyItemChanged(index)
                    }
                }
            }

        override fun getItemCount() = channels.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ChannelViewHolder {
            val binding =
                ItemAircraftBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            return ChannelViewHolder(binding, onClick)
        }

        override fun onBindViewHolder(holder: ChannelViewHolder, position: Int) {
            val channel = channels[position]
            holder.bind(channel, channel.number == selectedNumber)
        }
    }

    private class ChannelViewHolder(
        private val binding: ItemAircraftBinding,
        private val onClick: (AirbandChannel) -> Unit,
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(channel: AirbandChannel, selected: Boolean) {
            val context = binding.root.context
            binding.textCallsign.text = channel.name
            binding.textIcao.text = context.getString(R.string.airband_channel_number, channel.number)
            binding.textDetails.text = context.getString(
                R.string.airband_frequency, String.format(Locale.US, "%.3f", channel.hz / 1e6)
            )
            binding.root.isActivated = selected
            binding.root.setOnClickListener { onClick(channel) }
        }
    }

    private companion object {
        const val METER_FLOOR_DB = -60f
        const val METER_TOP_DB = -5f
    }
}
