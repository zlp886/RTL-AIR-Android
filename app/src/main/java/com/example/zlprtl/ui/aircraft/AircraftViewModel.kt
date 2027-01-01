package com.example.zlprtl.ui.aircraft

import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModel
import com.example.zlprtl.sdr.GeoPoint
import com.example.zlprtl.sdr.ReceiveMode
import com.example.zlprtl.sdr.SdrReceiver
import com.example.zlprtl.sdr.Target

class AircraftViewModel : ViewModel() {

    val status: LiveData<SdrReceiver.Status> = SdrReceiver.status
    val stats: LiveData<SdrReceiver.Stats> = SdrReceiver.stats
    val mode: LiveData<ReceiveMode> = SdrReceiver.mode
    val aprsFrequencyHz: LiveData<Int> = SdrReceiver.aprsFrequencyHz
    val aprsBaud: LiveData<Int> = SdrReceiver.aprsBaud
    val onlineEnabled: LiveData<Boolean> = SdrReceiver.onlineEnabled
    val targets: LiveData<List<Target>> = SdrReceiver.targets
    val gain: LiveData<SdrReceiver.GainSetting> = SdrReceiver.gain
    val gainSteps: LiveData<List<Int>> = SdrReceiver.gainSteps
    val trails: LiveData<Map<String, List<GeoPoint>>> = SdrReceiver.trails
    val receiverLocation: LiveData<GeoPoint?> = SdrReceiver.receiverLocation

    private val _selectedId = MutableLiveData<String?>(null)

    /** [Target.id] of the aircraft, vessel or station highlighted in the list and on the map. */
    val selectedId: LiveData<String?> = _selectedId

    fun select(id: String?) {
        _selectedId.value = id
    }
}
