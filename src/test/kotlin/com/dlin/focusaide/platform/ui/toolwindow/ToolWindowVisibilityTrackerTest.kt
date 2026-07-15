package com.dlin.focusaide.platform.ui.toolwindow

import com.intellij.testFramework.fixtures.BasePlatformTestCase

class ToolWindowVisibilityTrackerTest : BasePlatformTestCase() {
    fun testAlreadyVisibleToolWindowRequestsContentWhenItsViewIsInitialized() {
        val events = mutableListOf<String>()
        val tracker = ToolWindowVisibilityTracker(
            onShown = { events += "shown" },
            onHidden = { events += "hidden" },
        )

        tracker.update(isVisible = true)
        tracker.update(isVisible = true)
        tracker.update(isVisible = false)

        assertEquals(listOf("shown", "hidden"), events)
    }

    fun testHiddenToolWindowDoesNotRequestContentUntilTheUserShowsIt() {
        val events = mutableListOf<String>()
        val tracker = ToolWindowVisibilityTracker(
            onShown = { events += "shown" },
            onHidden = { events += "hidden" },
        )

        tracker.update(isVisible = false)
        assertTrue(events.isEmpty())

        tracker.update(isVisible = true)
        assertEquals(listOf("shown"), events)
    }
}
