package com.dlin.focusaide.library

import java.io.Closeable
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import java.util.concurrent.locks.ReentrantReadWriteLock

internal class LibraryInUseException : IllegalStateException("The managed library is in use by another process")

internal class LibraryLockLease internal constructor(
    private val releaseAction: () -> Unit,
) : Closeable {
    private val released = AtomicBoolean(false)

    override fun close() {
        if (!released.compareAndSet(false, true)) return
        releaseAction()
    }
}

internal object LibraryProcessLocks {
    private data class SharedEntry(
        val channel: FileChannel,
        val lock: FileLock,
        var references: Int,
    )

    private data class OperationLockState(
        val localLock: ReentrantReadWriteLock = ReentrantReadWriteLock(true),
        var sharedEntry: SharedEntry? = null,
    )

    private val sharedEntries = mutableMapOf<Path, SharedEntry>()
    private val operationStates = ConcurrentHashMap<Path, OperationLockState>()
    private val migrationTargetStates = ConcurrentHashMap<Path, OperationLockState>()
    private val schemaGuards = ConcurrentHashMap<Path, ReentrantLock>()

    @Synchronized
    fun acquireShared(dataDirectory: Path): LibraryLockLease {
        val lockPath = lockPath(dataDirectory)
        sharedEntries[lockPath]?.let { entry ->
            entry.references += 1
            return sharedLease(lockPath)
        }

        Files.createDirectories(dataDirectory)
        val channel = openChannel(lockPath)
        val lock = try {
            channel.tryLock(0, Long.MAX_VALUE, true)
                ?: throw LibraryInUseException()
        } catch (failure: OverlappingFileLockException) {
            channel.close()
            throw LibraryInUseException()
        } catch (failure: Exception) {
            channel.close()
            throw failure
        }
        sharedEntries[lockPath] = SharedEntry(channel, lock, references = 1)
        return sharedLease(lockPath)
    }

    @Synchronized
    fun tryAcquireExclusive(dataDirectory: Path): LibraryLockLease? {
        val lockPath = lockPath(dataDirectory)
        if (sharedEntries.containsKey(lockPath)) return null
        Files.createDirectories(dataDirectory)
        val channel = openChannel(lockPath)
        val lock = try {
            channel.tryLock()
        } catch (_: OverlappingFileLockException) {
            null
        } catch (failure: Exception) {
            channel.close()
            throw failure
        }
        if (lock == null) {
            channel.close()
            return null
        }
        return LibraryLockLease {
            closeLock(lock, channel)
        }
    }

    fun acquireOperationShared(dataDirectory: Path): LibraryLockLease {
        val lockPath = operationLockPath(dataDirectory)
        val state = operationStates.computeIfAbsent(lockPath) { OperationLockState() }
        val localRead = state.localLock.readLock()
        localRead.lock()
        try {
            synchronized(state) {
                val existing = state.sharedEntry
                if (existing != null) {
                    existing.references += 1
                } else {
                    Files.createDirectories(dataDirectory)
                    val channel = openChannel(lockPath)
                    val lock = try {
                        channel.lock(0, Long.MAX_VALUE, true)
                    } catch (failure: Exception) {
                        channel.close()
                        throw failure
                    }
                    state.sharedEntry = SharedEntry(channel, lock, references = 1)
                }
            }
        } catch (failure: Exception) {
            localRead.unlock()
            throw failure
        }
        return LibraryLockLease {
            try {
                synchronized(state) {
                    val entry = checkNotNull(state.sharedEntry) { "The operation lock was already released" }
                    entry.references -= 1
                    if (entry.references == 0) {
                        state.sharedEntry = null
                        closeLock(entry.lock, entry.channel)
                    }
                }
            } finally {
                localRead.unlock()
            }
        }
    }

    fun tryAcquireOperationExclusive(dataDirectory: Path): LibraryLockLease? {
        val lockPath = operationLockPath(dataDirectory)
        val state = operationStates.computeIfAbsent(lockPath) { OperationLockState() }
        val localWrite = state.localLock.writeLock()
        if (!localWrite.tryLock()) return null

        val channel = try {
            Files.createDirectories(dataDirectory)
            openChannel(lockPath)
        } catch (failure: Exception) {
            localWrite.unlock()
            throw failure
        }
        val lock = try {
            channel.tryLock()
        } catch (_: OverlappingFileLockException) {
            null
        } catch (failure: Exception) {
            closeAfterFailure(channel, failure)
            localWrite.unlock()
            throw failure
        }
        if (lock == null) {
            try {
                channel.close()
            } finally {
                localWrite.unlock()
            }
            return null
        }
        return LibraryLockLease {
            try {
                closeLock(lock, channel)
            } finally {
                localWrite.unlock()
            }
        }
    }

    fun acquireOperationExclusive(dataDirectory: Path): LibraryLockLease {
        val lockPath = operationLockPath(dataDirectory)
        val state = operationStates.computeIfAbsent(lockPath) { OperationLockState() }
        val localWrite = state.localLock.writeLock()
        check(state.localLock.readHoldCount == 0 && !state.localLock.isWriteLockedByCurrentThread) {
            "A blocking operation lock cannot upgrade or reenter an operation lease"
        }
        localWrite.lock()

        val channel = try {
            Files.createDirectories(dataDirectory)
            openChannel(lockPath)
        } catch (failure: Throwable) {
            localWrite.unlock()
            throw failure
        }
        val lock = try {
            channel.lock()
        } catch (failure: Throwable) {
            closeAfterFailure(channel, failure)
            localWrite.unlock()
            throw failure
        }
        return LibraryLockLease {
            try {
                closeLock(lock, channel)
            } finally {
                localWrite.unlock()
            }
        }
    }

    fun acquireSchemaExclusive(dataDirectory: Path): LibraryLockLease {
        val lockPath = schemaLockPath(dataDirectory)
        val localGuard = schemaGuards.computeIfAbsent(lockPath) { ReentrantLock(true) }
        localGuard.lock()

        val channel = try {
            Files.createDirectories(dataDirectory)
            openChannel(lockPath)
        } catch (failure: Exception) {
            localGuard.unlock()
            throw failure
        }
        val lock = try {
            channel.lock()
        } catch (failure: Exception) {
            closeAfterFailure(channel, failure)
            localGuard.unlock()
            throw failure
        }
        return LibraryLockLease {
            try {
                closeLock(lock, channel)
            } finally {
                localGuard.unlock()
            }
        }
    }

    fun acquireMigrationTargetShared(targetDirectory: Path): LibraryLockLease {
        val lockPath = migrationTargetLockPath(targetDirectory)
            ?: throw IllegalArgumentException("The migration target must have a parent directory")
        val state = migrationTargetStates.computeIfAbsent(lockPath) { OperationLockState() }
        val localRead = state.localLock.readLock()
        localRead.lock()
        try {
            synchronized(state) {
                val existing = state.sharedEntry
                if (existing != null) {
                    existing.references += 1
                } else {
                    val channel = openChannel(lockPath)
                    val lock = try {
                        channel.lock(0, Long.MAX_VALUE, true)
                    } catch (failure: Exception) {
                        channel.close()
                        throw failure
                    }
                    state.sharedEntry = SharedEntry(channel, lock, references = 1)
                }
            }
        } catch (failure: Exception) {
            localRead.unlock()
            throw failure
        }
        return LibraryLockLease {
            try {
                synchronized(state) {
                    val entry = checkNotNull(state.sharedEntry) { "The migration target lock was already released" }
                    entry.references -= 1
                    if (entry.references == 0) {
                        state.sharedEntry = null
                        closeLock(entry.lock, entry.channel)
                    }
                }
            } finally {
                localRead.unlock()
            }
        }
    }

    fun tryAcquireMigrationTarget(targetDirectory: Path): LibraryLockLease? {
        val lockPath = migrationTargetLockPath(targetDirectory) ?: return null
        val state = migrationTargetStates.computeIfAbsent(lockPath) { OperationLockState() }
        val localWrite = state.localLock.writeLock()
        if (!localWrite.tryLock()) return null

        val channel = try {
            openChannel(lockPath)
        } catch (failure: Exception) {
            localWrite.unlock()
            throw failure
        }
        val lock = try {
            channel.tryLock()
        } catch (_: OverlappingFileLockException) {
            null
        } catch (failure: Exception) {
            closeAfterFailure(channel, failure)
            localWrite.unlock()
            throw failure
        }
        if (lock == null) {
            try {
                channel.close()
            } finally {
                localWrite.unlock()
            }
            return null
        }
        return LibraryLockLease {
            try {
                closeLock(lock, channel)
            } finally {
                localWrite.unlock()
            }
        }
    }

    private fun sharedLease(lockPath: Path): LibraryLockLease = LibraryLockLease {
        releaseShared(lockPath)
    }

    @Synchronized
    private fun releaseShared(lockPath: Path) {
        val entry = sharedEntries.getValue(lockPath)
        entry.references -= 1
        if (entry.references > 0) return
        sharedEntries.remove(lockPath)
        closeLock(entry.lock, entry.channel)
    }

    private fun lockPath(dataDirectory: Path): Path =
        dataDirectory.toAbsolutePath().normalize().resolve(LIBRARY_LOCK_FILE_NAME)

    private fun operationLockPath(dataDirectory: Path): Path =
        dataDirectory.toAbsolutePath().normalize().resolve(LIBRARY_OPERATION_LOCK_FILE_NAME)

    private fun schemaLockPath(dataDirectory: Path): Path =
        dataDirectory.toAbsolutePath().normalize().resolve(LIBRARY_SCHEMA_LOCK_FILE_NAME)

    private fun migrationTargetLockPath(targetDirectory: Path): Path? {
        val normalized = targetDirectory.toAbsolutePath().normalize()
        val parent = normalized.parent ?: return null
        val name = normalized.fileName?.toString() ?: return null
        Files.createDirectories(parent)
        return parent.resolve(".$name.focusaide-migration.lock")
    }

    private fun openChannel(path: Path): FileChannel = FileChannel.open(
        path,
        StandardOpenOption.CREATE,
        StandardOpenOption.READ,
        StandardOpenOption.WRITE,
    )

    private fun closeLock(lock: FileLock, channel: FileChannel) {
        var failure: Throwable? = null
        try {
            lock.release()
        } catch (caught: Throwable) {
            failure = caught
        }
        try {
            channel.close()
        } catch (caught: Throwable) {
            failure?.addSuppressed(caught) ?: run { failure = caught }
        }
        failure?.let { throw it }
    }

    private fun closeAfterFailure(channel: FileChannel, failure: Throwable) {
        try {
            channel.close()
        } catch (closeFailure: Throwable) {
            failure.addSuppressed(closeFailure)
        }
    }

}

internal const val LIBRARY_LOCK_FILE_NAME = ".focusaide.lock"
internal const val LIBRARY_OPERATION_LOCK_FILE_NAME = ".focusaide.operations.lock"
internal const val LIBRARY_SCHEMA_LOCK_FILE_NAME = ".focusaide.schema.lock"

private val LIBRARY_TRANSIENT_LOCK_FILE_NAMES = setOf(
    LIBRARY_LOCK_FILE_NAME,
    LIBRARY_OPERATION_LOCK_FILE_NAME,
    LIBRARY_SCHEMA_LOCK_FILE_NAME,
)

internal fun isLibraryTransientLockFile(fileName: String): Boolean = fileName in LIBRARY_TRANSIENT_LOCK_FILE_NAMES
