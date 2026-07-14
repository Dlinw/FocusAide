package com.dlin.focusaide.library

import com.dlin.focusaide.domain.CancellationProbe
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest

internal fun sha256(path: Path, cancellationProbe: CancellationProbe): String {
    val digest = MessageDigest.getInstance("SHA-256")
    Files.newInputStream(path).use { input ->
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        while (true) {
            cancellationProbe.checkCanceled()
            val count = input.read(buffer)
            if (count < 0) break
            digest.update(buffer, 0, count)
        }
    }
    return digest.digest().joinToString(separator = "") { "%02x".format(it) }
}
