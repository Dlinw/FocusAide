package com.dlin.focusaide.library

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class LibraryProcessLocksTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun reconciliationRequiresEverySharedFileOperationToFinish() {
        val dataDirectory = temporaryFolder.newFolder("operation-lock-library").toPath()
        val first = LibraryProcessLocks.acquireOperationShared(dataDirectory)
        val second = LibraryProcessLocks.acquireOperationShared(dataDirectory)

        try {
            assertNull(LibraryProcessLocks.tryAcquireOperationExclusive(dataDirectory))
            first.close()
            assertNull(LibraryProcessLocks.tryAcquireOperationExclusive(dataDirectory))
            second.close()

            LibraryProcessLocks.tryAcquireOperationExclusive(dataDirectory).use { exclusive ->
                assertTrue(exclusive != null)
            }
        } finally {
            first.close()
            second.close()
        }
    }

    @Test
    fun blockingExclusiveOperationWaitsForSharedOperationsToFinish() {
        val dataDirectory = temporaryFolder.newFolder("blocking-operation-lock-library").toPath()
        val shared = LibraryProcessLocks.acquireOperationShared(dataDirectory)
        val attempting = CountDownLatch(1)
        val acquired = CountDownLatch(1)
        val executor = Executors.newSingleThreadExecutor()

        try {
            val exclusive = executor.submit {
                attempting.countDown()
                LibraryProcessLocks.acquireOperationExclusive(dataDirectory).use {
                    acquired.countDown()
                }
            }
            assertTrue(attempting.await(5, TimeUnit.SECONDS))
            assertFalse(acquired.await(250, TimeUnit.MILLISECONDS))

            shared.close()

            assertTrue(acquired.await(5, TimeUnit.SECONDS))
            exclusive.get(5, TimeUnit.SECONDS)
        } finally {
            shared.close()
            executor.shutdownNow()
        }
    }

    @Test
    fun migrationTargetExclusiveRequiresEveryLocalInitializerLeaseToFinish() {
        val dataDirectory = temporaryFolder.root.toPath().resolve("migration-target-lock-library")
        val first = LibraryProcessLocks.acquireMigrationTargetShared(dataDirectory)
        val second = LibraryProcessLocks.acquireMigrationTargetShared(dataDirectory)

        try {
            assertNull(LibraryProcessLocks.tryAcquireMigrationTarget(dataDirectory))
            first.close()
            assertNull(LibraryProcessLocks.tryAcquireMigrationTarget(dataDirectory))
            second.close()

            LibraryProcessLocks.tryAcquireMigrationTarget(dataDirectory).use { exclusive ->
                assertTrue(exclusive != null)
            }
        } finally {
            first.close()
            second.close()
        }
    }

    @Test
    fun schemaMigrationLeaseSerializesConcurrentInitializers() {
        val dataDirectory = temporaryFolder.newFolder("schema-lock-library").toPath()
        val first = LibraryProcessLocks.acquireSchemaExclusive(dataDirectory)
        val attempting = CountDownLatch(1)
        val acquired = CountDownLatch(1)
        val executor = Executors.newSingleThreadExecutor()

        try {
            val second = executor.submit {
                attempting.countDown()
                LibraryProcessLocks.acquireSchemaExclusive(dataDirectory).use {
                    acquired.countDown()
                }
            }
            assertTrue(attempting.await(5, TimeUnit.SECONDS))
            assertFalse(acquired.await(250, TimeUnit.MILLISECONDS))

            first.close()

            assertTrue(acquired.await(5, TimeUnit.SECONDS))
            second.get(5, TimeUnit.SECONDS)
        } finally {
            first.close()
            executor.shutdownNow()
        }
    }
}
