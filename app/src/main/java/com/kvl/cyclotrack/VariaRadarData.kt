package com.kvl.cyclotrack

enum class VariaThreatLevel {
    APPROACHING, FAST_APPROACHING
}

data class VariaRadarTarget(
    val vehicleId: Int,
    val range: Int,
    val speed: Int,
    val threatLevel: VariaThreatLevel,
)

data class VariaRadarData(
    val targets: List<VariaRadarTarget>,
    val timestamp: Long,
) {
    val hasThreats: Boolean get() = targets.isNotEmpty()
    val highestThreat: VariaThreatLevel?
        get() = targets.maxByOrNull { it.threatLevel.ordinal }?.threatLevel
}

private const val FAST_SPEED_THRESHOLD = 25

fun parseVariaRadarData(data: ByteArray, timestamp: Long): VariaRadarData {
    val targets = mutableListOf<VariaRadarTarget>()

    // RTL515 notification format:
    // 1-byte packet: no vehicles (just a sequence counter)
    // 4+ byte packet: byte 0 = counter, then groups of 3 bytes per vehicle:
    //   [vehicleId][range][speed]
    //   range: 0 = just passed, higher = farther away. The UI maps the 6-bit
    //          range bucket 63 to the RTL515's far end of detection.
    //   speed: relative approach speed in km/h
    if (data.size < 4) return VariaRadarData(targets, timestamp)

    var i = 1
    while (i + 2 < data.size) {
        val vehicleId = data[i].toInt() and 0xFF
        val range = data[i + 1].toInt() and 0xFF
        val speed = data[i + 2].toInt() and 0xFF
        targets.add(
            VariaRadarTarget(
                vehicleId = vehicleId,
                range = range,
                speed = speed,
                threatLevel = if (speed >= FAST_SPEED_THRESHOLD) VariaThreatLevel.FAST_APPROACHING
                              else VariaThreatLevel.APPROACHING,
            )
        )
        i += 3
    }
    return VariaRadarData(targets, timestamp)
}
