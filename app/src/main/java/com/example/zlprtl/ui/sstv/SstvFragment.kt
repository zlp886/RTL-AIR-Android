package com.example.zlprtl.ui.sstv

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
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.lifecycle.ViewModelProvider
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.example.zlprtl.R
import com.example.zlprtl.databinding.FragmentSstvBinding
import com.example.zlprtl.databinding.ItemSstvPictureBinding
import com.example.zlprtl.sdr.AirbandAudio
import com.example.zlprtl.sdr.SdrReceiver
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Pictures sent by the International Space Station as slow-scan television: the picture
 * builds up line by line in the centre while the station passes, and the pictures received
 * so far are listed on the right. Each one is saved to the gallery when it is complete.
 */
class SstvFragment : Fragment() {

    private var _binding: FragmentSstvBinding? = null

    // This property is only valid between onCreateView and
    // onDestroyView.
    private val binding get() = _binding!!

    private lateinit var viewModel: SstvViewModel
    private var gainSteps: List<Int> = emptyList()
    private var knownPictures = -1

    // Lets the user pick a recording that is not in the app's own list.
    private val pickRecording =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) SdrReceiver.decodeSstvRecording(requireContext(), uri)
        }

    // Redraws the length of the running recording once a second.
    private val recordingTicker = object : Runnable {
        override fun run() {
            renderHint()
            _binding?.root?.postDelayed(this, 1000)
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        viewModel = ViewModelProvider(this).get(SstvViewModel::class.java)
        _binding = FragmentSstvBinding.inflate(inflater, container, false)
        val root: View = binding.root

        setUpPictures()
        setUpRecording()
        setUpDecoding()
        setUpGainControls()

        viewModel.frequencyHz.observe(viewLifecycleOwner) {
            binding.buttonFrequency.text = getString(R.string.airband_frequency, formatMhz(it))
        }
        binding.buttonFrequency.setOnClickListener { showFrequencyChoices() }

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

    private fun setUpPictures() {
        val adapter = PictureAdapter { viewModel.show(it) }
        binding.recyclerviewPictures.adapter = adapter

        viewModel.pictures.observe(viewLifecycleOwner) { pictures ->
            adapter.submitList(pictures) { binding.recyclerviewPictures.scrollToPosition(0) }
            binding.textEmpty.isVisible = pictures.isEmpty()
            // Announce pictures that arrived while this screen was open. Those decoded
            // from a recording are announced together when decoding ends.
            if (knownPictures >= 0 && pictures.size > knownPictures &&
                viewModel.decoding.value != true
            ) {
                val newest = pictures.first()
                val message = if (newest.name != null) {
                    getString(
                        R.string.sstv_picture_saved, SdrReceiver.SSTV_PICTURES_PATH, newest.name
                    )
                } else {
                    getString(R.string.sstv_picture_not_saved)
                }
                Toast.makeText(requireContext(), message, Toast.LENGTH_LONG).show()
            }
            knownPictures = pictures.size
            renderPicture()
        }
        viewModel.live.observe(viewLifecycleOwner) { live ->
            // A picture that starts arriving takes the place of an old one being looked at.
            if (live != null && viewModel.shown.value != null) viewModel.show(null)
            renderPicture()
        }
        viewModel.shown.observe(viewLifecycleOwner) { renderPicture() }
    }

    /** Shows the tapped picture, else the one arriving, else the newest one. */
    private fun renderPicture() {
        val bitmap = viewModel.shown.value?.bitmap
            ?: viewModel.live.value
            ?: viewModel.pictures.value?.firstOrNull()?.bitmap
        binding.imagePicture.setImageBitmap(bitmap)
    }

    private fun setUpRecording() {
        viewModel.autoRecord.observe(viewLifecycleOwner) {
            binding.checkboxAutoRecord.isChecked = it
        }
        binding.checkboxAutoRecord.setOnCheckedChangeListener { _, checked ->
            SdrReceiver.setSstvAutoRecord(requireContext(), checked)
        }
        viewModel.recordingSince.observe(viewLifecycleOwner) { since ->
            binding.root.removeCallbacks(recordingTicker)
            if (since != null) recordingTicker.run() else renderHint()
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

    private fun setUpDecoding() {
        binding.buttonDecode.setOnClickListener { showRecordings() }
        viewModel.decoding.observe(viewLifecycleOwner) { decoding ->
            binding.buttonDecode.isEnabled = !decoding
            binding.buttonDecode.setText(
                if (decoding) R.string.sstv_decoding else R.string.sstv_decode_recording
            )
        }
        viewModel.decodeResult.observe(viewLifecycleOwner) { result ->
            if (result == null) return@observe
            val message = when {
                result.pictures > 0 -> getString(R.string.sstv_decode_found, result.pictures)
                result.pictures == 0 -> getString(R.string.sstv_decode_nothing)
                else -> getString(R.string.sstv_decode_unreadable)
            }
            Toast.makeText(requireContext(), message, Toast.LENGTH_LONG).show()
            SdrReceiver.clearSstvDecodeResult()
            // Show what was found instead of an older picture being looked at.
            if (result.pictures > 0) viewModel.show(null)
        }
    }

    /** The recordings of earlier passes, newest first, and a way to open any other file. */
    private fun showRecordings() {
        val recordings = SdrReceiver.sstvRecordings(requireContext())
        val items = recordings.map { it.name } + getString(R.string.sstv_decode_other_file)
        AlertDialog.Builder(requireContext())
            .setTitle(R.string.sstv_decode_title)
            .setItems(items.toTypedArray()) { _, which ->
                if (which < recordings.size) {
                    SdrReceiver.decodeSstvRecording(requireContext(), recordings[which].uri)
                } else {
                    pickRecording.launch(arrayOf("audio/*"))
                }
            }
            .show()
    }

    /** The bottom line: how long the recording has been running, or the reception tips. */
    private fun renderHint() {
        val binding = _binding ?: return
        val since = viewModel.recordingSince.value
        binding.textHint.text = if (since != null) {
            val seconds = (SystemClock.elapsedRealtime() - since) / 1000
            getString(R.string.sstv_recording, DateUtils.formatElapsedTime(seconds))
        } else {
            getString(R.string.sstv_hint)
        }
    }

    private fun renderSignal() {
        val signal = viewModel.signal.value ?: return
        if (viewModel.status.value?.running != true) {
            binding.textState.setText(R.string.sstv_state_idle)
            binding.textSignal.text = ""
            binding.progressSignal.progress = 0
            return
        }
        binding.textState.text = when {
            signal.lines > 0 ->
                getString(R.string.sstv_state_receiving, signal.lines, SdrReceiver.SSTV_HEIGHT)
            signal.present -> getString(R.string.sstv_state_signal)
            else -> getString(R.string.sstv_state_waiting)
        }
        binding.textSignal.text = if (signal.present) {
            getString(R.string.sstv_signal_present, signal.levelDb, signal.offsetHz / 1000.0)
        } else {
            getString(R.string.sstv_signal_absent, signal.levelDb)
        }
        // The meter spans the levels that occur in practice.
        val fraction = (signal.levelDb - METER_FLOOR_DB) / (METER_TOP_DB - METER_FLOOR_DB)
        binding.progressSignal.progress = (fraction.coerceIn(0f, 1f) * 100).roundToInt()
    }

    /** The frequencies the space station uses, with manual entry as the last choice. */
    private fun showFrequencyChoices() {
        val presets = SdrReceiver.SSTV_FREQUENCIES_HZ
        val labels = listOf(R.string.sstv_frequency_uhf, R.string.sstv_frequency_vhf)
        val items = presets.mapIndexed { index, hz -> getString(labels[index], formatMhz(hz)) } +
            getString(R.string.aprs_frequency_custom)
        val current = presets.indexOf(viewModel.frequencyHz.value)
            .let { if (it < 0) presets.size else it }
        AlertDialog.Builder(requireContext())
            .setTitle(R.string.sstv_frequency_title)
            .setSingleChoiceItems(items.toTypedArray(), current) { dialog, which ->
                dialog.dismiss()
                if (which < presets.size) {
                    SdrReceiver.setSstvFrequency(requireContext(), presets[which])
                } else {
                    showFrequencyInput()
                }
            }
            .show()
    }

    private fun showFrequencyInput() {
        val context = requireContext()
        val input = EditText(context).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            setHint(R.string.sstv_frequency_hint)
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
                    SdrReceiver.setSstvFrequency(context, hz)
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

    private class PictureAdapter(private val onClick: (SdrReceiver.SstvPicture) -> Unit) :
        ListAdapter<SdrReceiver.SstvPicture, PictureViewHolder>(
            object : DiffUtil.ItemCallback<SdrReceiver.SstvPicture>() {
                override fun areItemsTheSame(
                    oldItem: SdrReceiver.SstvPicture, newItem: SdrReceiver.SstvPicture
                ): Boolean = oldItem.timeMs == newItem.timeMs

                override fun areContentsTheSame(
                    oldItem: SdrReceiver.SstvPicture, newItem: SdrReceiver.SstvPicture
                ): Boolean = oldItem == newItem
            }
        ) {

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PictureViewHolder {
            val binding =
                ItemSstvPictureBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            return PictureViewHolder(binding, onClick)
        }

        override fun onBindViewHolder(holder: PictureViewHolder, position: Int) {
            holder.bind(getItem(position))
        }
    }

    private class PictureViewHolder(
        private val binding: ItemSstvPictureBinding,
        private val onClick: (SdrReceiver.SstvPicture) -> Unit,
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(picture: SdrReceiver.SstvPicture) {
            val context = binding.root.context
            binding.imageThumbnail.setImageBitmap(picture.bitmap)
            val time = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(picture.timeMs))
            val name = picture.name ?: context.getString(R.string.sstv_picture_unsaved)
            binding.textCaption.text = context.getString(R.string.sstv_picture_caption, time, name)
            binding.root.setOnClickListener { onClick(picture) }
        }
    }

    private companion object {
        const val METER_FLOOR_DB = -60f
        const val METER_TOP_DB = -5f
    }
}
