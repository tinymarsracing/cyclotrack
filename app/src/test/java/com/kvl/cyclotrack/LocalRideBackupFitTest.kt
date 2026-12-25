package com.kvl.cyclotrack

import android.content.ContentResolver
import android.content.Context
import com.garmin.fit.DateTime
import com.garmin.fit.Decode
import com.garmin.fit.LapMesg
import com.garmin.fit.SessionMesg
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import java.util.Date

class LocalRideBackupFitTest {
    @get:Rule val temporaryFolder = TemporaryFolder()
    private val start = 1_750_000_000_000L

    private fun exportData(paused: Boolean): TripDetailsViewModel.ExportData {
        val states = mutableListOf(TimeState(1, TimeStateEnum.START, start))
        if (paused) {
            states.add(TimeState(1, TimeStateEnum.PAUSE, start + 60_000))
            states.add(TimeState(1, TimeStateEnum.RESUME, start + 120_000))
        }
        states.add(TimeState(1, TimeStateEnum.STOP, start + 180_000))
        return TripDetailsViewModel.ExportData(
            summary = Trip(name = "Backup test", bikeId = 1, id = 1, timestamp = start, inProgress = false),
            timeStates = states.toTypedArray(),
            splits = arrayOf(Split(tripId = 1, duration = 180.0, timestamp = start + 180_000)),
            measurements = emptyArray(),
            heartRateMeasurements = emptyArray(),
            speedMeasurements = emptyArray(),
            cadenceMeasurements = emptyArray(),
        )
    }

    @Test
    fun completedRideWithoutSensorsProducesAnIntactFitFile() {
        val context = mock(Context::class.java)
        `when`(context.contentResolver).thenReturn(mock(ContentResolver::class.java))
        val messages = makeFitMessages(cyclotrackFitAppId, exportData(paused = false))
        val file = temporaryFolder.newFile("backup.fit")

        writeFitFile(context, DateTime(Date(start)), file, messages)

        assertTrue(file.length() > 0)
        file.inputStream().use { assertTrue(Decode().checkFileIntegrity(it)) }
        assertEquals(1, messages.filterIsInstance<LapMesg>().size)
        assertEquals(1, messages.filterIsInstance<SessionMesg>().size)
    }

    @Test
    fun pausedRideKeepsActiveTimeSeparateFromElapsedTime() {
        val messages = makeFitMessages(cyclotrackFitAppId, exportData(paused = true))
        val session = messages.filterIsInstance<SessionMesg>().single()

        assertEquals(180f, session.totalElapsedTime, 0.01f)
        assertEquals(120f, session.totalTimerTime, 0.01f)
    }
}
