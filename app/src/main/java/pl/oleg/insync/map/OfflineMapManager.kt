package pl.oleg.insync.map

import android.content.Context
import android.os.Handler
import android.os.Looper
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.geometry.LatLngBounds
import org.maplibre.android.offline.OfflineManager
import org.maplibre.android.offline.OfflineRegion
import org.maplibre.android.offline.OfflineRegionError
import org.maplibre.android.offline.OfflineRegionStatus
import org.maplibre.android.offline.OfflineTilePyramidRegionDefinition
import kotlin.math.cos

/**
 * Downloads the OpenFreeMap vector tiles for a region into MapLibre's offline database.
 *
 * The new region is created and downloaded FIRST; previously downloaded regions are
 * deleted only after the new one completes. A failed download deletes its own partial
 * region and leaves the previous pack intact, so the map keeps working offline.
 */
class OfflineMapManager(private val context: Context) {
    private val main = Handler(Looper.getMainLooper())
    private val manager: OfflineManager get() = OfflineManager.getInstance(context.applicationContext)

    fun download(
        meta: RegionMeta,
        onProgress: (Float?) -> Unit,
        onDone: () -> Unit,
        onError: (String) -> Unit,
    ) {
        val tag = "insync-offline-${System.currentTimeMillis()}"
        val run = Runnable {
            createRegion(meta, tag, onProgress, onDone, onError)
        }
        if (Looper.myLooper() == Looper.getMainLooper()) run.run() else main.post(run)
    }

    private fun deleteQuietly(region: OfflineRegion) {
        try {
            region.delete(object : OfflineRegion.OfflineRegionDeleteCallback {
                override fun onDelete() {}
                override fun onError(error: String) {}
            })
        } catch (_: Throwable) {
        }
    }

    /** Deletes every region except the one tagged [keepMetadata] (fire-and-forget). */
    private fun deleteOthers(keepMetadata: ByteArray) {
        try {
            manager.listOfflineRegions(object : OfflineManager.ListOfflineRegionsCallback {
                override fun onList(regions: Array<OfflineRegion>?) {
                    regions?.forEach { region ->
                        val md = try {
                            region.metadata
                        } catch (_: Throwable) {
                            null
                        }
                        if (md == null || !md.contentEquals(keepMetadata)) {
                            deleteQuietly(region)
                        }
                    }
                }

                override fun onError(error: String) {}
            })
        } catch (_: Throwable) {
        }
    }

    private fun createRegion(
        meta: RegionMeta,
        tag: String,
        onProgress: (Float?) -> Unit,
        onDone: () -> Unit,
        onError: (String) -> Unit,
    ) {
        val dLat = meta.radiusM / 111320.0
        val dLon = meta.radiusM / (111320.0 * cos(Math.toRadians(meta.centerLat)))
        val bounds = LatLngBounds.Builder()
            .include(LatLng(meta.centerLat + dLat, meta.centerLon + dLon))
            .include(LatLng(meta.centerLat - dLat, meta.centerLon - dLon))
            .build()
        val density = context.resources.displayMetrics.density
        val definition = OfflineTilePyramidRegionDefinition(
            RegionBuilder.STYLE_URL,
            bounds,
            5.0,
            13.0,
            density,
        )
        val metadata = tag.toByteArray(Charsets.UTF_8)
        manager.createOfflineRegion(definition, metadata, object : OfflineManager.CreateOfflineRegionCallback {
            override fun onCreate(region: OfflineRegion) {
                var finished = false
                var lastProgressAt = System.currentTimeMillis()
                var errorCount = 0
                var lastError = ""

                fun fail(message: String) {
                    if (finished) return
                    finished = true
                    try { region.setDownloadState(OfflineRegion.STATE_INACTIVE) } catch (_: Throwable) {}
                    deleteQuietly(region)
                    onError(message)
                }

                val watchdog = object : Runnable {
                    override fun run() {
                        if (finished) return
                        if (System.currentTimeMillis() - lastProgressAt > 90000) {
                            fail(if (lastError.isNotBlank()) lastError else "Przekroczono czas pobierania kafli")
                            return
                        }
                        main.postDelayed(this, 5000)
                    }
                }

                fun handleStatus(status: OfflineRegionStatus) {
                    if (finished) return
                    lastProgressAt = System.currentTimeMillis()
                    val required = status.requiredResourceCount
                    val completed = status.completedResourceCount
                    val precise = status.isRequiredResourceCountPrecise
                    // MapLibre's isComplete is true for required==0 too, so require a real count.
                    val complete = required > 0 && completed >= required &&
                        (precise || status.downloadState == OfflineRegion.STATE_INACTIVE)
                    if (complete) {
                        finished = true
                        try { region.setDownloadState(OfflineRegion.STATE_INACTIVE) } catch (_: Throwable) {}
                        deleteOthers(metadata)
                        onProgress(1f)
                        onDone()
                        return
                    }
                    val progress = if (required > 0 && precise) {
                        (completed.toFloat() / required.toFloat()).coerceIn(0f, 1f)
                    } else {
                        null
                    }
                    onProgress(progress)
                }

                region.setObserver(object : OfflineRegion.OfflineRegionObserver {
                    override fun onStatusChanged(status: OfflineRegionStatus) {
                        handleStatus(status)
                    }

                    override fun onError(error: OfflineRegionError) {
                        errorCount++
                        lastError = "błąd kafli: ${error.reason} ${error.message}".trim()
                        if (errorCount > 200 && !finished) {
                            fail(lastError)
                        }
                    }

                    override fun mapboxTileCountLimitExceeded(limit: Long) {
                        fail("przekroczono limit kafli offline ($limit)")
                    }
                })
                region.setDownloadState(OfflineRegion.STATE_ACTIVE)
                region.getStatus(object : OfflineRegion.OfflineRegionStatusCallback {
                    override fun onStatus(status: OfflineRegionStatus?) {
                        if (status != null) handleStatus(status)
                    }

                    override fun onError(error: String?) {
                        lastError = error ?: ""
                    }
                })
                main.postDelayed(watchdog, 5000)
            }

            override fun onError(error: String) {
                onError(error)
            }
        })
    }
}
