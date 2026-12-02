package com.thedirepack.constructioncalc

import android.app.Application
import com.thedirepack.constructioncalc.core.data.AppServices
import com.thedirepack.constructioncalc.core.data.PlanExports
import com.thedirepack.constructioncalc.core.data.PlanSymbols
import com.thedirepack.constructioncalc.feature.drawings.trimDrawingsMemory
import com.thedirepack.constructioncalc.shell.ToolRegistry

class ConstructionCalcApp : Application() {
    /** Shared repositories for the whole process. */
    val services: AppServices by lazy {
        val toolBackups = ToolRegistry.all.mapNotNull { tool -> tool.backup(this)?.let { tool.id to it } }.toMap()
        AppServices.create(this, toolBackups)
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        @Suppress("DEPRECATION")
        val aggressive = level >= TRIM_MEMORY_BACKGROUND || level == TRIM_MEMORY_RUNNING_CRITICAL
        @Suppress("DEPRECATION")
        val trimUi = aggressive || level >= TRIM_MEMORY_UI_HIDDEN || level == TRIM_MEMORY_RUNNING_LOW
        if (trimUi) {
            PlanSymbols.clearSvgCache()
            PlanExports.clearDashCache()
            trimDrawingsMemory(aggressive = aggressive)
        }
    }

    override fun onLowMemory() {
        super.onLowMemory()
        PlanSymbols.clearSvgCache()
        PlanExports.clearDashCache()
        trimDrawingsMemory(aggressive = true)
    }
}
