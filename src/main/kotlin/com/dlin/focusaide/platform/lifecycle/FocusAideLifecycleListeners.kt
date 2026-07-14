package com.dlin.focusaide.platform.lifecycle

import com.dlin.focusaide.platform.SurfaceCoordinator
import com.dlin.focusaide.platform.ReadingApplicationService
import com.dlin.focusaide.application.ReadingIntent
import com.dlin.focusaide.platform.settings.FocusAideSettings
import com.intellij.ide.AppLifecycleListener
import com.intellij.openapi.application.ApplicationActivationListener
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.wm.IdeFrame

class FocusAideActivationListener : ApplicationActivationListener {
    override fun applicationActivated(ideFrame: IdeFrame) {
        val application = ApplicationManager.getApplication()
        val coordinator = application.getServiceIfCreated(SurfaceCoordinator::class.java)
        if (coordinator != null) {
            coordinator.refreshLibraryAsync()
        } else {
            application.getServiceIfCreated(ReadingApplicationService::class.java)
                ?.let { readingApplication ->
                    application.executeOnPooledThread {
                        readingApplication.handle(ReadingIntent.RefreshLibrary)
                    }
                }
        }
    }

    override fun applicationDeactivated(ideFrame: IdeFrame) {
        val application = ApplicationManager.getApplication()
        val settings = application.getServiceIfCreated(FocusAideSettings::class.java) ?: return
        if (!settings.autoHideOnDeactivation) return
        application.getServiceIfCreated(SurfaceCoordinator::class.java)?.hideAll(applicationDeactivated = true)
    }
}

class FocusAideLifecycleListener : AppLifecycleListener {
    override fun appClosing() {
        val application = ApplicationManager.getApplication()
        application.getServiceIfCreated(SurfaceCoordinator::class.java)?.hideAll()
        application.getServiceIfCreated(ReadingApplicationService::class.java)
            ?.handle(ReadingIntent.FlushProgress)
    }
}
