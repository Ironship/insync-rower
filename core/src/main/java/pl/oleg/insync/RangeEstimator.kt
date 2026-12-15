package pl.oleg.insync

/**
 * Adaptacyjny szacunek zasięgu: mierzy realne zużycie energii na kilometr
 * z bieżącej jazdy (moc z kontrolera całkowana po czasie, dystans z
 * prędkości) i dzieli przez to pozostałą energię z BMS.
 *
 * Różni się od liczby z kontrolera roweru tym, że:
 *  - uwzględnia, JAK faktycznie jedziesz (wiatr, podjazdy, poziom wspomagania),
 *  - opiera się na pozostałej pojemności z BMS, która już uwzględnia
 *    zużycie ogniw (pojemność wyuczona, nie projektowa).
 *
 * Zużycie to średnia wykładnicza z okien co 100 m, więc reaguje na zmianę
 * warunków w ciągu kilkuset metrów, ale nie skacze od pojedynczych ramek.
 * Szacunek pojawia się dopiero po przejechaniu [minDistanceKm].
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

    // Zużycie wyuczone osobno dla poziomów wspomagania 1..5 (indeks 0 = brak danych).
    private val levelDistKm = DoubleArray(6)
    private val levelWinKm = DoubleArray(6)
    private val levelWinWh = DoubleArray(6)
    private val levelWhPerKm = arrayOfNulls<Double>(6)

    /**
     * Wyuczone zużycie [Wh/km] dla poziomów 1..5 po przejechaniu nimi co najmniej
     * [minDistanceKm]. Poziomy bez wystarczających danych są pomijane.
     */
    val whPerKmByLevel: Map<Int, Double>
        get() = (1..5).mapNotNull { lvl ->
            val c = levelWhPerKm[lvl]
            if (c != null && levelDistKm[lvl] >= minDistanceKm && c in 1.0..40.0) lvl to c else null
        }.toMap()

    /** Zasil próbką: prędkość [km/h], moc z baterii [W], czas [ms], poziom wspomagania 0..5. */
    fun feed(speedKmh: Double, powerW: Double, tsMs: Long, assistLevel: Int = 0) {
        if (lastTs < 0) { lastTs = tsMs; return }
        val dtH = (tsMs - lastTs) / 3_600_000.0
        lastTs = tsMs
        // przerwa > 30 s (np. utrata połączenia) — nie ekstrapoluj
        if (dtH <= 0.0 || dtH > 30.0 / 3600.0) return
        // postój nie mówi nic o zużyciu na km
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

    /** Szacowany zasięg [km] dla pozostałej energii, albo null, gdy za mało danych. */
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
