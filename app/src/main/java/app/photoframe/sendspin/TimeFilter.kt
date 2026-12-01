package app.photoframe.sendspin

import kotlin.math.roundToLong
import kotlin.math.sqrt

/**
 * Sendspin's clock filter: a Kalman filter tracking offset and drift between the server clock and
 * ours. Port of the reference implementation (Sendspin time-filter / aiosendspin, Apache-2.0).
 * All times are microseconds. Thread-safe: the audio thread reads while the network updates.
 */
class TimeFilter {
    private var lastUpdate = 0L
    private var count = 0
    private var offset = 0.0
    private var drift = 0.0
    private var offsetCov = Double.POSITIVE_INFINITY
    private var offsetDriftCov = 0.0
    private var driftCov = 0.0
    private var useDrift = false

    @Synchronized
    fun update(measurement: Long, maxError: Long, time: Long) {
        if (time <= lastUpdate || maxError <= 0) return
        val dt = (time - lastUpdate).toDouble()
        lastUpdate = time
        val std = maxError * 0.5
        val variance = std * std
        if (count == 0) {
            count = 1
            offset = measurement.toDouble()
            offsetCov = variance
            drift = 0.0
            return
        }
        if (count == 1) {
            count = 2
            drift = (measurement - offset) / dt
            offset = measurement.toDouble()
            driftCov = (offsetCov + variance) / (dt * dt)
            offsetCov = variance
            return
        }
        val predicted = offset + drift * dt
        var newDriftCov = driftCov + dt * DRIFT_STD * DRIFT_STD
        var newOffsetDriftCov = offsetDriftCov + driftCov * dt
        var newOffsetCov = offsetCov + 2 * offsetDriftCov * dt + driftCov * dt * dt
        val residual = measurement - predicted
        if (count < 100) {
            count++
        } else if (kotlin.math.abs(residual) > maxError * 3.0) {
            newDriftCov *= FORGET
            newOffsetDriftCov *= FORGET
            newOffsetCov *= FORGET
        }
        val inverse = 1.0 / (newOffsetCov + variance)
        val offsetGain = newOffsetCov * inverse
        val driftGain = newOffsetDriftCov * inverse
        offset = predicted + offsetGain * residual
        drift += driftGain * residual
        driftCov = newDriftCov - driftGain * newOffsetDriftCov
        offsetDriftCov = newOffsetDriftCov - driftGain * newOffsetCov
        offsetCov = newOffsetCov - offsetGain * newOffsetCov
        useDrift = drift * drift > 4.0 * driftCov
    }

    @Synchronized
    fun toClient(serverTime: Long): Long {
        val d = if (useDrift) drift else 0.0
        return ((serverTime - offset + d * lastUpdate) / (1.0 + d)).roundToLong()
    }

    val synchronized: Boolean @Synchronized get() = count >= 2
    /** Standard deviation of the offset estimate. */
    val error: Double @Synchronized get() = sqrt(offsetCov)

    private companion object {
        const val DRIFT_STD = 1e-11
        const val FORGET = 4.0
    }
}
