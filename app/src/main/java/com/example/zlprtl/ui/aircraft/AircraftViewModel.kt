package com.example.zlprtl.ui.aircraft

import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModel
import com.example.zlprtl.sdr.AdsbReceiver
import com.example.zlprtl.sdr.Aircraft
import com.example.zlprtl.sdr.GeoPoint

class AircraftViewModel : ViewModel() {

    val status: LiveData<AdsbReceiver.Status> = AdsbReceiver.status
    val stats: LiveData<AdsbReceiver.Stats> = AdsbReceiver.stats
    val aircraft: LiveData<List<Aircraft>> = AdsbReceiver.aircraft
    val gain: LiveData<AdsbReceiver.GainSetting> = AdsbReceiver.gain
    val gainSteps: LiveData<List<Int>> = AdsbReceiver.gainSteps
    val trails: LiveData<Map<String, List<GeoPoint>>> = AdsbReceiver.trails
    val receiverLocation: LiveData<GeoPoint?> = AdsbReceiver.receiverLocation

    private val _selectedIcao = MutableLiveData<String?>(null)

    /** ICAO address of the aircraft highlighted in the list and on the map. */
    val selectedIcao: LiveData<String?> = _selectedIcao

    fun select(icao: String?) {
        _selectedIcao.value = icao
    }
}
