package pl.oleg.insync

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

enum class StatusKind { Idle, Busy, Ok, Error }

class DeviceRow(val address: String, val name: String, val rssi: Int, val bike: Boolean)

/**
 * Observable screen state. All fields are `mutableStateOf`, so every change
 * (from service callbacks, dispatched to the main thread) redraws only the
 * cockpit fragments that read it.
 */
class UiState {
    var status by mutableStateOf("Disconnected")
    var statusKind by mutableStateOf(StatusKind.Idle)
    var connected by mutableStateOf(false)
    var sessionActive by mutableStateOf(false)   // bike chosen — keep the cockpit, don't return to the list
    var scanning by mutableStateOf(false)

    var hasLive by mutableStateOf(false)
    var speedKmh by mutableStateOf(0.0)
    var voltageV by mutableStateOf(0.0)
    var powerW by mutableStateOf(0.0)
    var cadence by mutableStateOf(0)

    var hasBattery by mutableStateOf(false)
    var batteryPct by mutableStateOf(0)
    var rangeValid by mutableStateOf(false)
    var rangeKm by mutableStateOf(0.0)
    var tripKm by mutableStateOf(0.0)
    var rangeAdaptive by mutableStateOf("")

    var hasBms by mutableStateOf(false)
    var remainWh by mutableStateOf(0.0)
    var whPerKm by mutableStateOf<Double?>(null)
    var whPerKmByLevel by mutableStateOf<Map<Int, Double>>(emptyMap())
    var soh by mutableStateOf(0)
    var cycles by mutableStateOf(0)
    var tempC by mutableStateOf(0)
    var fullAh by mutableStateOf(0.0)

    var pasIndex by mutableStateOf(1)     // 0=WALK, 1=off, 2..=assist levels
    var hasPas by mutableStateOf(false)
    var pasNum by mutableStateOf(5)
    var headlight by mutableStateOf(false)
    var sport by mutableStateOf(false)    // ECO mode (false) / SPORT (true)

    var devices by mutableStateOf<List<DeviceRow>?>(null)   // null = dialog hidden
    var showBatteryButton by mutableStateOf(true)
    var diagOpen by mutableStateOf(false)
    var replayReport by mutableStateOf<String?>(null)
    val log = mutableStateListOf<String>()
}
