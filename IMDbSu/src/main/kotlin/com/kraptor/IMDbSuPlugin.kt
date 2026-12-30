package com.kraptor

import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class IMDbSuPlugin : Plugin() {
    override fun load() {
        registerMainAPI(IMDbSu())
        registerExtractorAPI(VaPlayer())
        registerExtractorAPI(VidPapi())
    }
}
