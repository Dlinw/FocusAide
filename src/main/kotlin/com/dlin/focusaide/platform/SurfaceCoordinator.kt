package com.dlin.focusaide.platform

import com.dlin.focusaide.application.NavigationDirection
import com.dlin.focusaide.application.ReadingIntent
import com.dlin.focusaide.application.ReadingApplicationState
import com.dlin.focusaide.application.ReadingOutcome
import com.dlin.focusaide.application.WindowId
import com.dlin.focusaide.application.WindowPresentation
import com.dlin.focusaide.domain.BookId
import com.dlin.focusaide.domain.ReadingLocator
import com.dlin.focusaide.domain.ReadingSurface
import com.dlin.focusaide.domain.SpineItemId
import com.dlin.focusaide.platform.settings.FocusAideSettings
import com.dlin.focusaide.platform.ui.CommentInlayPresentation
import com.dlin.focusaide.platform.ui.DispersedCommentsPresentation
import com.dlin.focusaide.platform.ui.ReadingPopups
import com.dlin.focusaide.platform.actions.ToggleReaderFeedback
import com.dlin.focusaide.platform.ui.status.FocusAideStatusBarWidget
import com.dlin.focusaide.platform.ui.toolwindow.locatorAtViewport
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.ui.popup.JBPopup
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.util.ui.UIUtil
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal interface ToolWindowSurface {
    fun render(presentation: WindowPresentation)
    fun clear()
    fun scrollPage(direction: NavigationDirection, onResult: (PageScrollResult) -> Unit)
}

@Service(Service.Level.APP)
internal class SurfaceCoordinator : Disposable, SurfacePresentationHost {
    private val application: ReadingApplicationService
        get() = service()
    private val settings: FocusAideSettings
        get() = service()
    private val engine by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        SurfaceCoordinatorEngine(application, this)
    }

    private val contexts = ConcurrentHashMap<WindowId, SurfaceContext>()
    private val toolWindowSurfaces = ConcurrentHashMap<WindowId, ToolWindowSurface>()
    private val statusWidgets = ConcurrentHashMap<WindowId, FocusAideStatusBarWidget>()
    private val latestPresentationEpochs = ConcurrentHashMap<WindowId, SurfaceEpoch>()
    private val popups = ConcurrentHashMap<WindowId, JBPopup>()
    private val pendingDocumentationCloses = ConcurrentHashMap<WindowId, PendingDocumentationClose>()
    private val inlays = ConcurrentHashMap<WindowId, CommentInlayPresentation>()
    private val dispersedInlays = ConcurrentHashMap<WindowId, DispersedCommentsPresentation>()
    private val suppressedPopupClosures = Collections.newSetFromMap(ConcurrentHashMap<JBPopup, Boolean>())
    private val suppressedToolWindowClosures = Collections.newSetFromMap(ConcurrentHashMap<WindowId, Boolean>())
    private val registeredProjects = Collections.newSetFromMap(ConcurrentHashMap<Project, Boolean>())
    private val visibilityBarrier = SurfaceVisibilityBarrier()
    private val disposed = AtomicBoolean()
    private val operationExecutor = ScheduledThreadPoolExecutor(1) { task ->
        Thread(task, "FocusAide operations").apply { isDaemon = true }
    }.apply {
        removeOnCancelPolicy = true
        executeExistingDelayedTasksAfterShutdownPolicy = false
    }
    private val viewportLock = Any()
    private val pendingViewports = mutableMapOf<WindowId, PendingViewport>()
    private val viewportTasks = mutableMapOf<WindowId, ScheduledFuture<*>>()
    private var viewportRevision = 0L
    private val hideAllSequencer = SurfaceHideAllSequencer(
        invalidate = {
            visibilityBarrier.suppressAll()
            latestPresentationEpochs.clear()
            cancelAllPendingViewports()
        },
        clearVisuals = ::hideAllVisuals,
        enqueue = ::executeOperation,
        hideModel = ::hideModel,
    )

    fun toggle(project: Project): ReadingOutcome {
        if (visibilityBarrier.isSuppressed()) {
            toggleAsync(project)
            return scheduledOutcome()
        }
        val context = context(project)
        val epoch = visibilityBarrier.capture(context.windowId)
        return if (application.state().presentations.containsKey(context.windowId)) {
            dismiss(context)
        } else {
            guardedOutcome(context, epoch) { engine.show(context, settings.selectedSurface, epoch) }
        }
    }

    fun toggleAsync(
        project: Project,
        onRejected: (ReadingOutcome.Rejected) -> Unit = {},
    ) {
        if (disposed.get() || project.isDisposed) return
        val context = context(project)
        val requested = settings.selectedSurface
        val epoch = visibilityBarrier.capture(context.windowId)
        executeOperation {
            if (!canRunEpoch(context, epoch)) return@executeOperation
            val outcome = if (
                !visibilityBarrier.isSuppressed() &&
                application.state().presentations.containsKey(context.windowId)
            ) {
                dismiss(context)
            } else {
                if (!resumeExplicit(context, epoch)) return@executeOperation
                guardedOutcome(context, epoch) { engine.show(context, requested, epoch) }
            }
            if (outcome is ReadingOutcome.Rejected) {
                UIUtil.invokeLaterIfNeeded {
                    if (!project.isDisposed) onRejected(outcome)
                }
            }
        }
    }

    fun show(project: Project, surface: ReadingSurface? = null): ReadingOutcome {
        if (visibilityBarrier.isSuppressed()) {
            showAsync(project, surface)
            return scheduledOutcome()
        }
        val requested = surface ?: settings.selectedSurface
        settings.selectedSurface = requested
        val context = context(project)
        pendingDocumentationCloses.remove(context.windowId)
        val epoch = visibilityBarrier.capture(context.windowId)
        return guardedOutcome(context, epoch) { engine.show(context, requested, epoch) }
    }

    fun showAsync(
        project: Project,
        surface: ReadingSurface? = null,
        expectedEpoch: SurfaceEpoch? = null,
    ) {
        if (disposed.get() || project.isDisposed) return
        val requested = surface ?: settings.selectedSurface
        settings.selectedSurface = requested
        val context = context(project)
        val epoch = expectedEpoch ?: visibilityBarrier.capture(context.windowId)
        val automatic = expectedEpoch != null
        if (epoch.windowId != context.windowId) return
        executeOperation {
            val allowed = if (automatic) canRun(context, epoch) else resumeExplicit(context, epoch)
            if (!allowed) return@executeOperation
            guardedOutcome(context, epoch) { engine.show(context, requested, epoch) }
        }
    }

    fun switchSurfaceIfVisibleAsync(project: Project, surface: ReadingSurface) {
        settings.selectedSurface = surface
        if (disposed.get() || project.isDisposed) return
        val context = context(project)
        val epoch = visibilityBarrier.capture(context.windowId)
        executeOperation {
            if (!canRun(context, epoch)) return@executeOperation
            guardedOutcome(context, epoch) { engine.showIfVisible(context, surface, epoch) }
        }
    }

    fun navigate(project: Project, direction: NavigationDirection): ReadingOutcome {
        cancelAllPendingViewports()
        val context = context(project)
        val epoch = visibilityBarrier.capture(context.windowId)
        if (!canRun(context, epoch)) return visibilitySuppressedOutcome()
        return guardedOutcome(context, epoch) { engine.navigate(context, direction, epoch) }
    }

    fun navigateAsync(project: Project, direction: NavigationDirection) {
        if (scrollVisibleSurfacePage(project, direction)) return
        navigateModelAsync(project, direction)
    }

    private fun navigateModelAsync(
        project: Project,
        direction: NavigationDirection,
        expectedPresentation: WindowPresentation? = null,
        expectedEpoch: SurfaceEpoch? = null,
    ) {
        cancelAllPendingViewports()
        val context = context(project)
        val epoch = expectedEpoch ?: visibilityBarrier.capture(context.windowId)
        if (epoch.windowId != context.windowId) return
        executeOperation {
            if (!canRun(context, epoch)) return@executeOperation
            navigateIfCurrentPresentation(
                expected = expectedPresentation,
                current = { activeState()?.presentations?.get(context.windowId) },
            ) {
                guardedOutcome(context, epoch) { engine.navigate(context, direction, epoch) }
            }
        }
    }

    private fun scrollVisibleSurfacePage(project: Project, direction: NavigationDirection): Boolean {
        if (disposed.get() || project.isDisposed) return false
        val windowId = windowId(project)
        val presentation = activeState()?.presentations?.get(windowId)
            ?: return false
        return when (presentation.actualSurface) {
            ReadingSurface.TOOL_WINDOW -> scrollToolWindowPage(project, direction, presentation)
            ReadingSurface.DOCUMENTATION_POPUP,
            ReadingSurface.COMPLETION_POPUP,
            -> scrollPopupPage(project, direction, presentation)
            ReadingSurface.COMMENT_INLAY,
            ReadingSurface.DISPERSED_COMMENTS,
            ReadingSurface.STATUS_BAR,
            -> false
        }
    }

    private fun scrollToolWindowPage(
        project: Project,
        direction: NavigationDirection,
        presentation: WindowPresentation,
    ): Boolean {
        val windowId = presentation.windowId
        val surface = toolWindowSurfaces[windowId] ?: return false
        val epoch = visibilityBarrier.capture(windowId)
        UIUtil.invokeLaterIfNeeded {
            if (
                toolWindowSurfaces[windowId] !== surface ||
                activeState()?.presentations?.get(windowId) !== presentation ||
                !visibilityBarrier.isCurrent(epoch)
            ) {
                return@invokeLaterIfNeeded
            }
            surface.scrollPage(direction) { result ->
                if (
                    result == PageScrollResult.BOUNDARY &&
                    toolWindowSurfaces[windowId] === surface &&
                    activeState()?.presentations?.get(windowId) === presentation &&
                    visibilityBarrier.isCurrent(epoch)
                ) {
                    navigateModelAsync(project, direction, presentation, epoch)
                }
            }
        }
        return true
    }

    private fun scrollPopupPage(
        project: Project,
        direction: NavigationDirection,
        presentation: WindowPresentation,
    ): Boolean {
        val windowId = presentation.windowId
        val popup = popups[windowId] ?: return true
        val epoch = visibilityBarrier.capture(windowId)
        UIUtil.invokeLaterIfNeeded {
            if (
                popups[windowId] !== popup ||
                activeState()?.presentations?.get(windowId) !== presentation ||
                !visibilityBarrier.isCurrent(epoch)
            ) {
                return@invokeLaterIfNeeded
            }
            if (ReadingPopups.scrollPage(popup, presentation, direction) == PageScrollResult.BOUNDARY) {
                navigateModelAsync(project, direction, presentation, epoch)
            }
        }
        return true
    }

    fun jumpTo(
        project: Project,
        spineItemId: SpineItemId,
        fragment: String? = null,
        normalizedCodePointOffset: Long? = null,
    ): ReadingOutcome {
        cancelAllPendingViewports()
        val context = context(project)
        val epoch = visibilityBarrier.capture(context.windowId)
        if (!canRun(context, epoch)) return visibilitySuppressedOutcome()
        return guardedOutcome(context, epoch) {
            engine.jumpTo(context, spineItemId, fragment, normalizedCodePointOffset, epoch)
        }
    }

    fun jumpToAsync(
        project: Project,
        spineItemId: SpineItemId,
        fragment: String? = null,
        normalizedCodePointOffset: Long? = null,
    ) {
        cancelAllPendingViewports()
        val context = context(project)
        val epoch = visibilityBarrier.capture(context.windowId)
        executeOperation {
            if (!canRun(context, epoch)) return@executeOperation
            guardedOutcome(context, epoch) {
                engine.jumpTo(context, spineItemId, fragment, normalizedCodePointOffset, epoch)
            }
        }
    }

    internal fun toolWindowViewportChanged(
        project: Project,
        locator: ReadingLocator,
        onApplied: () -> Unit = {},
    ) {
        if (disposed.get() || project.isDisposed || visibilityBarrier.isSuppressed()) return
        val context = context(project)
        val epoch = visibilityBarrier.capture(context.windowId)
        val pending = synchronized(viewportLock) {
            viewportRevision += 1
            PendingViewport(viewportRevision, context, locator, epoch, onApplied).also {
                pendingViewports[context.windowId] = it
                viewportTasks.remove(context.windowId)?.cancel(false)
            }
        }
        try {
            val task = operationExecutor.schedule(
                { applyPendingViewport(context.windowId, pending.revision) },
                VIEWPORT_DEBOUNCE_MILLIS,
                TimeUnit.MILLISECONDS,
            )
            synchronized(viewportLock) {
                if (pendingViewports[context.windowId]?.revision == pending.revision) {
                    viewportTasks[context.windowId] = task
                } else {
                    task.cancel(false)
                }
            }
        } catch (_: RejectedExecutionException) {
            synchronized(viewportLock) {
                pendingViewports.remove(context.windowId, pending)
            }
        }
    }

    fun selectBook(project: Project, bookId: BookId): ReadingOutcome {
        cancelAllPendingViewports()
        val context = context(project)
        val epoch = visibilityBarrier.capture(context.windowId)
        val outcome = application.handle(ReadingIntent.SelectBook(bookId))
        synchronize(application.state().presentations.values, epoch = epoch)
        return outcome
    }

    internal fun captureVisibilityEpoch(project: Project): SurfaceEpoch {
        val context = context(project)
        return visibilityBarrier.capture(context.windowId)
    }

    internal fun isVisibilityEpochCurrent(epoch: SurfaceEpoch): Boolean =
        !disposed.get() && visibilityBarrier.isCurrent(epoch)

    fun selectBookAndShowAsync(
        project: Project,
        bookId: BookId,
        surface: ReadingSurface,
        expectedEpoch: SurfaceEpoch? = null,
    ) {
        if (disposed.get() || project.isDisposed) return
        val context = context(project)
        val epoch = expectedEpoch ?: visibilityBarrier.capture(context.windowId)
        val automatic = expectedEpoch != null
        if (epoch.windowId != context.windowId) return
        executeOperation {
            val allowed = if (automatic) canRun(context, epoch) else resumeExplicit(context, epoch)
            if (!allowed) return@executeOperation
            cancelAllPendingViewports()
            val outcome = application.handle(ReadingIntent.SelectBook(bookId))
            if (outcome !is ReadingOutcome.Rejected && canRun(context, epoch)) {
                synchronize(application.state().presentations.values, epoch = epoch)
                guardedOutcome(context, epoch) { engine.show(context, surface, epoch) }
            }
        }
    }

    fun refreshLibrary(): ReadingOutcome {
        cancelAllPendingViewports()
        val epoch = visibilityBarrier.capture()
        val outcome = application.handle(ReadingIntent.RefreshLibrary)
        synchronize(application.state().presentations.values, epoch = epoch)
        return outcome
    }

    fun refreshLibraryAsync() {
        val epoch = visibilityBarrier.capture()
        executeOperation {
            cancelAllPendingViewports()
            val outcome = application.handle(ReadingIntent.RefreshLibrary)
            if (outcome !is ReadingOutcome.Rejected) {
                synchronize(application.state().presentations.values, epoch = epoch)
            }
        }
    }

    fun synchronizeLibraryStateAsync() {
        val epoch = visibilityBarrier.capture()
        executeOperation {
            val state = runCatching(application::state).getOrNull() ?: return@executeOperation
            synchronize(state.presentations.values, epoch = epoch)
        }
    }

    fun hide(project: Project): ReadingOutcome = dismiss(context(project))

    fun hideAll(applicationDeactivated: Boolean = false): ReadingOutcome {
        hideAllSequencer.request(applicationDeactivated)
        return ReadingOutcome.StateChanged(
            ReadingApplicationState(
                books = emptyList(),
                session = null,
                tableOfContents = emptyList(),
                selectedSurface = settings.selectedSurface,
                presentations = emptyMap(),
            ),
        )
    }

    internal fun toolWindowHidden(project: Project) {
        val windowId = windowId(project)
        if (suppressedToolWindowClosures.remove(windowId)) return
        cancelPendingViewport(windowId)
        visibilityBarrier.invalidate(windowId)
        executeOperation {
            val existing = ApplicationManager.getApplication()
                .getServiceIfCreated(ReadingApplicationService::class.java)
                ?.takeUnless(ReadingApplicationService::isDisposed)
                ?: return@executeOperation
            val presentation = runCatching { existing.state().presentations[windowId] }.getOrNull()
                ?.takeIf { it.actualSurface == ReadingSurface.TOOL_WINDOW }
                ?: return@executeOperation
            if (runCatching { existing.state().presentations[windowId] }.getOrNull() == presentation) {
                existing.handle(ReadingIntent.Dismiss(windowId))
            }
        }
    }

    internal fun toolWindowShown(project: Project) {
        if (disposed.get() || project.isDisposed) return
        val windowId = windowId(project)
        val presentation = activeState()?.presentations?.get(windowId)
        val epoch = latestPresentationEpochs[windowId]
        if (
            presentation?.actualSurface == ReadingSurface.TOOL_WINDOW &&
            epoch != null &&
            visibilityBarrier.isCurrent(epoch)
        ) {
            return
        }
        showAsync(project, ReadingSurface.TOOL_WINDOW)
    }

    fun registerStatusWidget(project: Project, widget: FocusAideStatusBarWidget) {
        if (disposed.get() || project.isDisposed) return
        val context = context(project)
        statusWidgets[context.windowId] = widget
        val originEpoch = latestPresentationEpochs[context.windowId] ?: return
        val state = activeState() ?: return
        val presentation = state.presentations[context.windowId]
            ?.takeIf { it.actualSurface == ReadingSurface.STATUS_BAR }
            ?: return
        if (!visibilityBarrier.allowsPresentation(originEpoch, presentation, state)) return
        widget.showText(presentation.slice.plainText)
    }

    fun unregisterStatusWidget(widget: com.intellij.openapi.wm.StatusBarWidget) {
        statusWidgets.entries.removeIf { (_, registered) -> registered === widget }
    }

    internal fun registerToolWindow(project: Project, surface: ToolWindowSurface) {
        if (disposed.get() || project.isDisposed) return
        val context = context(project)
        toolWindowSurfaces[context.windowId] = surface
        val originEpoch = latestPresentationEpochs[context.windowId] ?: return
        val state = activeState() ?: return
        val presentation = state.presentations[context.windowId]
            ?.takeIf { it.actualSurface == ReadingSurface.TOOL_WINDOW }
            ?: return
        if (!visibilityBarrier.allowsPresentation(originEpoch, presentation, state)) return
        UIUtil.invokeLaterIfNeeded {
            if (
                toolWindowSurfaces[context.windowId] === surface &&
                presentationCommitIsCurrent(context, presentation, originEpoch)
            ) {
                surface.render(presentation)
            }
        }
    }

    internal fun unregisterToolWindow(surface: ToolWindowSurface) {
        toolWindowSurfaces.entries.removeIf { (_, registered) -> registered === surface }
    }

    override fun present(context: SurfaceContext, presentation: WindowPresentation, epoch: SurfaceEpoch) {
        if (
            presentation.windowId != context.windowId ||
            pendingDocumentationCloses.containsKey(context.windowId) ||
            !canRun(context, epoch)
        ) {
            return
        }
        latestPresentationEpochs[presentation.windowId] = epoch
        UIUtil.invokeLaterIfNeeded {
            if (!presentationCommitIsCurrent(context, presentation, epoch)) return@invokeLaterIfNeeded
            val currentContext = validateContext(context, presentation) ?: return@invokeLaterIfNeeded
            contexts[currentContext.windowId] = currentContext
            presentNow(currentContext, presentation, epoch)
        }
    }

    override fun synchronize(
        presentations: Collection<WindowPresentation>,
        excludedWindowId: WindowId?,
        epoch: SurfaceEpoch,
    ) {
        if (disposed.get() || !visibilityBarrier.isGlobalCurrent(epoch)) return
        val snapshot = presentations.associateBy(WindowPresentation::windowId)
        UIUtil.invokeLaterIfNeeded {
            if (disposed.get() || !visibilityBarrier.isGlobalCurrent(epoch)) return@invokeLaterIfNeeded
            val current = activeState()?.presentations ?: return@invokeLaterIfNeeded
            val byWindow = if (snapshot == current) snapshot else current
            epoch.windowId
                ?.takeIf { !visibilityBarrier.isCurrent(epoch) }
                ?.let { hideVisuals(it, hideToolWindow = true) }
            val registered = (
                contexts.keys + toolWindowSurfaces.keys + statusWidgets.keys + popups.keys + inlays.keys +
                    dispersedInlays.keys
                ).toSet()
            (registered - byWindow.keys - setOfNotNull(excludedWindowId)).forEach {
                hideVisuals(it, hideToolWindow = true)
            }
            byWindow.forEach { (windowId, presentation) ->
                if (windowId == excludedWindowId) return@forEach
                if (pendingDocumentationCloses.containsKey(windowId)) return@forEach
                val context = contexts[windowId] ?: return@forEach
                val targetEpoch = if (windowId == epoch.windowId) {
                    epoch
                } else {
                    visibilityBarrier.capture(windowId).takeIf {
                        it.globalGeneration == epoch.globalGeneration
                    } ?: return@forEach
                }
                if (!presentationCommitIsCurrent(context, presentation, targetEpoch)) return@forEach
                validateContext(context, presentation)?.let { currentContext ->
                    latestPresentationEpochs[windowId] = targetEpoch
                    contexts[windowId] = currentContext
                    presentNow(currentContext, presentation, targetEpoch)
                }
            }
        }
    }

    override fun hide(windowId: WindowId) {
        UIUtil.invokeLaterIfNeeded { hideVisuals(windowId, hideToolWindow = true) }
    }

    override fun hideAll() {
        hideAllVisuals()
    }

    override fun dispose() {
        if (!disposed.compareAndSet(false, true)) return
        visibilityBarrier.suppressAll()
        cancelAllPendingViewports()
        operationExecutor.shutdownNow()
        UIUtil.invokeLaterIfNeeded {
            hideAllVisualsNow()
            contexts.clear()
            toolWindowSurfaces.clear()
            statusWidgets.clear()
            latestPresentationEpochs.clear()
            popups.clear()
            pendingDocumentationCloses.clear()
            inlays.clear()
            dispersedInlays.clear()
            suppressedPopupClosures.clear()
            suppressedToolWindowClosures.clear()
            registeredProjects.clear()
        }
    }

    private fun context(project: Project): SurfaceContext {
        registerProject(project)
        val current = SurfaceContext(
            project = project,
            editor = FileEditorManager.getInstance(project).selectedTextEditor,
        )
        val previous = contexts.put(current.windowId, current)
        if (
            previous != null &&
            (previous.project !== current.project || previous.editor !== current.editor)
        ) {
            visibilityBarrier.invalidate(current.windowId)
            val stalePresentation = activeState()?.presentations?.get(current.windowId)
            if (stalePresentation?.actualSurface?.requiresEditor == true) {
                UIUtil.invokeLaterIfNeeded { hideVisuals(current.windowId, hideToolWindow = false) }
                dismissModelAsync(current.windowId, stalePresentation)
            }
        }
        return current
    }

    private fun registerProject(project: Project) {
        if (disposed.get() || project.isDisposed) return
        if (!registeredProjects.add(project)) return
        Disposer.register(project) {
            val windowId = windowId(project)
            visibilityBarrier.invalidate(windowId)
            cancelPendingViewport(windowId)
            dismissModelAsync(windowId)
            registeredProjects.remove(project)
            UIUtil.invokeLaterIfNeeded {
                hideVisuals(windowId, hideToolWindow = false)
                contexts.remove(windowId)
                toolWindowSurfaces.remove(windowId)
                statusWidgets.remove(windowId)
                latestPresentationEpochs.remove(windowId)
            }
        }
    }

    private fun showToolWindow(context: SurfaceContext, presentation: WindowPresentation, epoch: SurfaceEpoch) {
        val toolWindow = ToolWindowManager.getInstance(context.project).getToolWindow(TOOL_WINDOW_ID) ?: return
        toolWindow.show {
            if (presentationCommitIsCurrent(context, presentation, epoch)) {
                toolWindowSurfaces[context.windowId]?.render(presentation)
            } else {
                val latestEpoch = latestPresentationEpochs[context.windowId]
                val latestPresentation = activeState()?.presentations?.get(context.windowId)
                if (
                    latestEpoch != null &&
                    visibilityBarrier.isCurrent(latestEpoch) &&
                    latestPresentation?.actualSurface == ReadingSurface.TOOL_WINDOW &&
                    presentationCommitIsCurrent(context, latestPresentation, latestEpoch)
                ) {
                    toolWindowSurfaces[context.windowId]?.render(latestPresentation)
                } else {
                    hideToolWindow(context.windowId, context.project)
                }
            }
        }
    }

    private fun presentNow(context: SurfaceContext, presentation: WindowPresentation, epoch: SurfaceEpoch) {
        hideVisuals(context.windowId, hideToolWindow = presentation.actualSurface != ReadingSurface.TOOL_WINDOW)
        when (presentation.actualSurface) {
            ReadingSurface.TOOL_WINDOW -> showToolWindow(context, presentation, epoch)
            ReadingSurface.DOCUMENTATION_POPUP -> showDocumentation(context, presentation, epoch)
            ReadingSurface.COMPLETION_POPUP -> showCompletion(context, presentation)
            ReadingSurface.COMMENT_INLAY -> showComment(context, presentation)
            ReadingSurface.DISPERSED_COMMENTS -> showDispersedComments(context, presentation)
            ReadingSurface.STATUS_BAR -> statusWidgets[context.windowId]?.showText(presentation.slice.plainText)
        }
    }

    private fun showDocumentation(
        context: SurfaceContext,
        presentation: WindowPresentation,
        epoch: SurfaceEpoch,
    ) {
        val bookId = activeState()?.session?.bookId ?: return
        val session = DocumentationPopupSession(context, bookId, presentation, epoch)
        session.popup = ReadingPopups.showDocumentation(
            context = context,
            presentation = presentation,
            onViewportChanged = { fraction ->
                documentationViewportChanged(session, fraction)
            },
            onClosed = { fraction ->
                documentationPopupClosed(session, fraction)
            },
        )
        session.popup?.let { popups[context.windowId] = it }
    }

    private fun showCompletion(context: SurfaceContext, presentation: WindowPresentation) {
        var created: JBPopup? = null
        created = ReadingPopups.showCompletion(context, presentation) {
            popupClosed(context, created)
        }
        created?.let { popups[context.windowId] = it }
    }

    private fun showComment(context: SurfaceContext, presentation: WindowPresentation) {
        var created: CommentInlayPresentation? = null
        created = CommentInlayPresentation.show(context, presentation) {
            if (inlays.remove(context.windowId, created)) {
                created?.dispose()
                visibilityBarrier.invalidate(context.windowId)
                dismissModelAsync(context.windowId)
            }
        }
        created?.let { shown ->
            inlays[context.windowId] = shown
            val available = presentation.slice.plainText.codePointCount(0, presentation.slice.plainText.length)
            if (shown.visibleCodePoints < available) {
                executeOperation {
                    application.handle(
                        ReadingIntent.LimitVisibleSlice(context.windowId, shown.visibleCodePoints),
                    )
                }
            }
        }
    }

    private fun showDispersedComments(context: SurfaceContext, presentation: WindowPresentation) {
        dispersedInlays.entries.toList().forEach { (windowId, existing) ->
            if (dispersedInlays.remove(windowId, existing)) existing.dispose()
        }
        var created: DispersedCommentsPresentation? = null
        when (
            val result = DispersedCommentsPresentation.show(
                context = context,
                presentation = presentation,
                densityPercent = settings.dispersedCommentDensityPercent,
                distribution = settings.dispersedCommentDistribution,
                onMeasured = { endExclusive, previousPageStart ->
                    executeOperation {
                        val current = activeState()?.presentations?.get(context.windowId) ?: return@executeOperation
                        if (
                            current.actualSurface == ReadingSurface.DISPERSED_COMMENTS &&
                            current.slice.startInclusive == presentation.slice.startInclusive
                        ) {
                            application.handle(
                                ReadingIntent.UpdateDynamicSlice(context.windowId, endExclusive, previousPageStart),
                            )
                        }
                    }
                },
                onDismiss = {
                    if (dispersedInlays.remove(context.windowId, created)) {
                        created?.dispose()
                        visibilityBarrier.invalidate(context.windowId)
                        dismissModelAsync(context.windowId)
                    }
                },
            )
        ) {
            is DispersedCommentsPresentation.ShowResult.Shown -> {
                created = result.presentation
                dispersedInlays[context.windowId] = result.presentation
            }
            is DispersedCommentsPresentation.ShowResult.Rejected -> {
                visibilityBarrier.invalidate(context.windowId)
                dismissModelAsync(context.windowId, presentation)
                ToggleReaderFeedback().report(
                    context.project,
                    ReadingOutcome.Rejected("dispersed-comments-unavailable", result.message),
                )
            }
        }
    }

    private fun popupClosed(context: SurfaceContext, popup: JBPopup?) {
        if (popup == null || suppressedPopupClosures.remove(popup)) return
        if (popups.remove(context.windowId, popup)) {
            visibilityBarrier.invalidate(context.windowId)
            dismissModelAsync(context.windowId)
        }
    }

    private fun documentationViewportChanged(
        session: DocumentationPopupSession,
        fraction: Double,
    ) {
        val context = session.context
        val popup = session.popup
        if (popup == null || popups[context.windowId] !== popup) return
        val locator = session.presentation.slice.locatorAtViewport(fraction)
        executeOperation {
            if (popups[context.windowId] !== popup || !canRun(context, session.epoch)) return@executeOperation
            val state = activeState() ?: return@executeOperation
            if (
                state.session?.bookId != session.bookId ||
                state.presentations[context.windowId] !== session.presentation
            ) {
                return@executeOperation
            }
            engine.documentationViewportChanged(context, locator, session.epoch)
        }
    }

    private fun documentationPopupClosed(
        session: DocumentationPopupSession,
        finalFraction: Double?,
    ) {
        val context = session.context
        val popup = session.popup
        if (popup == null) return
        if (suppressedPopupClosures.remove(popup)) {
            saveDocumentationViewportIfCurrent(session, finalFraction)
            return
        }
        if (!popups.remove(context.windowId, popup)) return
        val stateAtClose = activeState() ?: return
        val saveFinalViewport =
            stateAtClose.session?.bookId == session.bookId &&
                stateAtClose.presentations[context.windowId] === session.presentation
        val close = PendingDocumentationClose()
        pendingDocumentationCloses[context.windowId] = close
        visibilityBarrier.invalidate(context.windowId)
        executeOperation {
            try {
                if (
                    pendingDocumentationCloses[context.windowId] !== close ||
                    popups.containsKey(context.windowId)
                ) {
                    return@executeOperation
                }
                val existing = existingApplication() ?: return@executeOperation
                if (saveFinalViewport) {
                    val currentState = runCatching(existing::state).getOrNull() ?: return@executeOperation
                    if (
                        currentState.session?.bookId == session.bookId &&
                        currentState.presentations[context.windowId] === session.presentation
                    ) {
                        finalFraction?.let { fraction ->
                            existing.handle(
                                ReadingIntent.DocumentationViewportChanged(
                                    context.windowId,
                                    session.presentation.slice.locatorAtViewport(fraction),
                                ),
                            )
                        }
                    }
                }
                if (
                    pendingDocumentationCloses[context.windowId] === close &&
                    !popups.containsKey(context.windowId)
                ) {
                    existing.handle(ReadingIntent.Dismiss(context.windowId))
                    latestPresentationEpochs.remove(context.windowId)
                }
            } finally {
                pendingDocumentationCloses.remove(context.windowId, close)
            }
        }
    }

    private fun saveDocumentationViewportIfCurrent(
        session: DocumentationPopupSession,
        finalFraction: Double?,
    ) {
        val context = session.context
        val fraction = finalFraction ?: return
        val stateAtClose = activeState() ?: return
        if (
            stateAtClose.session?.bookId != session.bookId ||
            stateAtClose.presentations[context.windowId] !== session.presentation
        ) {
            return
        }
        val locator = session.presentation.slice.locatorAtViewport(fraction)
        executeOperation {
            val existing = existingApplication() ?: return@executeOperation
            val state = runCatching(existing::state).getOrNull() ?: return@executeOperation
            if (
                state.session?.bookId == session.bookId &&
                state.presentations[context.windowId] === session.presentation
            ) {
                existing.handle(ReadingIntent.DocumentationViewportChanged(context.windowId, locator))
            }
        }
    }

    private fun existingApplication(): ReadingApplicationService? =
        ApplicationManager.getApplication()
            .getServiceIfCreated(ReadingApplicationService::class.java)
            ?.takeUnless(ReadingApplicationService::isDisposed)

    private fun dismiss(context: SurfaceContext): ReadingOutcome {
        cancelPendingViewport(context.windowId)
        visibilityBarrier.invalidate(context.windowId)
        return engine.dismiss(context)
    }

    private fun guardedOutcome(
        context: SurfaceContext,
        epoch: SurfaceEpoch,
        operation: () -> ReadingOutcome,
    ): ReadingOutcome {
        val outcome = operation()
        if (!canRun(context, epoch) && outcome is ReadingOutcome.Presented) {
            val existing = ApplicationManager.getApplication()
                .getServiceIfCreated(ReadingApplicationService::class.java)
                ?.takeUnless(ReadingApplicationService::isDisposed)
            if (runCatching { existing?.state()?.presentations?.get(context.windowId) }.getOrNull() == outcome.presentation) {
                existing?.handle(ReadingIntent.Dismiss(context.windowId))
            }
        }
        return outcome
    }

    private fun presentationCommitIsCurrent(
        context: SurfaceContext,
        presentation: WindowPresentation,
        epoch: SurfaceEpoch,
    ): Boolean =
        !disposed.get() &&
            !context.project.isDisposed &&
            visibilityBarrier.allowsPresentation(epoch, presentation, activeState())

    private fun validateContext(
        context: SurfaceContext,
        presentation: WindowPresentation,
    ): SurfaceContext? {
        if (context.project.isDisposed) {
            rejectPresentation(context.windowId, presentation)
            return null
        }
        val selectedEditor = FileEditorManager.getInstance(context.project).selectedTextEditor
        if (
            presentation.actualSurface.requiresEditor &&
            (selectedEditor == null || selectedEditor.isDisposed || selectedEditor !== context.editor)
        ) {
            rejectPresentation(context.windowId, presentation)
            return null
        }
        return context.copy(editor = selectedEditor)
    }

    private fun rejectPresentation(windowId: WindowId, presentation: WindowPresentation) {
        visibilityBarrier.invalidate(windowId)
        dismissModelAsync(windowId, presentation)
        hideVisuals(windowId, hideToolWindow = true)
    }

    private fun canRunEpoch(context: SurfaceContext, epoch: SurfaceEpoch): Boolean =
        !disposed.get() &&
            !context.project.isDisposed &&
            epoch.windowId == context.windowId &&
            visibilityBarrier.isEpochCurrent(epoch)

    private fun resumeExplicit(context: SurfaceContext, epoch: SurfaceEpoch): Boolean =
        canRunEpoch(context, epoch) && visibilityBarrier.resumeExplicit(epoch)

    private fun canRun(context: SurfaceContext, epoch: SurfaceEpoch): Boolean =
        canRunEpoch(context, epoch) && visibilityBarrier.isCurrent(epoch)

    private fun scheduledOutcome(): ReadingOutcome = ReadingOutcome.Rejected(
        code = "operation-scheduled",
        message = "The reader will be shown after pending operations complete",
    )

    private fun visibilitySuppressedOutcome(): ReadingOutcome = ReadingOutcome.Rejected(
        code = "visibility-suppressed",
        message = "Show the reader before navigating",
    )

    private fun activeState(): ReadingApplicationState? {
        val existing = ApplicationManager.getApplication().getServiceIfCreated(ReadingApplicationService::class.java)
            ?.takeUnless(ReadingApplicationService::isDisposed)
            ?: return null
        return existing.stateSnapshot()
    }

    private fun executeOperation(operation: () -> Unit) {
        if (disposed.get()) return
        try {
            operationExecutor.execute {
                if (!disposed.get()) operation()
            }
        } catch (_: RejectedExecutionException) {
            // The coordinator is already shutting down.
        }
    }

    private fun hideModel(applicationDeactivated: Boolean) {
        val existing = ApplicationManager.getApplication().getServiceIfCreated(ReadingApplicationService::class.java)
            ?.takeUnless(ReadingApplicationService::isDisposed)
            ?: return
        existing.handle(
            if (applicationDeactivated) {
                ReadingIntent.ApplicationDeactivated
            } else {
                ReadingIntent.HideAll
            },
        )
    }

    private fun dismissModelAsync(
        windowId: WindowId,
        expectedPresentation: WindowPresentation? = null,
    ) {
        executeOperation {
            val existing = ApplicationManager.getApplication()
                .getServiceIfCreated(ReadingApplicationService::class.java)
                ?.takeUnless(ReadingApplicationService::isDisposed)
                ?: return@executeOperation
            if (
                expectedPresentation == null ||
                runCatching { existing.state().presentations[windowId] }.getOrNull() == expectedPresentation
            ) {
                existing.handle(ReadingIntent.Dismiss(windowId))
            }
        }
    }

    private fun applyPendingViewport(windowId: WindowId, revision: Long) {
        val pending: PendingViewport = synchronized(viewportLock) {
            val current = pendingViewports[windowId] ?: return
            if (current.revision != revision) return
            viewportTasks.remove(windowId)
            pendingViewports.remove(windowId)
            current
        }
        if (!canRun(pending.context, pending.epoch)) return
        val outcome = engine.toolWindowViewportChanged(
            pending.context,
            pending.locator,
            pending.epoch,
        )
        if (outcome !is ReadingOutcome.Rejected && canRun(pending.context, pending.epoch)) {
            UIUtil.invokeLaterIfNeeded {
                if (canRun(pending.context, pending.epoch)) pending.onApplied()
            }
        }
    }

    private fun cancelPendingViewport(windowId: WindowId) {
        synchronized(viewportLock) {
            pendingViewports.remove(windowId)
            viewportTasks.remove(windowId)?.cancel(false)
        }
    }

    private fun cancelAllPendingViewports() {
        synchronized(viewportLock) {
            pendingViewports.clear()
            viewportTasks.values.forEach { it.cancel(false) }
            viewportTasks.clear()
        }
    }

    private fun hideAllVisuals() {
        UIUtil.invokeLaterIfNeeded(::hideAllVisualsNow)
    }

    private fun hideAllVisualsNow() {
        val ids = (
            contexts.keys + toolWindowSurfaces.keys + statusWidgets.keys + popups.keys + inlays.keys +
                dispersedInlays.keys
            ).toSet()
        ids.forEach { hideVisuals(it, hideToolWindow = true) }
        ProjectManager.getInstance().openProjects.forEach { project ->
            hideToolWindow(windowId(project), project)
        }
    }

    private fun hideVisuals(windowId: WindowId, hideToolWindow: Boolean) {
        popups.remove(windowId)?.let { popup ->
            suppressedPopupClosures += popup
            if (!popup.isDisposed) popup.cancel()
        }
        inlays.remove(windowId)?.dispose()
        dispersedInlays.remove(windowId)?.dispose()
        statusWidgets[windowId]?.clear()
        toolWindowSurfaces[windowId]?.clear()
        if (hideToolWindow) {
            contexts[windowId]?.project?.let { project ->
                hideToolWindow(windowId, project)
            }
        }
    }

    private fun hideToolWindow(windowId: WindowId, project: Project) {
        val toolWindow = ToolWindowManager.getInstance(project).getToolWindow(TOOL_WINDOW_ID) ?: return
        if (!toolWindow.isVisible) return
        suppressedToolWindowClosures += windowId
        toolWindow.hide(null)
    }

    companion object {
        const val TOOL_WINDOW_ID = "FocusAide"
        private const val VIEWPORT_DEBOUNCE_MILLIS = 120L
    }
}

private data class PendingViewport(
    val revision: Long,
    val context: SurfaceContext,
    val locator: ReadingLocator,
    val epoch: SurfaceEpoch,
    val onApplied: () -> Unit,
)

private class PendingDocumentationClose

private class DocumentationPopupSession(
    val context: SurfaceContext,
    val bookId: BookId,
    val presentation: WindowPresentation,
    val epoch: SurfaceEpoch,
) {
    var popup: JBPopup? = null
}

private fun windowId(project: Project): WindowId = WindowId("project:${project.locationHash}")

internal fun navigateIfCurrentPresentation(
    expected: WindowPresentation?,
    current: () -> WindowPresentation?,
    navigate: () -> Unit,
): Boolean {
    if (expected != null && current() !== expected) return false
    navigate()
    return true
}
