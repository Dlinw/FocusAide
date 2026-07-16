package com.dlin.focusaide.application

import com.dlin.focusaide.domain.ImportResult
import com.dlin.focusaide.domain.CancellationProbe
import com.dlin.focusaide.domain.ReadingLocator
import com.dlin.focusaide.domain.ReadingSurface
import com.dlin.focusaide.domain.SpineItemId
import com.dlin.focusaide.library.LibraryProcessLocks
import com.dlin.focusaide.platform.ui.toolwindow.locatorAtViewport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.sql.DriverManager
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class ReadingApplicationTest {
    @Test
    fun richPageNavigationCrossesChapterBoundariesAtTheCorrectEdge() {
        val dataDirectory = temporaryFolder.newFolder("chapter-navigation-library").toPath()
        val epub = createMinimalEpub(temporaryFolder.newFile("chapter-navigation.epub").toPath())
        val windowId = WindowId("chapter-navigation-window")

        ReadingApplication.open(dataDirectory).use { application ->
            val imported = (
                application.handle(ReadingIntent.ImportBooks(listOf(epub))) as ReadingOutcome.ImportCompleted
                ).results.single() as ImportResult.Imported
            application.handle(ReadingIntent.SelectBook(imported.book.id))
            application.handle(
                ReadingIntent.Show(
                    windowId,
                    ReadingSurface.DOCUMENTATION_POPUP,
                    SurfaceCapabilities(editorAvailable = true, richRenderingAvailable = true),
                ),
            )

            val nextChapter = application.handle(
                ReadingIntent.Navigate(windowId, NavigationDirection.NEXT),
            ) as ReadingOutcome.Presented
            assertEquals(SpineItemId("chapter-2"), nextChapter.presentation.slice.startInclusive.spineItemId)
            assertEquals(0L, application.state().session?.locator?.normalizedCodePointOffset)

            val previousPageAcrossBoundary = application.handle(
                ReadingIntent.Navigate(windowId, NavigationDirection.PREVIOUS),
            ) as ReadingOutcome.Presented
            assertEquals(
                SpineItemId("chapter-1"),
                previousPageAcrossBoundary.presentation.slice.startInclusive.spineItemId,
            )
            assertTrue(previousPageAcrossBoundary.presentation.slice.initialViewportFraction > 0.9)

        }
    }

    @Test
    fun previousCompletionSliceReopensAtItsBottomForContinuousPageUpReading() {
        val dataDirectory = temporaryFolder.newFolder("completion-page-up-library").toPath()
        val firstChapter = (1..240).joinToString(" ") { index -> "Readable segment $index." }
        val epub = createMinimalEpub(
            temporaryFolder.newFile("completion-page-up.epub").toPath(),
            firstChapter = firstChapter,
        )
        val windowId = WindowId("completion-page-up-window")

        ReadingApplication.open(dataDirectory).use { application ->
            val imported = (
                application.handle(ReadingIntent.ImportBooks(listOf(epub))) as ReadingOutcome.ImportCompleted
                ).results.single() as ImportResult.Imported
            application.handle(ReadingIntent.SelectBook(imported.book.id))
            application.handle(
                ReadingIntent.Show(
                    windowId,
                    ReadingSurface.COMPLETION_POPUP,
                    SurfaceCapabilities(editorAvailable = true, richRenderingAvailable = true),
                ),
            )

            val nextSlice = application.handle(
                ReadingIntent.Navigate(windowId, NavigationDirection.NEXT),
            ) as ReadingOutcome.Presented
            assertEquals(SpineItemId("chapter-1"), nextSlice.presentation.slice.startInclusive.spineItemId)

            val previousSlice = application.handle(
                ReadingIntent.Navigate(windowId, NavigationDirection.PREVIOUS),
            ) as ReadingOutcome.Presented
            assertEquals(SpineItemId("chapter-1"), previousSlice.presentation.slice.startInclusive.spineItemId)
            assertTrue(
                "Previous Completion content reopened at its top instead of continuing upward from the bottom",
                previousSlice.presentation.slice.initialViewportFraction > 0.9,
            )
        }
    }

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun readerImportsAnEpubAdvancesHidesAndResumesFromSavedProgress() {
        val dataDirectory = temporaryFolder.newFolder("library").toPath()
        val epub = createMinimalEpub(temporaryFolder.newFile("kotlin-guide.epub").toPath())
        val windowId = WindowId("test-window")

        ReadingApplication.open(dataDirectory).use { application ->
            val importOutcome = application.handle(ReadingIntent.ImportBooks(listOf(epub)))
                as ReadingOutcome.ImportCompleted
            val result = importOutcome.results.single()
            val imported = result as ImportResult.Imported
            application.handle(ReadingIntent.SelectBook(imported.book.id))

            val first = application.handle(
                ReadingIntent.Show(
                    windowId = windowId,
                    requestedSurface = ReadingSurface.STATUS_BAR,
                    capabilities = SurfaceCapabilities(editorAvailable = true, richRenderingAvailable = true),
                ),
            ) as ReadingOutcome.Presented
            assertEquals("First chapter.", first.presentation.slice.plainText)
            assertTrue(application.state().presentations.containsKey(windowId))

            val second = application.handle(
                ReadingIntent.Navigate(windowId, NavigationDirection.NEXT),
            ) as ReadingOutcome.Presented
            assertEquals("Second chapter.", second.presentation.slice.plainText)
            assertEquals(
                ReadingLocator(spineItemId = SpineItemId("chapter-2"), normalizedCodePointOffset = 0),
                application.state().session?.locator,
            )

            application.handle(ReadingIntent.HideAll)
            assertFalse(application.state().presentations.containsKey(windowId))
        }

        ReadingApplication.open(dataDirectory).use { restored ->
            assertTrue(restored.state().presentations.isEmpty())
            val resumed = restored.handle(
                ReadingIntent.Show(
                    windowId = windowId,
                    requestedSurface = ReadingSurface.STATUS_BAR,
                    capabilities = SurfaceCapabilities(editorAvailable = true, richRenderingAvailable = true),
                ),
            ) as ReadingOutcome.Presented
            assertEquals("Second chapter.", resumed.presentation.slice.plainText)
            assertEquals(
                ReadingLocator(spineItemId = SpineItemId("chapter-2"), normalizedCodePointOffset = 0),
                restored.state().session?.locator,
            )
        }
    }

    @Test
    fun readerUsesThePublicationTableOfContentsAndResumesFromAChapterJump() {
        val dataDirectory = temporaryFolder.newFolder("toc-library").toPath()
        val epub = createMinimalEpub(temporaryFolder.newFile("toc-guide.epub").toPath())
        val windowId = WindowId("tool-window")

        ReadingApplication.open(dataDirectory).use { application ->
            val imported = (
                application.handle(ReadingIntent.ImportBooks(listOf(epub)))
                    as ReadingOutcome.ImportCompleted
                ).results.single() as ImportResult.Imported
            application.handle(ReadingIntent.SelectBook(imported.book.id))

            assertEquals(listOf("First", "Second"), application.state().tableOfContents.map { it.title })

            application.handle(
                ReadingIntent.Show(
                    windowId = windowId,
                    requestedSurface = ReadingSurface.TOOL_WINDOW,
                    capabilities = SurfaceCapabilities(editorAvailable = false, richRenderingAvailable = true),
                ),
            )
            val jumped = application.handle(
                ReadingIntent.JumpTo(windowId, SpineItemId("chapter-2")),
            ) as ReadingOutcome.Presented

            assertEquals("Second chapter.", jumped.presentation.slice.plainText)
            assertEquals(
                ReadingLocator(SpineItemId("chapter-2"), normalizedCodePointOffset = 0),
                application.state().session?.locator,
            )
        }

        ReadingApplication.open(dataDirectory).use { restored ->
            assertEquals(
                ReadingLocator(SpineItemId("chapter-2"), normalizedCodePointOffset = 0),
                restored.state().session?.locator,
            )
            assertTrue(restored.state().presentations.isEmpty())
        }
    }

    @Test
    fun internalEpubFragmentJumpsToItsStableTextOffset() {
        val dataDirectory = temporaryFolder.newFolder("fragment-library").toPath()
        val epub = createMinimalEpub(
            temporaryFolder.newFile("fragment-guide.epub").toPath(),
            secondChapter = "Before the target. <span id=\"details\">Details begin here.</span>",
        )
        val windowId = WindowId("fragment-window")

        ReadingApplication.open(dataDirectory).use { application ->
            val imported = (
                application.handle(ReadingIntent.ImportBooks(listOf(epub))) as ReadingOutcome.ImportCompleted
                ).results.single() as ImportResult.Imported
            application.handle(ReadingIntent.SelectBook(imported.book.id))
            application.handle(
                ReadingIntent.Show(
                    windowId,
                    ReadingSurface.STATUS_BAR,
                    SurfaceCapabilities(editorAvailable = false, richRenderingAvailable = false),
                ),
            )

            val jumped = application.handle(
                ReadingIntent.JumpTo(windowId, SpineItemId("chapter-2"), fragment = "details"),
            ) as ReadingOutcome.Presented

            assertTrue(application.state().session!!.locator.normalizedCodePointOffset > 0)
            assertTrue(jumped.presentation.slice.plainText.startsWith("Details begin here."))
        }
    }

    @Test
    fun previousReturnsToTheBoundaryOfTheSliceThatWasActuallyPresented() {
        val dataDirectory = temporaryFolder.newFolder("previous-boundary-library").toPath()
        val text = temporaryFolder.newFile("boundary.txt").toPath()
        Files.writeString(
            text,
            (1..120).joinToString(" ") { index -> "term${index.toString().padStart(index % 5 + 1, '0')}" },
        )
        val windowId = WindowId("boundary-window")

        ReadingApplication.open(dataDirectory).use { application ->
            val imported = (
                application.handle(ReadingIntent.ImportBooks(listOf(text))) as ReadingOutcome.ImportCompleted
                ).results.single() as ImportResult.Imported
            application.handle(ReadingIntent.SelectBook(imported.book.id))
            application.handle(
                ReadingIntent.Show(
                    windowId,
                    ReadingSurface.STATUS_BAR,
                    SurfaceCapabilities(editorAvailable = false, richRenderingAvailable = false),
                ),
            )
            val second = application.handle(
                ReadingIntent.Navigate(windowId, NavigationDirection.NEXT),
            ) as ReadingOutcome.Presented
            application.handle(ReadingIntent.Navigate(windowId, NavigationDirection.NEXT))

            val previous = application.handle(
                ReadingIntent.Navigate(windowId, NavigationDirection.PREVIOUS),
            ) as ReadingOutcome.Presented

            assertEquals(second.presentation.slice.startInclusive, previous.presentation.slice.startInclusive)
            assertEquals(second.presentation.slice.plainText, previous.presentation.slice.plainText)
        }
    }

    @Test
    fun compactSurfaceNavigationContinuesAfterTheTextThatActuallyFit() {
        val dataDirectory = temporaryFolder.newFolder("visible-slice-library").toPath()
        val text = temporaryFolder.newFile("visible-slice.txt").toPath()
        Files.writeString(text, (1..100).joinToString(" ") { "token$it" })
        val windowId = WindowId("visible-slice-window")

        ReadingApplication.open(dataDirectory).use { application ->
            val imported = (
                application.handle(ReadingIntent.ImportBooks(listOf(text))) as ReadingOutcome.ImportCompleted
                ).results.single() as ImportResult.Imported
            application.handle(ReadingIntent.SelectBook(imported.book.id))
            val shown = application.handle(
                ReadingIntent.Show(
                    windowId,
                    ReadingSurface.COMMENT_INLAY,
                    SurfaceCapabilities(editorAvailable = true, richRenderingAvailable = false),
                ),
            ) as ReadingOutcome.Presented
            val visibleCodePoints = 24
            application.handle(ReadingIntent.LimitVisibleSlice(windowId, visibleCodePoints))

            val next = application.handle(
                ReadingIntent.Navigate(windowId, NavigationDirection.NEXT),
            ) as ReadingOutcome.Presented

            assertEquals(
                shown.presentation.slice.startInclusive.normalizedCodePointOffset + visibleCodePoints,
                next.presentation.slice.startInclusive.normalizedCodePointOffset,
            )
        }
    }

    @Test
    fun readerMigratesTheActiveLibraryOnlyAfterTheCopyIsValidated() {
        val sourceDirectory = temporaryFolder.newFolder("source-library").toPath()
        val targetDirectory = temporaryFolder.root.toPath().resolve("migrated-library")
        val epub = createMinimalEpub(temporaryFolder.newFile("migration-guide.epub").toPath())
        val windowId = WindowId("migration-window")

        ReadingApplication.open(sourceDirectory).use { application ->
            val imported = (
                application.handle(ReadingIntent.ImportBooks(listOf(epub)))
                    as ReadingOutcome.ImportCompleted
                ).results.single() as ImportResult.Imported
            application.handle(ReadingIntent.SelectBook(imported.book.id))
            application.handle(
                ReadingIntent.Show(
                    windowId = windowId,
                    requestedSurface = ReadingSurface.STATUS_BAR,
                    capabilities = SurfaceCapabilities(editorAvailable = false, richRenderingAvailable = false),
                ),
            )
            application.handle(ReadingIntent.Navigate(windowId, NavigationDirection.NEXT))

            val migration = application.handle(ReadingIntent.MigrateDataDirectory(targetDirectory))
                as ReadingOutcome.DataDirectoryMigrated

            assertEquals(targetDirectory.toAbsolutePath().normalize(), migration.activeDirectory)
            assertEquals(targetDirectory.toAbsolutePath().normalize(), application.state().dataDirectory)
            assertFalse(Files.exists(sourceDirectory))
            assertTrue(Files.isRegularFile(targetDirectory.resolve("library.db")))
            assertTrue(application.state().presentations.isEmpty())
        }

        ReadingApplication.open(targetDirectory).use { restored ->
            val resumed = restored.handle(
                ReadingIntent.Show(
                    windowId = windowId,
                    requestedSurface = ReadingSurface.STATUS_BAR,
                    capabilities = SurfaceCapabilities(editorAvailable = false, richRenderingAvailable = false),
                ),
            ) as ReadingOutcome.Presented
            assertEquals("Second chapter.", resumed.presentation.slice.plainText)
        }
    }

    @Test
    fun firstRunCanUseAnExistingEmptyDataDirectory() {
        val unopenedDefaultDirectory = temporaryFolder.root.toPath().resolve("unopened-default-library")
        val selectedDirectory = temporaryFolder.newFolder("selected-empty-library").toPath()

        ReadingApplication.open(unopenedDefaultDirectory).use { application ->
            val migration = application.handle(ReadingIntent.MigrateDataDirectory(selectedDirectory))
                as ReadingOutcome.DataDirectoryMigrated

            assertEquals(selectedDirectory.toAbsolutePath().normalize(), migration.activeDirectory)
            assertEquals(selectedDirectory.toAbsolutePath().normalize(), application.state().dataDirectory)
            assertFalse(Files.exists(unopenedDefaultDirectory))
        }
    }

    @Test
    fun firstRunReportsAConflictForAnExistingLibrarySoTheUserCanChooseItExplicitly() {
        val unopenedDefaultDirectory = temporaryFolder.root.toPath().resolve("unopened-conflict-default")
        val existingDirectory = temporaryFolder.newFolder("existing-first-run-library").toPath()
        val epub = createMinimalEpub(temporaryFolder.newFile("existing-first-run.epub").toPath())
        ReadingApplication.open(existingDirectory).use { existing ->
            existing.handle(ReadingIntent.ImportBooks(listOf(epub)))
        }

        ReadingApplication.open(unopenedDefaultDirectory).use { application ->
            val outcome = application.handle(ReadingIntent.MigrateDataDirectory(existingDirectory))

            assertTrue(outcome is ReadingOutcome.DataDirectoryConflict)
            assertEquals(unopenedDefaultDirectory.toAbsolutePath().normalize(), application.state().dataDirectory)
            assertFalse(Files.exists(unopenedDefaultDirectory))
            assertTrue(Files.isRegularFile(existingDirectory.resolve("library.db")))
        }
    }

    @Test
    fun configuredMissingDirectoryPausesLibraryAccessWithoutRecreatingIt() {
        val configuredDirectory = temporaryFolder.root.toPath().resolve("offline-custom-library")
        val epub = createMinimalEpub(temporaryFolder.newFile("offline-import.epub").toPath())

        ReadingApplication.open(configuredDirectory, allowCreateWhenMissing = false).use { application ->
            assertFalse(application.state().libraryAvailable)

            val outcome = application.handle(ReadingIntent.ImportBooks(listOf(epub)))

            assertTrue(outcome is ReadingOutcome.Rejected)
            assertEquals("library-unavailable", (outcome as ReadingOutcome.Rejected).code)
            assertFalse(Files.exists(configuredDirectory))
            assertEquals(configuredDirectory.toAbsolutePath().normalize(), application.state().dataDirectory)
        }
    }

    @Test
    fun configuredStalePathRecoversWhenItsMigrationTargetBecomesAvailable() {
        val root = temporaryFolder.root.toPath()
        val staleDirectory = root.resolve("stale-custom-library")
        val activeDirectory = root.resolve("active-custom-library")
        val epub = createMinimalEpub(temporaryFolder.newFile("redirect-recovery.epub").toPath())
        writeMigrationRedirect(staleDirectory, activeDirectory)

        ReadingApplication.open(staleDirectory, allowCreateWhenMissing = false).use { application ->
            assertFalse(application.state().libraryAvailable)
            ReadingApplication.open(activeDirectory).use { active ->
                val imported = (
                    active.handle(ReadingIntent.ImportBooks(listOf(epub))) as ReadingOutcome.ImportCompleted
                    ).results.single() as ImportResult.Imported
                active.handle(ReadingIntent.SelectBook(imported.book.id))
            }

            application.handle(ReadingIntent.RefreshLibrary)

            assertTrue(application.state().libraryAvailable)
            assertEquals(activeDirectory.toAbsolutePath().normalize(), application.state().dataDirectory)
            assertEquals(listOf("Kotlin Guide"), application.state().books.map { it.title })
        }
    }

    @Test
    fun startupFollowsAValidatedChainOfCompletedDataDirectoryMigrations() {
        val root = temporaryFolder.root.toPath()
        val firstDirectory = root.resolve("first-library")
        val secondDirectory = root.resolve("second-library")
        val activeDirectory = root.resolve("active-library")
        val epub = createMinimalEpub(temporaryFolder.newFile("redirect-chain.epub").toPath())
        ReadingApplication.open(activeDirectory).use { active ->
            active.handle(ReadingIntent.ImportBooks(listOf(epub)))
        }
        writeMigrationRedirect(firstDirectory, secondDirectory)
        writeMigrationRedirect(secondDirectory, activeDirectory)

        ReadingApplication.open(firstDirectory, allowCreateWhenMissing = false).use { restored ->
            assertTrue(restored.state().libraryAvailable)
            assertEquals(activeDirectory.toAbsolutePath().normalize(), restored.state().dataDirectory)
            assertEquals(listOf("Kotlin Guide"), restored.state().books.map { it.title })
        }
    }

    @Test
    fun startupRejectsCyclicOrUnreasonablyLongMigrationRedirects() {
        val root = temporaryFolder.root.toPath()
        val cycleStart = root.resolve("cycle-start")
        val cycleEnd = root.resolve("cycle-end")
        writeMigrationRedirect(cycleStart, cycleEnd)
        writeMigrationRedirect(cycleEnd, cycleStart)
        ReadingApplication.open(cycleStart, allowCreateWhenMissing = false).use { cycle ->
            assertFalse(cycle.state().libraryAvailable)
            assertEquals(cycleStart.toAbsolutePath().normalize(), cycle.state().dataDirectory)
        }

        val redirects = (0..9).map { root.resolve("redirect-$it") }
        redirects.zipWithNext().forEach { (source, target) -> writeMigrationRedirect(source, target) }
        val epub = createMinimalEpub(temporaryFolder.newFile("long-redirect.epub").toPath())
        ReadingApplication.open(redirects.last()).use { active ->
            active.handle(ReadingIntent.ImportBooks(listOf(epub)))
        }
        ReadingApplication.open(redirects.first(), allowCreateWhenMissing = false).use { excessive ->
            assertFalse(excessive.state().libraryAvailable)
            assertEquals(redirects.first().toAbsolutePath().normalize(), excessive.state().dataDirectory)
        }
    }

    @Test
    fun unsavedViewportProgressSurvivesATemporarilyMissingCustomDirectory() {
        val root = temporaryFolder.root.toPath()
        val dataDirectory = root.resolve("removable-library")
        val detachedDirectory = root.resolve("temporarily-detached-library")
        val epub = createMinimalEpub(temporaryFolder.newFile("pending-progress.epub").toPath())
        val windowId = WindowId("pending-progress-window")
        val pendingLocator = ReadingLocator(SpineItemId("chapter-2"), normalizedCodePointOffset = 0)

        ReadingApplication.open(dataDirectory).use { application ->
            val imported = (
                application.handle(ReadingIntent.ImportBooks(listOf(epub))) as ReadingOutcome.ImportCompleted
                ).results.single() as ImportResult.Imported
            application.handle(ReadingIntent.SelectBook(imported.book.id))
            application.handle(
                ReadingIntent.Show(
                    windowId,
                    ReadingSurface.TOOL_WINDOW,
                    SurfaceCapabilities(editorAvailable = false, richRenderingAvailable = true),
                ),
            )
            application.handle(ReadingIntent.ToolWindowViewportChanged(windowId, pendingLocator))

            Files.move(dataDirectory, detachedDirectory)
            application.handle(ReadingIntent.RefreshLibrary)
            assertFalse(application.state().libraryAvailable)

            Files.move(detachedDirectory, dataDirectory)
            application.handle(ReadingIntent.RefreshLibrary)

            assertTrue(application.state().libraryAvailable)
            assertEquals(pendingLocator, application.state().session?.locator)
        }

        ReadingApplication.open(dataDirectory, allowCreateWhenMissing = false).use { restored ->
            assertEquals(pendingLocator, restored.state().session?.locator)
        }
    }

    @Test
    fun migrationReopensARestoredCustomDirectoryInsteadOfReplacingItWithAnEmptyLibrary() {
        val root = temporaryFolder.root.toPath()
        val sourceDirectory = root.resolve("restored-migration-source")
        val detachedDirectory = root.resolve("detached-migration-source")
        val targetDirectory = root.resolve("restored-migration-target")
        val epub = createMinimalEpub(temporaryFolder.newFile("restored-migration.epub").toPath())

        ReadingApplication.open(sourceDirectory).use { application ->
            application.handle(ReadingIntent.ImportBooks(listOf(epub)))
            Files.move(sourceDirectory, detachedDirectory)
            application.handle(ReadingIntent.RefreshLibrary)
            assertFalse(application.state().libraryAvailable)

            Files.move(detachedDirectory, sourceDirectory)
            val outcome = application.handle(ReadingIntent.MigrateDataDirectory(targetDirectory))

            assertTrue(outcome is ReadingOutcome.DataDirectoryMigrated)
            assertTrue(application.state().libraryAvailable)
            assertEquals(listOf("Kotlin Guide"), application.state().books.map { it.title })
            assertEquals(targetDirectory.toAbsolutePath().normalize(), application.state().dataDirectory)
            assertFalse(Files.exists(sourceDirectory))
        }

        ReadingApplication.open(targetDirectory, allowCreateWhenMissing = false).use { restored ->
            assertEquals(listOf("Kotlin Guide"), restored.state().books.map { it.title })
        }
    }

    @Test
    fun committedMigrationKeepsTheTargetAuthoritativeAndReleasesAFailedActivationCandidate() {
        val root = temporaryFolder.root.toPath()
        val sourceDirectory = root.resolve("activation-failure-source")
        val targetDirectory = root.resolve("activation-failure-target")
        val epub = createMinimalEpub(temporaryFolder.newFile("activation-failure.epub").toPath())

        ReadingApplication.open(sourceDirectory).use { application ->
            val imported = (
                application.handle(ReadingIntent.ImportBooks(listOf(epub))) as ReadingOutcome.ImportCompleted
                ).results.single() as ImportResult.Imported
            application.handle(ReadingIntent.SelectBook(imported.book.id))
            DriverManager.getConnection("jdbc:sqlite:${sourceDirectory.resolve("library.db").toAbsolutePath()}").use { database ->
                database.prepareStatement(
                    """
                    INSERT INTO progress(
                        book_id, spine_item_id, normalized_code_point_offset, locator_version, updated_at
                    ) VALUES (?, ?, ?, ?, ?)
                    """.trimIndent(),
                ).use { statement ->
                    statement.setString(1, imported.book.id.value)
                    statement.setString(2, "chapter-1")
                    statement.setLong(3, -1)
                    statement.setInt(4, 1)
                    statement.setLong(5, 1)
                    statement.executeUpdate()
                }
            }

            val outcome = application.handle(ReadingIntent.MigrateDataDirectory(targetDirectory))

            assertTrue(outcome is ReadingOutcome.DataDirectoryMigrated)
            assertFalse(application.state().libraryAvailable)
            assertEquals(targetDirectory.toAbsolutePath().normalize(), application.state().dataDirectory)
            assertFalse(Files.exists(sourceDirectory))
            LibraryProcessLocks.tryAcquireExclusive(targetDirectory).use { lease ->
                assertTrue("A failed target activation leaked its process lease", lease != null)
            }
        }
    }

    @Test
    fun closeReleasesTheLibraryLeaseEvenWhenPendingProgressCannotBeFlushed() {
        val dataDirectory = temporaryFolder.root.toPath().resolve("failing-close-library")
        val epub = createMinimalEpub(temporaryFolder.newFile("failing-close.epub").toPath())
        val windowId = WindowId("failing-close-window")
        val application = ReadingApplication.open(dataDirectory)
        var blocker: java.sql.Connection? = null
        try {
            val imported = (
                application.handle(ReadingIntent.ImportBooks(listOf(epub))) as ReadingOutcome.ImportCompleted
                ).results.single() as ImportResult.Imported
            application.handle(ReadingIntent.SelectBook(imported.book.id))
            application.handle(
                ReadingIntent.Show(
                    windowId,
                    ReadingSurface.TOOL_WINDOW,
                    SurfaceCapabilities(editorAvailable = false, richRenderingAvailable = true),
                ),
            )
            application.handle(
                ReadingIntent.ToolWindowViewportChanged(
                    windowId,
                    ReadingLocator(SpineItemId("chapter-2"), normalizedCodePointOffset = 0),
                ),
            )
            val writeBlocker = DriverManager.getConnection(
                "jdbc:sqlite:${dataDirectory.resolve("library.db").toAbsolutePath()}",
            )
            blocker = writeBlocker
            writeBlocker.createStatement().use { statement ->
                statement.execute("PRAGMA busy_timeout = 0")
                statement.execute("BEGIN IMMEDIATE")
            }

            val closeFailure = runCatching { application.close() }.exceptionOrNull()

            assertTrue("The blocked progress write should fail", closeFailure != null)
            LibraryProcessLocks.tryAcquireExclusive(dataDirectory).use { lease ->
                assertTrue("ReadingApplication.close leaked its process lease", lease != null)
            }
        } finally {
            runCatching { blocker?.rollback() }
            blocker?.close()
            runCatching { application.close() }
        }
    }

    @Test
    fun richSurfacesPreserveSupportedMarkupInLongEpubChapters() {
        val dataDirectory = temporaryFolder.newFolder("long-rich-library").toPath()
        val longBody = "<h1>Long chapter heading</h1><pre><code>val answer = 42</code></pre>" +
            "<p>${"formatted text ".repeat(2_000)}</p>"
        val epub = createMinimalEpub(
            temporaryFolder.newFile("long-rich.epub").toPath(),
            firstChapter = longBody,
        )

        ReadingApplication.open(dataDirectory).use { application ->
            val imported = (
                application.handle(ReadingIntent.ImportBooks(listOf(epub))) as ReadingOutcome.ImportCompleted
                ).results.single() as ImportResult.Imported
            application.handle(ReadingIntent.SelectBook(imported.book.id))

            listOf(ReadingSurface.TOOL_WINDOW, ReadingSurface.DOCUMENTATION_POPUP).forEach { surface ->
                val shown = application.handle(
                    ReadingIntent.Show(
                        windowId = WindowId("long-rich-${surface.name}"),
                        requestedSurface = surface,
                        capabilities = SurfaceCapabilities(editorAvailable = true, richRenderingAvailable = true),
                    ),
                ) as ReadingOutcome.Presented

                val html = shown.presentation.slice.richHtml?.value.orEmpty()
                assertTrue(html.contains("<h1>Long chapter heading</h1>"))
                assertTrue(html.contains("<pre><code>val answer = 42</code></pre>"))
            }
        }
    }

    @Test
    fun switchingEveryDisplayModeKeepsTheExactReadingLocator() {
        val dataDirectory = temporaryFolder.newFolder("surface-switch-library").toPath()
        val epub = createMinimalEpub(temporaryFolder.newFile("surface-switch.epub").toPath())
        val windowId = WindowId("surface-switch-window")

        ReadingApplication.open(dataDirectory).use { application ->
            val imported = (
                application.handle(ReadingIntent.ImportBooks(listOf(epub))) as ReadingOutcome.ImportCompleted
                ).results.single() as ImportResult.Imported
            application.handle(ReadingIntent.SelectBook(imported.book.id))
            val locator = requireNotNull(application.state().session).locator

            ReadingSurface.entries.forEach { surface ->
                val shown = application.handle(
                    ReadingIntent.Show(
                        windowId = windowId,
                        requestedSurface = surface,
                        capabilities = SurfaceCapabilities(editorAvailable = true, richRenderingAvailable = true),
                    ),
                ) as ReadingOutcome.Presented

                assertEquals(surface, shown.presentation.actualSurface)
                assertEquals(locator, shown.presentation.slice.startInclusive)
                assertEquals(locator, application.state().session?.locator)
                assertEquals(surface, application.state().selectedSurface)
            }
        }
    }

    @Test
    fun documentationViewportProgressIsSavedImmediatelyAndRestoredWithinTheChapter() {
        val dataDirectory = temporaryFolder.newFolder("documentation-progress-library").toPath()
        val epub = createMinimalEpub(
            temporaryFolder.newFile("documentation-progress.epub").toPath(),
            firstChapter = "<p>${"documentation content ".repeat(1_000)}</p>",
        )
        val windowId = WindowId("documentation-progress-window")

        ReadingApplication.open(dataDirectory).use { application ->
            val imported = (
                application.handle(ReadingIntent.ImportBooks(listOf(epub))) as ReadingOutcome.ImportCompleted
                ).results.single() as ImportResult.Imported
            application.handle(ReadingIntent.SelectBook(imported.book.id))
            val shown = application.handle(
                ReadingIntent.Show(
                    windowId,
                    ReadingSurface.DOCUMENTATION_POPUP,
                    SurfaceCapabilities(editorAvailable = true, richRenderingAvailable = true),
                ),
            ) as ReadingOutcome.Presented
            val locator = ReadingLocator(SpineItemId("chapter-1"), 2_000)

            val wrongSurface = application.handle(ReadingIntent.ToolWindowViewportChanged(windowId, locator))
                as ReadingOutcome.Rejected
            assertEquals("wrong-surface", wrongSurface.code)

            val updated = application.handle(ReadingIntent.DocumentationViewportChanged(windowId, locator))

            assertTrue(updated is ReadingOutcome.StateChanged)
            assertEquals(locator, application.state().session?.locator)
            assertSame(
                "The source popup must keep its presentation token until it closes",
                shown.presentation,
                application.state().presentations[windowId],
            )
            DriverManager.getConnection(
                "jdbc:sqlite:${dataDirectory.resolve("library.db").toAbsolutePath()}",
            ).use { connection ->
                connection.prepareStatement(
                    "SELECT spine_item_id, normalized_code_point_offset FROM progress WHERE book_id = ?",
                ).use { statement ->
                    statement.setString(1, imported.book.id.value)
                    statement.executeQuery().use { result ->
                        assertTrue(result.next())
                        assertEquals(locator.spineItemId.value, result.getString("spine_item_id"))
                        assertEquals(locator.normalizedCodePointOffset, result.getLong("normalized_code_point_offset"))
                    }
                }
            }

            application.handle(ReadingIntent.HideAll)
            val resumed = application.handle(
                ReadingIntent.Show(
                    windowId,
                    ReadingSurface.DOCUMENTATION_POPUP,
                    SurfaceCapabilities(editorAvailable = true, richRenderingAvailable = true),
                ),
            ) as ReadingOutcome.Presented
            val expectedFraction = locator.normalizedCodePointOffset.toDouble() /
                resumed.presentation.slice.endExclusive.normalizedCodePointOffset
            assertEquals(expectedFraction, resumed.presentation.slice.initialViewportFraction, 0.000_001)
        }
    }

    @Test
    fun toolWindowViewportProgressIsNotPersistedUntilTheDebounceFlushes() {
        val dataDirectory = temporaryFolder.newFolder("viewport-library").toPath()
        val epub = createMinimalEpub(temporaryFolder.newFile("viewport-guide.epub").toPath())
        val windowId = WindowId("viewport-window")

        ReadingApplication.open(dataDirectory).use { application ->
            val imported = (
                application.handle(ReadingIntent.ImportBooks(listOf(epub)))
                    as ReadingOutcome.ImportCompleted
                ).results.single() as ImportResult.Imported
            application.handle(ReadingIntent.SelectBook(imported.book.id))
            application.handle(
                ReadingIntent.Show(
                    windowId = windowId,
                    requestedSurface = ReadingSurface.TOOL_WINDOW,
                    capabilities = SurfaceCapabilities(editorAvailable = false, richRenderingAvailable = true),
                ),
            )

            val secondChapter = ReadingLocator(SpineItemId("chapter-2"), normalizedCodePointOffset = 0)
            val wrongSurface = application.handle(
                ReadingIntent.DocumentationViewportChanged(windowId, secondChapter),
            ) as ReadingOutcome.Rejected
            assertEquals("wrong-surface", wrongSurface.code)

            application.handle(ReadingIntent.ToolWindowViewportChanged(windowId, secondChapter))
            assertEquals(secondChapter, application.state().session?.locator)

            ReadingApplication.open(dataDirectory).use { beforeFlush ->
                assertEquals(
                    ReadingLocator(SpineItemId("chapter-1"), normalizedCodePointOffset = 0),
                    beforeFlush.state().session?.locator,
                )
            }

            application.handle(ReadingIntent.FlushProgress)

            ReadingApplication.open(dataDirectory).use { afterFlush ->
                assertEquals(secondChapter, afterFlush.state().session?.locator)
            }
        }
    }

    @Test
    fun bottomToolWindowProgressDoesNotSkipAChapterAndRestoresAtTheEndOfTheBook() {
        val dataDirectory = temporaryFolder.newFolder("bottom-viewport-library").toPath()
        val epub = createMinimalEpub(temporaryFolder.newFile("bottom-viewport.epub").toPath())
        val windowId = WindowId("bottom-viewport-window")
        val lastChapterLocator = ReadingLocator(
            SpineItemId("chapter-2"),
            "Second chapter.".codePointCount(0, "Second chapter.".length).toLong() - 1,
        )

        ReadingApplication.open(dataDirectory).use { application ->
            val imported = (
                application.handle(ReadingIntent.ImportBooks(listOf(epub)))
                    as ReadingOutcome.ImportCompleted
                ).results.single() as ImportResult.Imported
            application.handle(ReadingIntent.SelectBook(imported.book.id))
            val firstChapter = application.handle(
                ReadingIntent.Show(
                    windowId = windowId,
                    requestedSurface = ReadingSurface.TOOL_WINDOW,
                    capabilities = SurfaceCapabilities(editorAvailable = false, richRenderingAvailable = true),
                ),
            ) as ReadingOutcome.Presented

            val firstBottom = firstChapter.presentation.slice.locatorAtViewport(1.0)
            application.handle(ReadingIntent.ToolWindowViewportChanged(windowId, firstBottom))
            val nextChapter = application.handle(
                ReadingIntent.Navigate(windowId, NavigationDirection.NEXT),
            ) as ReadingOutcome.Presented

            assertEquals("Second chapter.", nextChapter.presentation.slice.plainText)
            assertEquals(SpineItemId("chapter-2"), application.state().session?.locator?.spineItemId)

            val lastBottom = nextChapter.presentation.slice.locatorAtViewport(1.0)
            assertEquals(lastChapterLocator, lastBottom)
            application.handle(ReadingIntent.ToolWindowViewportChanged(windowId, lastBottom))
            application.handle(ReadingIntent.FlushProgress)
            assertEquals(lastChapterLocator, application.state().session?.locator)
        }

        ReadingApplication.open(dataDirectory, allowCreateWhenMissing = false).use { restored ->
            assertEquals(lastChapterLocator, restored.state().session?.locator)
        }
    }

    @Test
    fun cancelledImportLeavesTheManagedLibraryUnchanged() {
        val dataDirectory = temporaryFolder.root.toPath().resolve("cancelled-import-library")
        val epub = createMinimalEpub(temporaryFolder.newFile("cancelled-guide.epub").toPath())

        ReadingApplication.open(dataDirectory).use { application ->
            try {
                application.handle(
                    ReadingIntent.ImportBooks(
                        sources = listOf(epub),
                        cancellationProbe = CancellationProbe { throw CancellationException("cancelled") },
                    ),
                )
                throw AssertionError("Expected the import to be cancelled")
            } catch (_: CancellationException) {
                // Cancellation is control flow and must reach the IntelliJ progress task.
            }

            assertTrue(application.state().books.isEmpty())
            assertTrue(application.state().session == null)
        }
    }

    @Test
    fun cancelledMigrationKeepsTheOriginalLibraryActiveAndUsable() {
        val sourceDirectory = temporaryFolder.newFolder("cancelled-migration-source").toPath()
        val targetDirectory = temporaryFolder.root.toPath().resolve("cancelled-migration-target")
        val epub = createMinimalEpub(temporaryFolder.newFile("migration-cancel-guide.epub").toPath())

        ReadingApplication.open(sourceDirectory).use { application ->
            val imported = (
                application.handle(ReadingIntent.ImportBooks(listOf(epub)))
                    as ReadingOutcome.ImportCompleted
                ).results.single() as ImportResult.Imported
            application.handle(ReadingIntent.SelectBook(imported.book.id))

            try {
                application.handle(
                    ReadingIntent.MigrateDataDirectory(
                        targetDirectory = targetDirectory,
                        cancellationProbe = CancellationProbe { throw CancellationException("cancelled") },
                    ),
                )
                throw AssertionError("Expected the migration to be cancelled")
            } catch (_: CancellationException) {
                // Cancellation is control flow and must leave the original library open.
            }

            assertEquals(sourceDirectory.toAbsolutePath().normalize(), application.state().dataDirectory)
            assertEquals(imported.book.id, application.state().session?.bookId)
            assertEquals(listOf(imported.book.id), application.state().books.map { it.id })
            assertTrue(Files.isRegularFile(sourceDirectory.resolve("library.db")))
            assertFalse(Files.exists(targetDirectory))
        }
    }

    @Test
    fun libraryStateExposesIndependentProgressForEveryBook() {
        val dataDirectory = temporaryFolder.newFolder("multi-progress-library").toPath()
        val first = createMinimalEpub(
            temporaryFolder.newFile("first-progress.epub").toPath(),
            title = "First Guide",
            firstChapter = "First guide opening.",
            secondChapter = "First guide continuation.",
        )
        val second = createMinimalEpub(
            temporaryFolder.newFile("second-progress.epub").toPath(),
            title = "Second Guide",
            firstChapter = "Second guide opening.",
            secondChapter = "Second guide continuation.",
        )
        val windowId = WindowId("progress-window")

        ReadingApplication.open(dataDirectory).use { application ->
            val imported = (
                application.handle(ReadingIntent.ImportBooks(listOf(first, second)))
                    as ReadingOutcome.ImportCompleted
                ).results.map { (it as ImportResult.Imported).book }

            application.handle(ReadingIntent.SelectBook(imported.first().id))
            application.handle(
                ReadingIntent.Show(
                    windowId,
                    ReadingSurface.STATUS_BAR,
                    SurfaceCapabilities(editorAvailable = false, richRenderingAvailable = false),
                ),
            )
            val advanced = application.handle(
                ReadingIntent.Navigate(windowId, NavigationDirection.NEXT),
            ) as ReadingOutcome.Presented

            assertEquals(
                advanced.presentation.slice.wholeBookProgress,
                application.state().bookProgress.getValue(imported.first().id),
                0.000_001,
            )
            assertEquals(0.0, application.state().bookProgress.getValue(imported.last().id), 0.0)
        }
    }

    @Test
    fun refreshLibraryObservesProgressSavedByAnotherProcessWithoutHidingVisibleContent() {
        val dataDirectory = temporaryFolder.newFolder("shared-process-library").toPath()
        val epub = createMinimalEpub(temporaryFolder.newFile("shared-guide.epub").toPath())
        val firstWindow = WindowId("first-process")
        val secondWindow = WindowId("second-process")

        ReadingApplication.open(dataDirectory).use { writer ->
            val imported = (
                writer.handle(ReadingIntent.ImportBooks(listOf(epub))) as ReadingOutcome.ImportCompleted
                ).results.single() as ImportResult.Imported
            writer.handle(ReadingIntent.SelectBook(imported.book.id))
            writer.handle(
                ReadingIntent.Show(
                    firstWindow,
                    ReadingSurface.STATUS_BAR,
                    SurfaceCapabilities(editorAvailable = false, richRenderingAvailable = false),
                ),
            )

            ReadingApplication.open(dataDirectory).use { observer ->
                observer.handle(
                    ReadingIntent.Show(
                        secondWindow,
                        ReadingSurface.STATUS_BAR,
                        SurfaceCapabilities(editorAvailable = false, richRenderingAvailable = false),
                    ),
                )
                writer.handle(ReadingIntent.Navigate(firstWindow, NavigationDirection.NEXT))

                observer.handle(ReadingIntent.RefreshLibrary)

                assertEquals("Second chapter.", observer.state().presentations.getValue(secondWindow).slice.plainText)
                assertEquals(
                    ReadingLocator(SpineItemId("chapter-2"), normalizedCodePointOffset = 0),
                    observer.state().session?.locator,
                )
            }
        }
    }

    @Test
    fun migrationIsRejectedWhileAnotherProcessHasTheLibraryOpen() {
        val sourceDirectory = temporaryFolder.newFolder("shared-lock-source").toPath()
        val targetDirectory = temporaryFolder.root.toPath().resolve("shared-lock-target")
        val epub = createMinimalEpub(temporaryFolder.newFile("shared-lock.epub").toPath())

        ReadingApplication.open(sourceDirectory).use { owner ->
            owner.handle(ReadingIntent.ImportBooks(listOf(epub)))
            ReadingApplication.open(sourceDirectory).use { observer ->
                assertEquals(1, observer.state().books.size)

                val outcome = owner.handle(ReadingIntent.MigrateDataDirectory(targetDirectory))

                assertTrue(outcome is ReadingOutcome.Rejected)
                assertEquals("library-in-use", (outcome as ReadingOutcome.Rejected).code)
                assertEquals(1, owner.state().books.size)
                assertEquals(1, observer.state().books.size)
                assertTrue(Files.isRegularFile(sourceDirectory.resolve("library.db")))
                assertFalse(Files.exists(targetDirectory))
            }
        }
    }

    @Test
    fun userCanSwitchToAnExistingValidLibraryWithoutMergingOrDeletingEitherLibrary() {
        val sourceDirectory = temporaryFolder.newFolder("switch-source-library").toPath()
        val targetDirectory = temporaryFolder.newFolder("switch-target-library").toPath()
        val sourceEpub = createMinimalEpub(
            temporaryFolder.newFile("source-guide.epub").toPath(),
            title = "Source Guide",
            firstChapter = "Source opening.",
            secondChapter = "Source continuation.",
        )
        val targetEpub = createMinimalEpub(
            temporaryFolder.newFile("target-guide.epub").toPath(),
            title = "Target Guide",
            firstChapter = "Target opening.",
            secondChapter = "Target continuation.",
        )
        val targetBook = ReadingApplication.open(targetDirectory).use { target ->
            val imported = (
                target.handle(ReadingIntent.ImportBooks(listOf(targetEpub))) as ReadingOutcome.ImportCompleted
                ).results.single() as ImportResult.Imported
            target.handle(ReadingIntent.SelectBook(imported.book.id))
            imported.book
        }

        ReadingApplication.open(sourceDirectory).use { application ->
            val sourceBook = (
                application.handle(ReadingIntent.ImportBooks(listOf(sourceEpub))) as ReadingOutcome.ImportCompleted
                ).results.single() as ImportResult.Imported
            application.handle(ReadingIntent.SelectBook(sourceBook.book.id))

            val conflict = application.handle(ReadingIntent.MigrateDataDirectory(targetDirectory))
            assertTrue(conflict is ReadingOutcome.DataDirectoryConflict)

            val switched = application.handle(ReadingIntent.UseExistingDataDirectory(targetDirectory))
                as ReadingOutcome.DataDirectoryMigrated

            assertEquals(targetDirectory.toAbsolutePath().normalize(), switched.activeDirectory)
            assertEquals(listOf(targetBook.id), application.state().books.map { it.id })
            assertEquals(targetBook.id, application.state().session?.bookId)
            assertTrue(application.state().presentations.isEmpty())
            assertTrue(Files.isRegularFile(sourceDirectory.resolve("library.db")))
            assertTrue(Files.isRegularFile(targetDirectory.resolve("library.db")))
        }
    }

    @Test
    fun hideAllRemainsImmediateWhileAnImportIsRunning() {
        val dataDirectory = temporaryFolder.newFolder("responsive-import-library").toPath()
        val activeEpub = createMinimalEpub(temporaryFolder.newFile("active.epub").toPath())
        val incomingEpub = createMinimalEpub(
            temporaryFolder.newFile("incoming.epub").toPath(),
            title = "Incoming",
            firstChapter = "Incoming first.",
            secondChapter = "Incoming second.",
        )
        val windowId = WindowId("responsive-window")
        val importReachedProbe = CountDownLatch(1)
        val continueImport = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(2)

        try {
            ReadingApplication.open(dataDirectory).use { application ->
                val active = (
                    application.handle(ReadingIntent.ImportBooks(listOf(activeEpub))) as ReadingOutcome.ImportCompleted
                    ).results.single() as ImportResult.Imported
                application.handle(ReadingIntent.SelectBook(active.book.id))
                application.handle(
                    ReadingIntent.Show(
                        windowId,
                        ReadingSurface.STATUS_BAR,
                        SurfaceCapabilities(editorAvailable = false, richRenderingAvailable = false),
                    ),
                )

                val importing = executor.submit<ReadingOutcome> {
                    application.handle(
                        ReadingIntent.ImportBooks(
                            listOf(incomingEpub),
                            CancellationProbe {
                                importReachedProbe.countDown()
                                continueImport.await(5, TimeUnit.SECONDS)
                            },
                        ),
                    )
                }
                assertTrue(importReachedProbe.await(5, TimeUnit.SECONDS))

                val hiding = executor.submit<ReadingOutcome> { application.handle(ReadingIntent.HideAll) }
                try {
                    hiding.get(1, TimeUnit.SECONDS)
                    assertTrue(application.state().presentations.isEmpty())
                } finally {
                    continueImport.countDown()
                }
                importing.get(5, TimeUnit.SECONDS)
            }
        } finally {
            continueImport.countDown()
            executor.shutdownNow()
        }
    }
}

private fun createMinimalEpub(
    path: Path,
    title: String = "Kotlin Guide",
    firstChapter: String = "First chapter.",
    secondChapter: String = "Second chapter.",
): Path {
    ZipOutputStream(Files.newOutputStream(path)).use { zip ->
        zip.writeStored("mimetype", "application/epub+zip")
        zip.writeText(
            "META-INF/container.xml",
            """
            <?xml version="1.0" encoding="UTF-8"?>
            <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
              <rootfiles>
                <rootfile full-path="EPUB/package.opf" media-type="application/oebps-package+xml"/>
              </rootfiles>
            </container>
            """.trimIndent(),
        )
        zip.writeText(
            "EPUB/package.opf",
            """
            <?xml version="1.0" encoding="UTF-8"?>
            <package version="3.0" unique-identifier="book-id"
                     xmlns="http://www.idpf.org/2007/opf">
              <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                <dc:identifier id="book-id">urn:uuid:focusaide-test</dc:identifier>
                <dc:title>$title</dc:title>
                <dc:creator>Example Author</dc:creator>
                <dc:language>en</dc:language>
              </metadata>
              <manifest>
                <item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>
                <item id="chapter-1" href="chapter-1.xhtml" media-type="application/xhtml+xml"/>
                <item id="chapter-2" href="chapter-2.xhtml" media-type="application/xhtml+xml"/>
              </manifest>
              <spine>
                <itemref idref="chapter-1"/>
                <itemref idref="chapter-2"/>
              </spine>
            </package>
            """.trimIndent(),
        )
        zip.writeText(
            "EPUB/nav.xhtml",
            """
            <html xmlns="http://www.w3.org/1999/xhtml"
                  xmlns:epub="http://www.idpf.org/2007/ops">
              <body>
                <nav epub:type="toc">
                  <ol>
                    <li><a href="chapter-1.xhtml">First</a></li>
                    <li><a href="chapter-2.xhtml">Second</a></li>
                  </ol>
                </nav>
              </body>
            </html>
            """.trimIndent(),
        )
        zip.writeText(
            "EPUB/chapter-1.xhtml",
            """
            <html xmlns="http://www.w3.org/1999/xhtml">
              <head><title>First</title></head>
              <body><p>$firstChapter</p></body>
            </html>
            """.trimIndent(),
        )
        zip.writeText(
            "EPUB/chapter-2.xhtml",
            """
            <html xmlns="http://www.w3.org/1999/xhtml">
              <head><title>Second</title></head>
              <body><p>$secondChapter</p></body>
            </html>
            """.trimIndent(),
        )
    }
    return path
}

private fun writeMigrationRedirect(source: Path, target: Path) {
    val normalized = source.toAbsolutePath().normalize()
    Files.writeString(
        normalized.parent.resolve(".${normalized.fileName}.focusaide-migrated"),
        target.toAbsolutePath().normalize().toString(),
    )
}

private fun ZipOutputStream.writeStored(name: String, value: String) {
    val bytes = value.toByteArray(StandardCharsets.US_ASCII)
    val crc = CRC32().apply { update(bytes) }
    putNextEntry(
        ZipEntry(name).apply {
            method = ZipEntry.STORED
            size = bytes.size.toLong()
            compressedSize = bytes.size.toLong()
            this.crc = crc.value
        },
    )
    write(bytes)
    closeEntry()
}

private fun ZipOutputStream.writeText(name: String, value: String) {
    putNextEntry(ZipEntry(name))
    write(value.toByteArray(StandardCharsets.UTF_8))
    closeEntry()
}
