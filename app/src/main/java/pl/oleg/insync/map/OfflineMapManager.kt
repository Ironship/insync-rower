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

/** Downloads the OpenFreeMap vector tiles for a region into MapLibre's offline database. */
class OfflineMapManager(private val context: Context) {
    private val main = Handler(Looper.getMainLooper())
    private val manager: OfflineManager get() = OfflineManager.getInstance(context.applicationContext)

    fun download(
        meta: RegionMeta,
        onProgress: (Float?) -> Unit,
        onDone: () -> Unit,
        onError: (String) -> Unit,
    ) {
        val run = Runnable {
            listAndDeleteAll {
                createRegion(meta, onProgress, onDone, onError)
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) run.run() else main.post(run)
    }

    private fun listAndDeleteAll(onEmpty: () -> Unit) {
        manager.listOfflineRegions(object : OfflineManager.ListOfflineRegionsCallback {
            override fun onList(regions: Array<OfflineRegion>?) {
                val list = regions ?: emptyArray()
                if (list.isEmpty()) {
                    onEmpty()
                } else {
                    deleteNext(list.toList(), onEmpty)
                }
            }

            override fun onError(error: String) {
                // If listing fails, try to create anyway; MapLibre may still accept the region.
                onEmpty()
            }
        })
    }

    private fun deleteNext(regions: List<OfflineRegion>, onEmpty: () -> Unit) {
        if (regions.isEmpty()) {
            onEmpty()
            return
        }
        val first = regions.first()
        val rest = regions.drop(1)
        first.delete(object : OfflineRegion.OfflineRegionDeleteCallback {
            override fun onDelete() {
                deleteNext(rest, onEmpty)
            }

            override fun onError(error: String) {
                deleteNext(rest, onEmpty)
            }
        })
    }

    private fun createRegion(
        meta: RegionMeta,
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
        val metadata = "insync-offline-v1".toByteArray(Charsets.UTF_8)
        manager.createOfflineRegion(definition, metadata, object : OfflineManager.CreateOfflineRegionCallback {
            override fun onCreate(region: OfflineRegion) {
                var finished = false
                var lastProgressAt = System.currentTimeMillis()
                var errorCount = 0
                var lastError = ""
                val watchdog = object : Runnable {
                    override fun run() {
                        if (finished) return
                        if (System.currentTimeMillis() - lastProgressAt > 90000) {
                            finished = true
                            region.setDownloadState(OfflineRegion.STATE_INACTIVE)
                            onError(if (lastError.isNotBlank()) lastError else "Przekroczono czas pobierania kafli")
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
                            finished = true
                            try { region.setDownloadState(OfflineRegion.STATE_INACTIVE) } catch (_: Throwable) {}
                            onError(lastError)
                        }
                    }

                    override fun mapboxTileCountLimitExceeded(limit: Long) {
                        if (!finished) {
                            finished = true
                            try { region.setDownloadState(OfflineRegion.STATE_INACTIVE) } catch (_: Throwable) {}
                            onError("przekroczono limit kafli offline ($limit)")
                        }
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
