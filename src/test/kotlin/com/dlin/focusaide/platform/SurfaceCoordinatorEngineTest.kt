package com.dlin.focusaide.platform

import com.dlin.focusaide.application.ReadingApplicationState
import com.dlin.focusaide.application.ReadingIntent
import com.dlin.focusaide.application.ReadingOutcome
import com.dlin.focusaide.application.WindowId
import com.dlin.focusaide.application.WindowPresentation
import com.dlin.focusaide.domain.ReadingLocator
import com.dlin.focusaide.domain.ReadingSlice
import com.dlin.focusaide.domain.ReadingSurface
import com.dlin.focusaide.domain.SpineItemId
import com.intellij.testFramework.fixtures.BasePlatformTestCase

class SurfaceCoordinatorEngineTest : BasePlatformTestCase() {
    fun testShowPresentsOutcomeAtPlatformHostAndDeactivationHidesEverySurface() {
        val presentation = presentation(ReadingSurface.COMMENT_INLAY)
        val controller = RecordingController(ReadingOutcome.Presented(presentation))
        val host = RecordingHost()
        val engine = SurfaceCoordinatorEngine(controller, host)
        val context = SurfaceContext(project, editor = null, richRenderingAvailable = false)

        engine.show(context, ReadingSurface.COMMENT_INLAY, epoch(context))
        engine.hideAll(applicationDeactivated = true)

        val show = controller.intents.first() as ReadingIntent.Show
        assertEquals(ReadingSurface.COMMENT_INLAY, show.requestedSurface)
        assertFalse(show.capabilities.editorAvailable)
        assertSame(presentation, host.presented.single().second)
        assertSame(ReadingIntent.ApplicationDeactivated, controller.intents.last())
        assertEquals(1, host.hideAllCalls)
    }

    fun testDisplayModeSwitchShowsTheNewSurfaceOnlyWhenThatWindowIsAlreadyVisible() {
        val context = SurfaceContext(project, editor = null, richRenderingAvailable = false)
        val hiddenController = RecordingController(ReadingOutcome.StateChanged(applicationState(emptyMap())))
        val hiddenHost = RecordingHost()

        SurfaceCoordinatorEngine(hiddenController, hiddenHost).showIfVisible(
            context,
            ReadingSurface.DOCUMENTATION_POPUP,
            epoch(context),
        )

        assertTrue(hiddenController.intents.isEmpty())
        assertTrue(hiddenHost.presented.isEmpty())

        val current = presentation(ReadingSurface.STATUS_BAR).copy(windowId = context.windowId)
        val switched = presentation(ReadingSurface.COMMENT_INLAY).copy(windowId = context.windowId)
        val visibleController = RecordingController(
            ReadingOutcome.Presented(switched),
            applicationState(mapOf(context.windowId to current)),
        )
        val visibleHost = RecordingHost()

        SurfaceCoordinatorEngine(visibleController, visibleHost).showIfVisible(
            context,
            ReadingSurface.COMMENT_INLAY,
            epoch(context),
        )

        val show = visibleController.intents.single() as ReadingIntent.Show
        assertEquals(ReadingSurface.COMMENT_INLAY, show.requestedSurface)
        assertSame(switched, visibleHost.presented.single().second)
    }

    fun testNavigationSynchronizesEveryVisibleProjectWindow() {
        val first = presentation(ReadingSurface.STATUS_BAR)
        val second = first.copy(windowId = WindowId("other-window"))
        val state = ReadingApplicationState(
            books = emptyList(),
            session = null,
            tableOfContents = emptyList(),
            selectedSurface = ReadingSurface.STATUS_BAR,
            presentations = mapOf(first.windowId to first, second.windowId to second),
        )
        val controller = RecordingController(ReadingOutcome.Presented(first), state)
        val host = RecordingHost()
        val engine = SurfaceCoordinatorEngine(controller, host)

        engine.navigate(
            SurfaceContext(project, editor = null, richRenderingAvailable = false),
            com.dlin.focusaide.application.NavigationDirection.NEXT,
            SurfaceEpoch(0, WindowId("project:${project.locationHash}"), 0),
        )

        assertEquals(setOf(first, second), host.synchronized.single().presentations.toSet())
        assertNull(host.synchronized.single().excludedWindowId)
    }

    fun testToolWindowViewportChangeSynchronizesOtherWindowsWithoutReloadingItsSource() {
        val context = SurfaceContext(project, editor = null, richRenderingAvailable = true)
        val source = presentation(ReadingSurface.TOOL_WINDOW).copy(windowId = context.windowId)
        val other = source.copy(windowId = WindowId("other-window"))
        val locator = ReadingLocator(SpineItemId("next-chapter"), 42)
        val state = ReadingApplicationState(
            books = emptyList(),
            session = null,
            tableOfContents = emptyList(),
            selectedSurface = ReadingSurface.TOOL_WINDOW,
            presentations = mapOf(source.windowId to source, other.windowId to other),
        )
        val controller = RecordingController(ReadingOutcome.StateChanged(state), state)
        val host = RecordingHost()
        val engine = SurfaceCoordinatorEngine(controller, host)

        engine.toolWindowViewportChanged(context, locator, epoch(context))

        assertEquals(
            ReadingIntent.ToolWindowViewportChanged(context.windowId, locator),
            controller.intents.single(),
        )
        assertEquals(setOf(source, other), host.synchronized.single().presentations.toSet())
        assertEquals(context.windowId, host.synchronized.single().excludedWindowId)
    }

    fun testDocumentationViewportChangeIsForwardedWithoutReloadingItsPopup() {
        val context = SurfaceContext(project, editor = null, richRenderingAvailable = true)
        val source = presentation(ReadingSurface.DOCUMENTATION_POPUP).copy(windowId = context.windowId)
        val other = source.copy(windowId = WindowId("other-window"))
        val locator = ReadingLocator(SpineItemId("chapter"), 42)
        val state = applicationState(mapOf(source.windowId to source, other.windowId to other))
        val controller = RecordingController(ReadingOutcome.StateChanged(state), state)
        val host = RecordingHost()

        SurfaceCoordinatorEngine(controller, host).documentationViewportChanged(
            context,
            locator,
            epoch(context),
        )

        assertEquals(
            ReadingIntent.DocumentationViewportChanged(context.windowId, locator),
            controller.intents.single(),
        )
        assertEquals(setOf(source, other), host.synchronized.single().presentations.toSet())
        assertEquals(context.windowId, host.synchronized.single().excludedWindowId)
    }

    fun testSurfaceEpochInvalidatesLateGlobalAndPerWindowWork() {
        val tracker = SurfaceEpochTracker()
        val firstWindow = WindowId("first")
        val secondWindow = WindowId("second")
        val first = tracker.capture(firstWindow)
        val second = tracker.capture(secondWindow)

        tracker.invalidate(firstWindow)

        assertFalse(tracker.isCurrent(first))
        assertTrue(tracker.isGlobalCurrent(first))
        assertTrue(tracker.isCurrent(second))

        tracker.invalidateAll()

        assertFalse(tracker.isCurrent(second))
        assertTrue(tracker.isCurrent(tracker.capture(secondWindow)))
    }

    fun testPresentationBarrierRejectsHiddenAndSupersededSnapshots() {
        val barrier = SurfaceVisibilityBarrier()
        val shown = presentation(ReadingSurface.STATUS_BAR)
        val shownEpoch = barrier.capture(shown.windowId)
        val shownState = applicationState(mapOf(shown.windowId to shown))

        assertTrue(barrier.allowsPresentation(shownEpoch, shown, shownState))
        assertFalse(barrier.allowsPresentation(barrier.capture(WindowId("other-window")), shown, shownState))

        val superseded = shown.copy(slice = shown.slice.copy(plainText = "newer"))
        assertFalse(
            barrier.allowsPresentation(
                shownEpoch,
                shown,
                applicationState(mapOf(superseded.windowId to superseded)),
            ),
        )

        barrier.suppressAll()
        val hiddenEpoch = barrier.capture(shown.windowId)

        assertFalse(barrier.allowsPresentation(shownEpoch, shown, shownState))
        assertFalse(barrier.allowsPresentation(hiddenEpoch, shown, shownState))
        assertFalse(barrier.resumeExplicit(shownEpoch))

        val explicitlyShown = shown.copy(slice = shown.slice.copy(plainText = "explicitly shown"))
        val explicitlyShownState = applicationState(mapOf(explicitlyShown.windowId to explicitlyShown))

        assertTrue(barrier.resumeExplicit(hiddenEpoch))
        assertFalse(barrier.allowsPresentation(shownEpoch, shown, shownState))
        assertTrue(barrier.allowsPresentation(hiddenEpoch, explicitlyShown, explicitlyShownState))
    }

    fun testHideAllClearsVisualsBeforeTheModelOperationIsAllowedToRun() {
        val events = mutableListOf<String>()
        val queued = mutableListOf<() -> Unit>()
        val sequencer = SurfaceHideAllSequencer(
            invalidate = { events += "invalidate" },
            clearVisuals = { events += "clear" },
            enqueue = queued::add,
            hideModel = { events += "model" },
        )

        sequencer.request(applicationDeactivated = true)

        assertEquals(listOf("invalidate", "clear"), events)
        assertEquals(1, queued.size)

        queued += { events += "show" }
        queued.toList().forEach { it.invoke() }
        assertEquals(listOf("invalidate", "clear", "model", "show"), events)
    }

    fun testRepeatedBoundaryNavigationRunsOnlyForThePresentationThatQueuedIt() {
        val expected = presentation(ReadingSurface.COMPLETION_POPUP)
        val replacement = expected.copy(slice = expected.slice.copy(plainText = "replacement"))
        var current: WindowPresentation? = expected
        var navigations = 0
        val queuedNavigation = {
            navigateIfCurrentPresentation(
                expected = expected,
                current = { current },
            ) {
                navigations += 1
                current = replacement
            }
        }

        queuedNavigation()
        queuedNavigation()

        assertEquals("Repeated boundary keys advanced more than one model slice", 1, navigations)
        assertSame(replacement, current)
    }

    private fun epoch(context: SurfaceContext): SurfaceEpoch = SurfaceEpoch(0, context.windowId, 0)

    private fun applicationState(
        presentations: Map<WindowId, WindowPresentation>,
    ): ReadingApplicationState = ReadingApplicationState(
        books = emptyList(),
        session = null,
        tableOfContents = emptyList(),
        selectedSurface = ReadingSurface.STATUS_BAR,
        presentations = presentations,
    )

    private fun presentation(surface: ReadingSurface): WindowPresentation {
        val locator = ReadingLocator(SpineItemId("chapter"), 0)
        return WindowPresentation(
            windowId = WindowId("window"),
            requestedSurface = surface,
            actualSurface = surface,
            slice = ReadingSlice(locator, locator, "text", null, null, 0.0),
        )
    }

    private class RecordingController(
        private val outcome: ReadingOutcome,
        private val applicationState: ReadingApplicationState = ReadingApplicationState(
            books = emptyList(),
            session = null,
            tableOfContents = emptyList(),
            selectedSurface = ReadingSurface.DOCUMENTATION_POPUP,
            presentations = emptyMap(),
        ),
    ) : ReadingApplicationPort {
        val intents = mutableListOf<ReadingIntent>()

        override fun handle(intent: ReadingIntent): ReadingOutcome {
            intents += intent
            return outcome
        }

        override fun state(): ReadingApplicationState = applicationState

        override fun close() = Unit
    }

    private class RecordingHost : SurfacePresentationHost {
        val presented = mutableListOf<Pair<SurfaceContext, WindowPresentation>>()
        val synchronized = mutableListOf<Synchronization>()
        var hideAllCalls = 0

        override fun present(context: SurfaceContext, presentation: WindowPresentation, epoch: SurfaceEpoch) {
            presented += context to presentation
        }

        override fun synchronize(
            presentations: Collection<WindowPresentation>,
            excludedWindowId: WindowId?,
            epoch: SurfaceEpoch,
        ) {
            synchronized += Synchronization(presentations, excludedWindowId)
        }

        override fun hide(windowId: WindowId) = Unit

        override fun hideAll() {
            hideAllCalls += 1
        }
    }

    private data class Synchronization(
        val presentations: Collection<WindowPresentation>,
        val excludedWindowId: WindowId?,
    )
}
