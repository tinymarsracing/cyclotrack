package com.kvl.cyclotrack

import android.content.Context
import android.util.Log
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.garmin.fit.DateTime
import com.kvl.cyclotrack.data.CadenceSpeedMeasurementRepository
import com.kvl.cyclotrack.data.HeartRateMeasurementRepository
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import okhttp3.OkHttpClient
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.inject.Inject

private const val PREFS_NAME = "drive_backup"
private const val PREFS_KEY_BACKED_UP = "backed_up_trip_ids"
private const val DRIVE_FOLDER = "Cyclotrack"

@HiltWorker
class DriveBackupWorker @AssistedInject constructor(
    @Assisted val appContext: Context,
    @Assisted params: WorkerParameters,
) : CoroutineWorker(appContext, params) {
    val logTag: String = javaClass.simpleName

    @Inject
    lateinit var tripsRepository: TripsRepository

    @Inject
    lateinit var measurementsRepository: MeasurementsRepository

    @Inject
    lateinit var timeStateRepository: TimeStateRepository

    @Inject
    lateinit var splitRepository: SplitRepository

    @Inject
    lateinit var onboardSensorsRepository: OnboardSensorsRepository

    @Inject
    lateinit var weatherRepository: WeatherRepository

    @Inject
    lateinit var heartRateMeasurementRepository: HeartRateMeasurementRepository

    @Inject
    lateinit var cadenceSpeedMeasurementRepository: CadenceSpeedMeasurementRepository

    override suspend fun doWork(): Result {
        if (!hasDrivePermission(appContext)) {
            Log.w(logTag, "Drive permission not granted, skipping backup")
            return Result.failure()
        }

        val token = getDriveAuthToken(appContext) ?: run {
            Log.e(logTag, "Could not obtain Drive auth token")
            return Result.retry()
        }

        val client = OkHttpClient()
        val folderId = getOrCreateDriveFolder(client, token, DRIVE_FOLDER) ?: run {
            Log.e(logTag, "Could not get/create Drive folder")
            return Result.retry()
        }

        val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val backedUpIds = prefs.getStringSet(PREFS_KEY_BACKED_UP, emptySet())!!.toMutableSet()

        val trips = tripsRepository.getAll()
        for (trip in trips) {
            val tripId = trip.id ?: continue
            if (tripId.toString() in backedUpIds) continue
            if (trip.inProgress) continue

            try {
                val exportData = TripDetailsViewModel.ExportData(
                    summary = tripsRepository.get(tripId),
                    measurements = measurementsRepository.get(tripId),
                    timeStates = timeStateRepository.getTimeStates(tripId),
                    splits = splitRepository.getTripSplits(tripId),
                    onboardSensors = onboardSensorsRepository.get(tripId),
                    weather = weatherRepository.getTripWeather(tripId),
                    heartRateMeasurements = heartRateMeasurementRepository.get(tripId),
                    speedMeasurements = cadenceSpeedMeasurementRepository.getSpeedMeasurements(tripId),
                    cadenceMeasurements = cadenceSpeedMeasurementRepository.getCadenceMeasurements(tripId)
                )

                val splits = exportData.splits
                val timeStates = exportData.timeStates
                if (splits == null || splits.isEmpty() || timeStates == null || timeStates.isEmpty()) {
                    Log.d(logTag, "Skipping trip $tripId: insufficient data for FIT export")
                    backedUpIds.add(tripId.toString())
                    prefs.edit().putStringSet(PREFS_KEY_BACKED_UP, backedUpIds).apply()
                    continue
                }

                val startTime = DateTime(Date(exportData.summary!!.timestamp))
                val messages = makeFitMessages(cyclotrackFitAppId, exportData)
                val tempFile = java.io.File(appContext.cacheDir, "drive_backup_$tripId.fit")
                try {
                    writeFitFile(appContext, startTime, tempFile, messages)
                    val sdf = SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US)
                    val dateStr = sdf.format(Date(exportData.summary.timestamp))
                    val fileName = "cyclotrack_${dateStr}_$tripId.fit"
                    if (uploadFileToDrive(client, token, folderId, fileName, tempFile.readBytes())) {
                        backedUpIds.add(tripId.toString())
                        prefs.edit().putStringSet(PREFS_KEY_BACKED_UP, backedUpIds).apply()
                        Log.i(logTag, "Backed up trip $tripId as $fileName")
                    }
                } finally {
                    tempFile.delete()
                }
            } catch (e: Exception) {
                Log.e(logTag, "Failed to backup trip $tripId", e)
            }
        }

        return Result.success()
    }
}
