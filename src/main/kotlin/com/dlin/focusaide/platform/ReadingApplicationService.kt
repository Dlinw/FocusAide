package com.dlin.focusaide.platform

import com.dlin.focusaide.application.ReadingApplication
import com.dlin.focusaide.application.ReadingApplicationState
import com.dlin.focusaide.application.ReadingIntent
import com.dlin.focusaide.application.ReadingOutcome
import com.dlin.focusaide.platform.settings.FocusAideSettings
import com.intellij.openapi.Disposable
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import java.nio.file.Path
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

interface ReadingApplicationPort : AutoCloseable {
    fun handle(intent: ReadingIntent): ReadingOutcome
    fun state(): ReadingApplicationState
}

private class CoreReadingApplicationPort(
    private val delegate: ReadingApplication,
) : ReadingApplicationPort {
    override fun handle(intent: ReadingIntent): ReadingOutcome = delegate.handle(intent)

    override fun state(): ReadingApplicationState = delegate.state()

    override fun close() = delegate.close()
}

@Service(Service.Level.APP)
class ReadingApplicationService internal constructor(
    private val settings: FocusAideSettings,
    private val opener: (Path) -> ReadingApplicationPort,
) : ReadingApplicationPort, Disposable {
    constructor() : this(service<FocusAideSettings>())

    private constructor(settings: FocusAideSettings) : this(
        settings = settings,
        opener = { dataDirectory ->
            CoreReadingApplicationPort(
                ReadingApplication.open(
                    dataDirectory,
                    allowCreateWhenMissing = settings.dataDirectory.isBlank(),
                ),
            )
        },
    )

    @Volatile
    private var delegate: ReadingApplicationPort? = null
    @Volatile
    private var latestState: ReadingApplicationState? = null
    private val lifecycleLock = ReentrantReadWriteLock(true)

    @Volatile
    internal var isDisposed: Boolean = false
        private set

    override fun handle(intent: ReadingIntent): ReadingOutcome = lifecycleLock.read {
        if (isDisposed) {
            return@read ReadingOutcome.Rejected(
                code = "service-disposed",
                message = "FocusAide is shutting down",
            )
        }
        val active = application()
        try {
            active.handle(intent)
        } finally {
            captureState(active)
        }
    }

    override fun state(): ReadingApplicationState = lifecycleLock.read {
        check(!isDisposed) { "ReadingApplicationService has been disposed" }
        application().let { active ->
            active.state().also(::recordState)
        }
    }

    internal fun stateSnapshot(): ReadingApplicationState? = latestState

    override fun close() = dispose()

    override fun dispose() {
        lifecycleLock.write {
            if (isDisposed) return@write
            isDisposed = true
            try {
                delegate?.close()
            } finally {
                delegate = null
            }
        }
    }

    private fun application(): ReadingApplicationPort = delegate ?: synchronized(this) {
        check(!isDisposed) { "ReadingApplicationService has been disposed" }
        delegate ?: opener(settings.resolveDataDirectory()).also { opened ->
            delegate = opened
            captureState(opened)
        }
    }

    private fun captureState(active: ReadingApplicationPort) {
        runCatching(active::state).getOrNull()?.let(::recordState)
    }

    private fun recordState(state: ReadingApplicationState) {
        latestState = state
        val activeDirectory = state.dataDirectory
            .takeIf { it.toString().isNotBlank() }
            ?.toAbsolutePath()
            ?.normalize()
            ?: return
        val configuredDirectory = runCatching {
            settings.resolveDataDirectory().toAbsolutePath().normalize()
        }.getOrNull()
        if (configuredDirectory != activeDirectory) {
            settings.dataDirectory = activeDirectory.toString()
        }
    }
}
