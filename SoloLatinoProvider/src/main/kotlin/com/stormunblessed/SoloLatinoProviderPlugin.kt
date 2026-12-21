package com.stormunblessed

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.SupervisorJob

@CloudstreamPlugin
class SoloLatinoProviderPlugin : Plugin() {
    private val lifecycleLock = Any()
    private var provider: SoloLatinoProvider? = null

    @Volatile
    private var pluginJob: CompletableJob? = null

    override fun load(context: Context) {
        cleanupRuntimeState()
        val appContext = context.applicationContext ?: context
        SoloLatinoSectionStore.init(appContext)
        val newProvider = SoloLatinoProvider()
        val job = SupervisorJob()
        registerMainAPI(newProvider)
        synchronized(lifecycleLock) {
            provider = newProvider
            pluginJob = job
            openSettings = { ctx ->
                if (job.isActive) {
                    SoloLatinoSettingsDialog.show(
                        context = ctx,
                        parentJob = job,
                        fetchMetadata = { newProvider.fetchMetadataFromServer() },
                    )
                }
            }
        }
    }

    override fun beforeUnload() {
        cleanupRuntimeState()
        super.beforeUnload()
    }

    private fun cleanupRuntimeState() {
        val jobToCancel: CompletableJob?
        synchronized(lifecycleLock) {
            openSettings = null
            jobToCancel = pluginJob
            pluginJob = null
            provider = null
        }
        jobToCancel?.cancel()
        SoloLatinoSettingsDialog.releaseAll()
        SoloLatinoSectionStore.release()
    }
}