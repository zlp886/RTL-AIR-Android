package com.example.zlprtl.ui.airband

import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModel
import com.example.zlprtl.sdr.SdrReceiver

class AirbandViewModel : ViewModel() {

    val status: LiveData<SdrReceiver.Status> = SdrReceiver.status
    val frequencyHz: LiveData<Int> = SdrReceiver.airbandFrequencyHz
    val squelch: LiveData<Boolean> = SdrReceiver.squelch
    val signal: LiveData<SdrReceiver.AirbandSignal> = SdrReceiver.airbandSignal
    val recordingSince: LiveData<Long?> = SdrReceiver.recordingSince
    val recordingResult: LiveData<SdrReceiver.RecordingResult?> = SdrReceiver.recordingResult
    val gain: LiveData<SdrReceiver.GainSetting> = SdrReceiver.gain
    val gainSteps: LiveData<List<Int>> = SdrReceiver.gainSteps

    private val _pickedChannel = MutableLiveData<Int?>(null)

    /**
     * Number of the channel last tapped in the list. Several channels share a frequency, so
     * the frequency alone does not say which of them the user meant.
     */
    val pickedChannel: LiveData<Int?> = _pickedChannel

    fun pick(number: Int?) {
        _pickedChannel.value = number
    }
}
