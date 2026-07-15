package com.dlin.focusaide.platform

import com.dlin.focusaide.application.NavigationDirection
import com.dlin.focusaide.application.ReadingApplicationState
import com.dlin.focusaide.application.ReadingIntent
import com.dlin.focusaide.application.ReadingOutcome
import com.dlin.focusaide.application.SurfaceCapabilities
import com.dlin.focusaide.application.WindowId
import com.dlin.focusaide.application.WindowPresentation
import com.dlin.focusaide.domain.ReadingLocator
import com.dlin.focusaide.domain.ReadingSurface
import com.dlin.focusaide.domain.SpineItemId
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.project.Project
import com.intellij.ui.jcef.JBCefApp
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

data class SurfaceContext(
    val project: Project,
    val editor: Editor?,
    val richRenderingAvailable: Boolean = JBCefApp.isSupported(),
) {
    val windowId: WindowId = WindowId("project:${project.locationHash}")
}

internal data class SurfaceEpoch(
    val globalGeneration: Long,
    val windowId: WindowId?,
    val windowGeneration: Long,
)

internal class SurfaceEpochTracker {
    private val globalGeneration = AtomicLong()
    private val windowGenerations = ConcurrentHashMap<WindowId, AtomicLong>()

    fun capture(windowId: WindowId? = null): SurfaceEpoch = SurfaceEpoch(
        globalGeneration = globalGeneration.get(),
        windowId = windowId,
        windowGeneration = windowId?.let(::windowGeneration)?.get() ?: 0,
    )

    fun invalidateAll() {
        globalGeneration.incrementAndGet()
    }

    fun invalidate(windowId: WindowId) {
        windowGeneration(windowId).incrementAndGet()
    }

    fun isCurrent(epoch: SurfaceEpoch): Boolean =
        isGlobalCurrent(epoch) &&
            (epoch.windowId == null || windowGeneration(epoch.windowId).get() == epoch.windowGeneration)

    fun isGlobalCurrent(epoch: SurfaceEpoch): Boolean =
        globalGeneration.get() == epoch.globalGeneration

    private fun windowGeneration(windowId: WindowId): AtomicLong =
        windowGenerations.computeIfAbsent(windowId) { AtomicLong() }
}

internal class SurfaceVisibilityBarrier(
    private val epochs: SurfaceEpochTracker = SurfaceEpochTracker(),
) {
    private var suppressed = false

    @Synchronized
    fun capture(windowId: WindowId? = null): SurfaceEpoch = epochs.capture(windowId)

    @Synchronized
    fun suppressAll() {
        suppressed = true
        epochs.invalidateAll()
    }

    @Synchronized
    fun invalidate(windowId: WindowId) {
        epochs.invalidate(windowId)
    }

    @Synchronized
    fun resumeExplicit(epoch: SurfaceEpoch): Boolean {
        if (!epochs.isCurrent(epoch)) return false
        suppressed = false
        return true
    }

    @Synchronized
    fun isCurrent(epoch: SurfaceEpoch): Boolean = !suppressed && epochs.isCurrent(epoch)

    @Synchronized
    fun isEpochCurrent(epoch: SurfaceEpoch): Boolean = epochs.isCurrent(epoch)

    @Synchronized
    fun isGlobalCurrent(epoch: SurfaceEpoch): Boolean = !suppressed && epochs.isGlobalCurrent(epoch)

    @Synchronized
    fun allowsPresentation(
        epoch: SurfaceEpoch,
        presentation: WindowPresentation,
        state: ReadingApplicationState?,
    ): Boolean =
        !suppressed &&
            epochs.isCurrent(epoch) &&
            epoch.windowId == presentation.windowId &&
            state?.presentations?.get(presentation.windowId) == presentation

    @Synchronized
    fun isSuppressed(): Boolean = suppressed
}

internal class SurfaceHideAllSequencer(
    private val invalidate: () -> Unit,
    private val clearVisuals: () -> Unit,
    private val enqueue: (() -> Unit) -> Unit,
    private val hideModel: (applicationDeactivated: Boolean) -> Unit,
) {
    fun request(applicationDeactivated: Boolean) {
        invalidate()
        clearVisuals()
        enqueue { hideModel(applicationDeactivated) }
    }
}

internal interface SurfacePresentationHost {
    fun present(context: SurfaceContext, presentation: WindowPresentation, epoch: SurfaceEpoch)
    fun synchronize(
        presentations: Collection<WindowPresentation>,
        excludedWindowId: WindowId? = null,
        epoch: SurfaceEpoch,
    )
    fun hide(windowId: WindowId)
    fun hideAll()
}

internal class SurfaceCoordinatorEngine(
    private val application: ReadingApplicationPort,
    private val host: SurfacePresentationHost,
) {
    fun show(
        context: SurfaceContext,
        requestedSurface: ReadingSurface? = null,
        epoch: SurfaceEpoch,
    ): ReadingOutcome = dispatch(
        context,
        ReadingIntent.Show(
            windowId = context.windowId,
            requestedSurface = requestedSurface,
            capabilities = SurfaceCapabilities(
                editorAvailable = context.editor != null,
                richRenderingAvailable = context.richRenderingAvailable,
            ),
        ),
        epoch,
    )

    fun showIfVisible(
        context: SurfaceContext,
        requestedSurface: ReadingSurface,
        epoch: SurfaceEpoch,
    ): ReadingOutcome {
        val state = application.state()
        if (context.windowId !in state.presentations) {
            return ReadingOutcome.StateChanged(state)
        }
        return show(context, requestedSurface, epoch)
    }

    fun navigate(
        context: SurfaceContext,
        direction: NavigationDirection,
        epoch: SurfaceEpoch,
    ): ReadingOutcome = dispatchAndSynchronize(
        context,
        ReadingIntent.Navigate(context.windowId, direction),
        epoch = epoch,
    )

    fun navigateChapter(
        context: SurfaceContext,
        direction: NavigationDirection,
        epoch: SurfaceEpoch,
    ): ReadingOutcome = dispatchAndSynchronize(
        context,
        ReadingIntent.NavigateChapter(context.windowId, direction),
        epoch = epoch,
    )

    fun jumpTo(
        context: SurfaceContext,
        spineItemId: SpineItemId,
        fragment: String? = null,
        normalizedCodePointOffset: Long? = null,
        epoch: SurfaceEpoch,
    ): ReadingOutcome = dispatchAndSynchronize(
        context,
        ReadingIntent.JumpTo(
            context.windowId,
            spineItemId,
            fragment = fragment,
            normalizedCodePointOffset = normalizedCodePointOffset,
        ),
        epoch = epoch,
    )

    fun toolWindowViewportChanged(
        context: SurfaceContext,
        locator: ReadingLocator,
        epoch: SurfaceEpoch,
    ): ReadingOutcome = dispatchAndSynchronize(
        context = context,
        intent = ReadingIntent.ToolWindowViewportChanged(context.windowId, locator),
        excludedWindowId = context.windowId,
        epoch = epoch,
    )

    fun documentationViewportChanged(
        context: SurfaceContext,
        locator: ReadingLocator,
        epoch: SurfaceEpoch,
    ): ReadingOutcome = dispatchAndSynchronize(
        context = context,
        intent = ReadingIntent.DocumentationViewportChanged(context.windowId, locator),
        excludedWindowId = context.windowId,
        epoch = epoch,
    )

    fun dismiss(context: SurfaceContext): ReadingOutcome {
        host.hide(context.windowId)
        return application.handle(ReadingIntent.Dismiss(context.windowId))
    }

    fun hideAll(applicationDeactivated: Boolean): ReadingOutcome {
        val intent = if (applicationDeactivated) {
            ReadingIntent.ApplicationDeactivated
        } else {
            ReadingIntent.HideAll
        }
        host.hideAll()
        return application.handle(intent)
    }

    private fun dispatch(
        context: SurfaceContext,
        intent: ReadingIntent,
        epoch: SurfaceEpoch,
    ): ReadingOutcome {
        val outcome = application.handle(intent)
        if (outcome is ReadingOutcome.Presented) {
            host.present(context, outcome.presentation, epoch)
        }
        return outcome
    }

    private fun dispatchAndSynchronize(
        context: SurfaceContext,
        intent: ReadingIntent,
        excludedWindowId: WindowId? = null,
        epoch: SurfaceEpoch,
    ): ReadingOutcome {
        val outcome = dispatch(context, intent, epoch)
        if (outcome !is ReadingOutcome.Rejected) {
            host.synchronize(application.state().presentations.values, excludedWindowId, epoch)
        }
        return outcome
    }
}
