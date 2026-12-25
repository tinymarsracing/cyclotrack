package com.kvl.cyclotrack

import android.content.Context
import android.provider.DocumentsContract
import android.util.Log
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.garmin.fit.DateTime
import com.kvl.cyclotrack.data.CadenceSpeedMeasurementRepository
import com.kvl.cyclotrack.data.HeartRateMeasurementRepository
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import javax.inject.Inject

@HiltWorker
class LocalRideBackupWorker @AssistedInject constructor(
    @Assisted val appContext: Context,
    @Assisted params: WorkerParameters,
) : CoroutineWorker(appContext, params) {
    @Inject lateinit var tripsRepository: TripsRepository
    @Inject lateinit var measurementsRepository: MeasurementsRepository
    @Inject lateinit var timeStateRepository: TimeStateRepository
    @Inject lateinit var splitRepository: SplitRepository
    @Inject lateinit var onboardSensorsRepository: OnboardSensorsRepository
    @Inject lateinit var weatherRepository: WeatherRepository
    @Inject lateinit var heartRateMeasurementRepository: HeartRateMeasurementRepository
    @Inject lateinit var cadenceSpeedMeasurementRepository: CadenceSpeedMeasurementRepository

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val tree = LocalRideBackup.folder(appContext) ?: return@withContext Result.success()
        val resolver = appContext.contentResolver
        var exported = 0
        var failed = 0
        LocalRideBackup.setStatus(appContext, appContext.getString(R.string.local_backup_running))
        try {
            val folder = DocumentsContract.buildDocumentUriUsingTree(
                tree, DocumentsContract.getTreeDocumentId(tree),
            )
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(
                tree, DocumentsContract.getTreeDocumentId(tree),
            )
            val existing = mutableSetOf<String>()
            resolver.query(
                children,
                arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
                null, null, null,
            )?.use { cursor ->
                while (cursor.moveToNext()) existing.add(cursor.getString(0))
            } ?: throw IOException("Cannot read backup folder")

            for (trip in tripsRepository.getAll()) {
                ensureActive()
                // A folder change or disabling backup applies to queued work too.
                if (LocalRideBackup.folder(appContext) != tree) return@withContext Result.success()
                val tripId = trip.id ?: continue
                if (trip.inProgress) continue
                val date = SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US)
                    .apply { timeZone = TimeZone.getTimeZone("UTC") }
                    .format(Date(trip.timestamp))
                val fileName = "cyclonova_${date}Z_$tripId.fit"
                if (fileName in existing) continue

                val temporaryFile = File.createTempFile("ride_backup_", ".fit", appContext.cacheDir)
                var incompleteDocument: android.net.Uri? = null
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
                        cadenceMeasurements = cadenceSpeedMeasurementRepository.getCadenceMeasurements(tripId),
                    )
                    require(!exportData.splits.isNullOrEmpty() &&
                        !exportData.timeStates.isNullOrEmpty() &&
                        getStartTime(exportData.timeStates) != null &&
                        getEndTime(exportData.timeStates) != null
                    ) { "Ride $tripId has incomplete FIT data" }
                    writeFitFile(
                        appContext, DateTime(Date(trip.timestamp)), temporaryFile,
                        makeFitMessages(cyclotrackFitAppId, exportData),
                    )
                    // Publish the .fit name only after the complete file has been written.
                    val document = DocumentsContract.createDocument(
                        resolver, folder, "application/octet-stream", "$fileName.partial",
                    ) ?: throw IOException("Cannot create backup file")
                    incompleteDocument = document
                    val output = resolver.openOutputStream(document, "wt")
                        ?: throw IOException("Cannot write backup file")
                    output.use { stream -> temporaryFile.inputStream().use { it.copyTo(stream) } }
                    ensureActive()
                    DocumentsContract.renameDocument(resolver, document, fileName)
                        ?: throw IOException("Cannot finish backup file")
                    incompleteDocument = null
                    existing.add(fileName)
                    exported++
                } catch (e: CancellationException) {
                    throw e
                } catch (e: SecurityException) {
                    throw e
                } catch (e: Exception) {
                    failed++
                    Log.e("LocalRideBackup", "Could not export ride $tripId", e)
                } finally {
                    temporaryFile.delete()
                    incompleteDocument?.let {
                        runCatching { DocumentsContract.deleteDocument(resolver, it) }
                    }
                }
            }
            LocalRideBackup.setStatus(
                appContext,
                appContext.getString(R.string.local_backup_result, exported, failed),
            )
            if (failed == 0) Result.success() else Result.failure()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e("LocalRideBackup", "Backup folder is unavailable", e)
            LocalRideBackup.setStatus(
                appContext, appContext.getString(R.string.local_backup_folder_error),
            )
            Result.failure()
        }
    }
}
