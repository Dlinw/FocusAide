package com.dlin.focusaide.platform

import com.dlin.focusaide.application.ReadingApplicationState
import com.dlin.focusaide.application.ReadingIntent
import com.dlin.focusaide.application.ReadingOutcome
import com.dlin.focusaide.domain.ReadingSurface
import com.dlin.focusaide.platform.settings.FocusAideSettings
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import java.nio.file.Path
import kotlin.test.assertFailsWith

class ReadingApplicationServiceTest : BasePlatformTestCase() {
    fun testApplicationIsOpenedLazilyWithResolvedDataDirectoryAndClosedWithService() {
        val settings = FocusAideSettings().apply { dataDirectory = "/library" }
        val delegate = RecordingReadingApplication()
        var openedAt: Path? = null
        val service = ReadingApplicationService(settings) { path ->
            openedAt = path
            delegate
        }

        assertNull(openedAt)

        service.state()
        assertEquals(Path.of("/library"), openedAt)

        service.dispose()
        assertTrue(delegate.closed)
    }

    fun testDisposedServiceCannotReopenItsDelegate() {
        val settings = FocusAideSettings().apply { dataDirectory = "/library" }
        val delegate = RecordingReadingApplication()
        var openCount = 0
        val service = ReadingApplicationService(settings) {
            openCount += 1
            delegate
        }

        service.state()
        service.dispose()

        val outcome = service.handle(ReadingIntent.FlushProgress)
        assertTrue(outcome is ReadingOutcome.Rejected)
        assertEquals("service-disposed", (outcome as ReadingOutcome.Rejected).code)
        assertFailsWith<IllegalStateException> { service.state() }
        assertEquals(1, openCount)
    }

    fun testActiveDirectoryRedirectIsPersistedAfterHandle() {
        val requested = Path.of(System.getProperty("java.io.tmpdir"), "focusaide-requested")
        val redirected = Path.of(System.getProperty("java.io.tmpdir"), "focusaide-redirected")
        val settings = FocusAideSettings().apply { dataDirectory = requested.toString() }
        val delegate = RecordingReadingApplication(dataDirectory = requested)
        val service = ReadingApplicationService(settings) { delegate }

        service.state()
        delegate.dataDirectory = redirected
        service.handle(ReadingIntent.RefreshLibrary)

        assertEquals(redirected.toAbsolutePath().normalize(), settings.resolveDataDirectory().toAbsolutePath().normalize())
        service.dispose()
    }

    private class RecordingReadingApplication(
        var dataDirectory: Path = Path.of(""),
    ) : ReadingApplicationPort {
        var closed = false

        override fun handle(intent: ReadingIntent): ReadingOutcome = ReadingOutcome.StateChanged(state())

        override fun state(): ReadingApplicationState = ReadingApplicationState(
            books = emptyList(),
            session = null,
            tableOfContents = emptyList(),
            selectedSurface = ReadingSurface.DOCUMENTATION_POPUP,
            presentations = emptyMap(),
            dataDirectory = dataDirectory,
        )

        override fun close() {
            closed = true
        }
    }
}
