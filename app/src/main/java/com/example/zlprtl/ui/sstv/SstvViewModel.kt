package com.example.zlprtl.ui.sstv

import android.graphics.Bitmap
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModel
import com.example.zlprtl.sdr.SdrReceiver

class SstvViewModel : ViewModel() {

    val status: LiveData<SdrReceiver.Status> = SdrReceiver.status
    val frequencyHz: LiveData<Int> = SdrReceiver.sstvFrequencyHz
    val autoRecord: LiveData<Boolean> = SdrReceiver.sstvAutoRecord
    val signal: LiveData<SdrReceiver.SstvSignal> = SdrReceiver.sstvSignal
    val live: LiveData<Bitmap?> = SdrReceiver.sstvLive
    val pictures: LiveData<List<SdrReceiver.SstvPicture>> = SdrReceiver.sstvPictures
    val recordingSince: LiveData<Long?> = SdrReceiver.recordingSince
    val recordingResult: LiveData<SdrReceiver.RecordingResult?> = SdrReceiver.recordingResult
    val decoding: LiveData<Boolean> = SdrReceiver.sstvDecoding
    val decodeResult: LiveData<SdrReceiver.SstvDecodeResult?> = SdrReceiver.sstvDecodeResult
    val gain: LiveData<SdrReceiver.GainSetting> = SdrReceiver.gain
    val gainSteps: LiveData<List<Int>> = SdrReceiver.gainSteps

    private val _shown = MutableLiveData<SdrReceiver.SstvPicture?>(null)

    /**
     * The received picture the user tapped to look at; null to show the picture that is
     * arriving, or the newest one.
     */
    val shown: LiveData<SdrReceiver.SstvPicture?> = _shown

    fun show(picture: SdrReceiver.SstvPicture?) {
        _shown.value = picture
    }
}
