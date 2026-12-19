package com.stormunblessed

import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import android.content.Context

@CloudstreamPlugin
class SoloLatinoProviderPlugin: Plugin() {
    override fun load(context: Context) {
        SoloLatinoSectionStore.init(context)
        registerMainAPI(SoloLatinoProvider())
        openSettings = { ctx ->
            SoloLatinoSettingsDialog.show(ctx)
        }
    }
}