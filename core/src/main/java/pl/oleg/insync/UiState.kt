package pl.oleg.insync

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

enum class StatusKind { Idle, Busy, Ok, Error }

class DeviceRow(val address: String, val name: String, val rssi: Int, val bike: Boolean)

/**
 * Obserwowalny stan ekranu. Wszystkie pola są `mutableStateOf`, więc każda
 * zmiana (z callbacków usługi, przepisana na wątek główny) przerysowuje
 * tylko te fragmenty kokpitu, które z niej korzystają.
 */
class UiState {
    var status by mutableStateOf("Rozłączono")
    var statusKind by mutableStateOf(StatusKind.Idle)
    var connected by mutableStateOf(false)
    var sessionActive by mutableStateOf(false)   // wybrano rower — trzymaj kokpit, nie wracaj do listy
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

    var pasIndex by mutableStateOf(1)     // 0=WALK, 1=off, 2..=poziomy
    var hasPas by mutableStateOf(false)
    var pasNum by mutableStateOf(5)
    var headlight by mutableStateOf(false)
    var sport by mutableStateOf(false)    // tryb ECO (false) / SPORT (true)

    var devices by mutableStateOf<List<DeviceRow>?>(null)   // null = dialog schowany
    var showBatteryButton by mutableStateOf(true)
    var diagOpen by mutableStateOf(false)
    var replayReport by mutableStateOf<String?>(null)
    val log = mutableStateListOf<String>()
}
