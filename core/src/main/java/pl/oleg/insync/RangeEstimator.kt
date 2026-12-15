package pl.oleg.insync

/**
 * Adaptive range estimate: measures real energy use per kilometre from the
 * current ride (controller power integrated over time, distance from speed)
 * and divides the remaining BMS energy by it.
 *
 * It differs from the bike controller's figure in that it:
 *  - accounts for HOW you actually ride (wind, climbs, assist level),
 *  - uses remaining BMS capacity, which already reflects cell wear
 *    (learned capacity, not design capacity).
 *
 * Consumption is an exponential average of 100 m windows, so it reacts to
 * changing conditions within a few hundred metres without jumping on single
 * frames. The estimate appears only after travelling [minDistanceKm].
 */
class RangeEstimator(
    private val alpha: Double = 0.15,
    private val minDistanceKm: Double = 0.3,
) {
    var distanceKm = 0.0
        private set
    var energyWh = 0.0
        private set
    var whPerKm: Double? = null
        private set

    private var lastTs = -1L
    private var winKm = 0.0
    private var winWh = 0.0

    // Consumption learned separately for assist levels 1..5 (index 0 = no data).
    private val levelDistKm = DoubleArray(6)
    private val levelWinKm = DoubleArray(6)
    private val levelWinWh = DoubleArray(6)
    private val levelWhPerKm = arrayOfNulls<Double>(6)

    /**
     * Learned consumption [Wh/km] for assist levels 1..5 after riding them for
     * at least [minDistanceKm]. Levels without enough data are omitted.
     */
    val whPerKmByLevel: Map<Int, Double>
        get() = (1..5).mapNotNull { lvl ->
            val c = levelWhPerKm[lvl]
            if (c != null && levelDistKm[lvl] >= minDistanceKm && c in 1.0..40.0) lvl to c else null
        }.toMap()

    /** Feed a sample: speed [km/h], battery power [W], time [ms], assist level 0..5. */
    fun feed(speedKmh: Double, powerW: Double, tsMs: Long, assistLevel: Int = 0) {
        if (lastTs < 0) { lastTs = tsMs; return }
        val dtH = (tsMs - lastTs) / 3_600_000.0
        lastTs = tsMs
        // gap > 30 s (e.g. lost connection) — do not extrapolate
        if (dtH <= 0.0 || dtH > 30.0 / 3600.0) return
        // standing still says nothing about consumption per km
        if (speedKmh < 1.0) return
        val dKm = speedKmh * dtH
        val dWh = powerW.coerceAtLeast(0.0) * dtH
        distanceKm += dKm; energyWh += dWh
        winKm += dKm; winWh += dWh
        if (winKm >= 0.1) {
            val sample = winWh / winKm
            whPerKm = whPerKm?.let { it + alpha * (sample - it) } ?: sample
            winKm = 0.0; winWh = 0.0
        }
        val lvl = assistLevel.coerceIn(0, 5)
        if (lvl in 1..5) {
            levelDistKm[lvl] += dKm
            levelWinKm[lvl] += dKm
            levelWinWh[lvl] += dWh
            if (levelWinKm[lvl] >= 0.1) {
                val sample = levelWinWh[lvl] / levelWinKm[lvl]
                levelWhPerKm[lvl] = levelWhPerKm[lvl]?.let { it + alpha * (sample - it) } ?: sample
                levelWinKm[lvl] = 0.0; levelWinWh[lvl] = 0.0
            }
        }
    }

    /** Estimated range [km] for the remaining energy, or null when there is too little data. */
    fun estimateKm(remainWh: Double): Double? {
        val c = whPerKm ?: return null
        if (distanceKm < minDistanceKm || c < 1.0 || remainWh <= 0.0) return null
        return remainWh / c
    }

    fun reset() {
        distanceKm = 0.0; energyWh = 0.0; whPerKm = null
        lastTs = -1L; winKm = 0.0; winWh = 0.0
        levelDistKm.fill(0.0); levelWinKm.fill(0.0); levelWinWh.fill(0.0)
        levelWhPerKm.fill(null)
    }
}
