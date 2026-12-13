package vision.salient.choam.sync

import mu.KotlinLogging
import vision.salient.choam.runBounded
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.OpenOption
import java.nio.file.Path
import java.nio.file.SecureDirectoryStream
import java.nio.file.attribute.BasicFileAttributeView
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.time.Instant

private val logger = KotlinLogging.logger {}

/**
 * Source file protection during transfers.
 *
 * Prevents silent corruption by:
 * 1. Sidecar lock file (.choam_lock) — advisory, discoverable by any tool
 * 2. lsof pre-check — hard-fail if any process has source open for write
 * 3. Fingerprint verification — detect source changes during transfer
 *
 * Safety model: fail-safe but not race-free. Until ecosystem writers respect
 * .choam_lock, the lsof check is best-effort "don't start if already dirty."
 * Cleanup stages the source under a private name before revalidating and
 * unlinking it. This keeps a replaced path recoverable.
 */
class SourceGuard private constructor(
    val sourcePath: String,
    val mode: TransferMode,
    private val lockFile: File,
    initialFingerprint: SourceFingerprint
) : AutoCloseable {
    var fingerprint: SourceFingerprint = initialFingerprint
        private set

    companion object {
        private val SQLITE_EXTENSIONS = setOf("db", "sqlite", "sqlite3")

        /**
         * Acquire a SourceGuard for the given file/directory.
         *
         * Creates sidecar lock, runs double lsof check (for SQLite: checks .db, .db-wal, .db-shm),
         * records source fingerprint (SHA-256 for MOVE, mtime+size for COPY).
         *
         * @throws SourceGuardException if lsof detects writable opens or lock cannot be acquired
         */
        fun acquire(sourcePath: String, mode: TransferMode, transferId: String): SourceGuard {
            val sourceFile = File(sourcePath)
            if (!sourceFile.exists()) {
                throw SourceGuardException("Source not found: $sourcePath")
            }

            val lockFile = File("${sourcePath}.choam_lock")

            // Check for stale lock — if PID is dead, safe to replace.
            // FAIL CLOSED: if lock file exists but is unreadable/corrupted, treat as active lock.
            // An unreadable lock means "something is happening, don't proceed" — never "everything's fine."
            if (lockFile.exists()) {
                val stalePid = parseLockPid(lockFile)
                if (stalePid != null && !isProcessAlive(stalePid)) {
                    logger.info { "Removing stale lock (PID $stalePid is dead): ${lockFile.name}" }
                    lockFile.delete()
                } else if (stalePid != null) {
                    throw SourceGuardException(
                        "Source is locked by another transfer (PID $stalePid): ${lockFile.name}"
                    )
                } else {
                    // Lock file exists but PID could not be parsed — corrupted or malformed.
                    // Fail closed: refuse to proceed. Manual cleanup via 'choam lock --clean'.
                    logger.error { "Lock file exists but is unreadable/corrupted: ${lockFile.name}" }
                    throw SourceGuardException(
                        "Source lock file is corrupted (cannot parse PID): ${lockFile.name}. " +
                        "If no transfer is running, remove it manually or run 'choam lock --force-clean ${File(sourcePath).absolutePath}'"
                    )
                }
            }

            // Create sidecar lock atomically — createNewFile() fails if file already exists,
            // preventing two concurrent transfers from both "winning" the lock
            val lockContent = """{"pid":${ProcessHandle.current().pid()},"transfer_id":"$transferId","started":"${Instant.now()}","mode":"$mode"}"""
            if (!lockFile.createNewFile()) {
                // Another process created the lock between our exists() check and createNewFile()
                val racePid = parseLockPid(lockFile)
                throw SourceGuardException(
                    "Source lock race: another transfer (PID ${racePid ?: "unknown"}) acquired the lock first"
                )
            }
            lockFile.writeText(lockContent)
            logger.info { "SourceGuard: locked ${sourceFile.name} (mode=$mode, id=$transferId)" }

            try {
                // First lsof check
                val filesToCheck = if (isSqlite(sourcePath)) sqliteTrio(sourcePath) else listOf(sourcePath)
                checkLsof(filesToCheck, "pre-transfer")

                // Record fingerprint
                val fingerprint = recordFingerprint(sourceFile, mode)
                logger.info { "SourceGuard: fingerprint recorded for ${sourceFile.name} ($fingerprint)" }

                // Second lsof check — narrows race window for near-zero cost
                checkLsof(filesToCheck, "pre-rsync")

                return SourceGuard(sourcePath, mode, lockFile, fingerprint)
            } catch (e: Exception) {
                // Cleanup lock on failure
                lockFile.delete()
                throw e
            }
        }

        /**
         * Check lsof for writable opens on the given paths.
         * Hard-fails if any process has any of the files open for write.
         */
        internal fun checkLsof(paths: List<String>, phase: String, requireComplete: Boolean = false) {
            val existingPaths = paths.filter { File(it).exists() }
            if (existingPaths.isEmpty()) return

            try {
                val result = runBounded(listOf("lsof") + existingPaths, timeoutSeconds = 15)
                if (result.timedOut || !result.outputComplete) {
                    throw SourceGuardException("$phase: lsof did not finish with complete output")
                }
                val output = result.output
                val exitCode = result.exitCode

                if (requireComplete) {
                    val noOpen = existingPaths.map { "lsof: no file use located: $it" }.toSet()
                    val lines = output.lineSequence().filter { it.isNotBlank() && it !in noOpen }.toList()
                    val complete = when (exitCode) {
                        0 -> lines.firstOrNull()?.startsWith("COMMAND") == true &&
                            lines.none { it.trimStart().startsWith("lsof:") }
                        1 -> lines.isEmpty()
                        else -> false
                    }
                    if (!complete) throw SourceGuardException("$phase: lsof inspection was incomplete (exit $exitCode)")
                }

                if (exitCode == 0) {
                    val writableOpens = parseLsofForWriters(output)
                    if (writableOpens.isNotEmpty()) {
                        val details = writableOpens.joinToString("; ") { "${it.command}(${it.pid}) has ${it.path} open for write (fd=${it.fd})" }
                        throw SourceGuardException("$phase: source has writable opens — $details")
                    }
                }
            } catch (e: SourceGuardException) {
                throw e
            } catch (e: Exception) {
                // lsof execution failure = we can't verify safety. Fail closed.
                throw SourceGuardException("$phase: lsof check failed — cannot verify source safety: ${e.message}")
            }
        }

        internal fun parseLsofForWriters(lsofOutput: String): List<LsofEntry> {
            val writers = mutableListOf<LsofEntry>()
            for (line in lsofOutput.lines()) {
                if (line.startsWith("COMMAND")) continue // header
                val parts = line.split(Regex("\\s+"), limit = 10)
                if (parts.size < 9) continue

                val command = parts[0]
                val pid = parts[1].toLongOrNull() ?: continue
                val fd = parts[3]
                val path = parts.last()

                // Skip our own PID (rsync child will inherit our opens)
                if (pid == ProcessHandle.current().pid()) continue

                // 'u' = read/write, 'w' = write-only. 'r' = read-only (safe).
                // FD column looks like: "4u", "5w", "txt", "cwd", etc.
                val fdMode = fd.lastOrNull()
                if (fdMode == 'u' || fdMode == 'w') {
                    writers.add(LsofEntry(command, pid, fd, path))
                }
            }
            return writers
        }

        private fun recordFingerprint(file: File, mode: TransferMode): SourceFingerprint {
            if (file.isDirectory) {
                return recordDirectoryFingerprint(file, mode)
            }

            return if (mode == TransferMode.MOVE) {
                try {
                    captureMoveFingerprint(file.toPath())
                } catch (error: Exception) {
                    throw SourceGuardException("Could not establish MOVE source fingerprint: ${error.message}")
                }
            } else {
                // COPY: mtime + size only — no doubling source I/O
                SourceFingerprint(Files.getLastModifiedTime(file.toPath()).toInstant(), file.length(), sha256 = null)
            }
        }

        /**
         * Directory fingerprint: walk all files, build a content digest from
         * relative paths + sizes + mtimes. This catches file modifications that
         * don't update the parent directory mtime (which is most edits).
         *
         * For MOVE: SHA-256 of the manifest string (path|size|mtime for each file, sorted).
         * For COPY: total size + max mtime across all files.
         */
        private fun recordDirectoryFingerprint(dir: File, mode: TransferMode): SourceFingerprint {
            val files = dir.walkTopDown()
                .filter { it.isFile }
                .map { file ->
                    val rel = file.relativeTo(dir).path
                    val size = file.length()
                    val mtime = Files.getLastModifiedTime(file.toPath()).toInstant()
                    Triple(rel, size, mtime)
                }
                .sortedBy { it.first }
                .toList()

            val totalSize = files.sumOf { it.second }
            val maxMtime = files.maxOfOrNull { it.third } ?: Instant.EPOCH

            return if (mode == TransferMode.MOVE) {
                // Build a manifest string and hash it — any file change alters the hash
                val manifest = files.joinToString("\n") { "${it.first}|${it.second}|${it.third}" }
                val digest = MessageDigest.getInstance("SHA-256")
                digest.update(manifest.toByteArray())
                val hash = digest.digest().joinToString("") { "%02x".format(it) }
                SourceFingerprint(maxMtime, totalSize, hash)
            } else {
                // COPY: total size + max mtime — catches most modifications
                SourceFingerprint(maxMtime, totalSize, sha256 = null)
            }
        }

        internal fun sha256(file: File): String = sha256(file.toPath())

        private fun sha256(path: Path, vararg options: OpenOption, check: () -> Unit = {}): String {
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(65536)
            Files.newInputStream(path, *options).buffered().use { input ->
                var bytesRead = input.read(buffer)
                while (bytesRead != -1) {
                    check()
                    digest.update(buffer, 0, bytesRead)
                    bytesRead = input.read(buffer)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }

        internal fun captureMoveFingerprint(path: Path, check: () -> Unit = {}): SourceFingerprint {
            val identity = moveIdentity(path)
            val digest = sha256(path, NOFOLLOW_LINKS, check = check)
            if (moveIdentity(path) != identity) throw IOException("MOVE source changed during fingerprint capture")
            return identity.copy(sha256 = digest)
        }

        internal fun moveIdentity(path: Path): SourceFingerprint {
            val attrs = Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            val key = attrs.fileKey()
            if (!attrs.isRegularFile || key == null) throw IOException("MOVE source lacks a regular-file identity")
            val changeTime = Files.getAttribute(path, "unix:ctime", NOFOLLOW_LINKS) as? FileTime
                ?: throw IOException("MOVE source change time is unavailable")
            return SourceFingerprint(attrs.lastModifiedTime().toInstant(), attrs.size(), null, key, changeTime.toInstant())
        }

        internal fun isSqlite(path: String): Boolean {
            val ext = path.substringAfterLast('.', "").lowercase()
            return ext in SQLITE_EXTENSIONS
        }

        internal fun sqliteTrio(dbPath: String): List<String> =
            listOf(dbPath, "$dbPath-wal", "$dbPath-shm")

        internal fun parseLockPid(lockFile: File): Long? {
            return try {
                val content = lockFile.readText()
                val pidMatch = Regex(""""pid"\s*:\s*(\d+)""").find(content)
                pidMatch?.groupValues?.get(1)?.toLongOrNull()
            } catch (_: Exception) { null }
        }

        internal fun isProcessAlive(pid: Long): Boolean {
            return ProcessHandle.of(pid).map { it.isAlive }.orElse(false)
        }
    }

    /**
     * Verify that the source has not changed since the guard was acquired.
     * For MOVE: compares SHA-256. For COPY: compares mtime + size.
     *
     * @return VerifyResult with pass/fail and details
     */
    fun verifySourceUnchanged(): VerifyResult {
        val file = File(sourcePath)
        if (!file.exists()) {
            return VerifyResult(false, "Source file no longer exists")
        }

        if (file.isDirectory) {
            return verifyDirectoryUnchanged(file)
        }

        val currentMtime = Files.getLastModifiedTime(file.toPath()).toInstant()
        val currentSize = file.length()

        if (currentMtime != fingerprint.mtime) {
            return VerifyResult(false, "Source mtime changed: ${fingerprint.mtime} → $currentMtime")
        }
        if (currentSize != fingerprint.size) {
            return VerifyResult(false, "Source size changed: ${fingerprint.size} → $currentSize")
        }

        // For MOVE: also verify SHA-256
        val expectedHash = fingerprint.sha256
        if (mode == TransferMode.MOVE && expectedHash != null) {
            val currentHash = sha256(file)
            if (currentHash != expectedHash) {
                return VerifyResult(false, "Source SHA-256 changed: ${expectedHash.take(16)}... → ${currentHash.take(16)}...")
            }
        }

        return VerifyResult(true, "Source unchanged")
    }

    /** Remove the guarded file only after the caller verifies the destination fingerprint. */
    internal fun removeVerifiedMoveSource(
        staged: Path, parentKey: String, reverifyDestination: (() -> Boolean)? = null,
    ): VerifyResult = removeVerifiedMoveSource(staged, parentKey, reverifyDestination) { true }

    internal fun removeVerifiedMoveSource(
        staged: Path, parentKey: String, reverifyDestination: (() -> Boolean)?,
        recordStageParent: (String) -> Boolean,
    ): VerifyResult {
        if (reverifyDestination == null) return VerifyResult(false, "Cleanup requires destination verification after staging")
        if (mode != TransferMode.MOVE || fingerprint.sha256 == null || fingerprint.fileKey == null) {
            return VerifyResult(false, "Source lacks a guarded regular-file digest")
        }
        val path = Path.of(sourcePath).toAbsolutePath().normalize()
        if (!Files.isRegularFile(path, NOFOLLOW_LINKS)) {
            return VerifyResult(false, "Source is no longer a regular file")
        }
        val quiescence = verifySqliteMoveQuiescent()
        if (!quiescence.passed) return quiescence
        if (!sqliteSidecarsAbsent()) {
            return VerifyResult(false, "SQLite sidecars are present or could not be ruled out")
        }
        if (moveSourceParentKey(path) != parentKey ||
            runCatching { moveIdentity(path) }.getOrNull() != fingerprint.copy(sha256 = null)) {
            return VerifyResult(false, "Source identity or metadata changed before cleanup")
        }
        var stageParentKey: String? = null
        return try {
            Files.newDirectoryStream(path.parent).use { stream ->
                val sourceDirectory = stream as? SecureDirectoryStream<Path>
                    ?: return VerifyResult(false, "The filesystem provider cannot safely stage through an open directory. Source retained.")
                if (sourceDirectory.directoryKey() != parentKey || moveSourceParentKey(path) != parentKey) {
                    return VerifyResult(false, "The source parent changed before staging. Source retained.")
                }
                Files.createDirectory(staged.parent, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
                sourceDirectory.newDirectoryStream(staged.parent.fileName, NOFOLLOW_LINKS).use { stageDirectory ->
                    val key = stageDirectory.directoryKey()
                    if (key == null || moveSourceParentKey(staged) != key) {
                        return VerifyResult(false, "The staging parent could not be confirmed. Source retained.")
                    }
                    stageParentKey = key
                    if (!recordStageParent(key) || moveSourceParentKey(staged) != key ||
                        moveSourceParentKey(path) != parentKey || moveIdentity(path) != fingerprint.copy(sha256 = null) ||
                        !sourceDirectory.entryAttributes(path.fileName).matchesMoveEntry(fingerprint)
                    ) return VerifyResult(false, "Source or staging directory changed, or staging could not be recorded. Source retained.")
                    try {
                        stageDirectory.entryAttributes(staged.fileName)
                        return VerifyResult(false, "Staging path is occupied. Source retained.")
                    } catch (_: NoSuchFileException) {
                        sourceDirectory.move(path.fileName, stageDirectory, staged.fileName)
                    }
                }
            }
            val actual = captureMoveFingerprint(staged)
            // Rename can change ctime. The staged object must retain the original inode and bytes.
            if (actual.copy(changeTime = fingerprint.changeTime) != fingerprint) {
                return VerifyResult(false, "Staged file differs from the verified source. Retained at $staged")
            }
            if (!reverifyDestination()) {
                return VerifyResult(false, "Destination verification failed after staging. Source retained at $staged")
            }
            checkLsof(listOf(staged.toString()), "Before deleting staged MOVE source", requireComplete = true)
            if (!sqliteSidecarsAbsent() || moveSourceParentKey(path) != parentKey ||
                moveSourceParentKey(staged) != stageParentKey ||
                !Files.notExists(path, NOFOLLOW_LINKS) || moveIdentity(staged) != actual.copy(sha256 = null)) {
                return VerifyResult(false, "Source or staged file changed. Retained at $staged")
            }
            Files.newDirectoryStream(staged.parent).use { stream ->
                val directory = stream as? SecureDirectoryStream<Path>
                    ?: return VerifyResult(false, "The filesystem provider cannot safely unlink through an open directory. Retained at $staged")
                if (directory.directoryKey() != stageParentKey ||
                    !directory.entryAttributes(staged.fileName).matchesMoveEntry(actual) ||
                    moveSourceParentKey(staged) != stageParentKey || moveIdentity(staged) != actual.copy(sha256 = null)
                ) return VerifyResult(false, "The open staging directory or its file changed. Retained at $staged")
                directory.deleteFile(staged.fileName)
            }
            if (stageParentKey != null && moveSourceParentKey(staged) == stageParentKey &&
                moveCleanupPathsAbsent(path, staged, parentKey, stageParentKey)
            ) {
                VerifyResult(true, "Guarded source removed")
            } else VerifyResult(false, "Source removal could not be confirmed")
        } catch (e: Exception) {
            VerifyResult(false, "Source cleanup stopped; inspect the original and $staged (${e.message})")
        } finally {
            val recordedStageKey = stageParentKey
            if (recordedStageKey != null) runCatching {
                Files.newDirectoryStream(path.parent).use { stream ->
                    val parent = stream as? SecureDirectoryStream<Path> ?: return@use
                    if (parent.directoryKey() != parentKey || moveSourceParentKey(path) != parentKey) return@use

                    val stageName = staged.parent.fileName
                    val entry = parent.entryAttributes(stageName)
                    if (entry.isDirectory && entry.fileKey()?.toString() == recordedStageKey) {
                        // Directory-relative removal rejects a stage that still contains any entry.
                        parent.deleteDirectory(stageName)
                    }
                }
            }
        }
    }

    private fun SecureDirectoryStream<Path>.directoryKey(): String? =
        getFileAttributeView(BasicFileAttributeView::class.java).readAttributes().fileKey()?.toString()

    private fun SecureDirectoryStream<Path>.entryAttributes(name: Path): BasicFileAttributes =
        getFileAttributeView(name, BasicFileAttributeView::class.java, NOFOLLOW_LINKS).readAttributes()

    private fun BasicFileAttributes.matchesMoveEntry(expected: SourceFingerprint): Boolean =
        isRegularFile && fileKey() == expected.fileKey && size() == expected.size &&
            lastModifiedTime().toInstant() == expected.mtime

    private fun sqliteSidecarsAbsent(): Boolean =
        !isSqlite(sourcePath) || listOf("-wal", "-shm", "-journal").all {
            Files.notExists(Path.of(sourcePath + it), NOFOLLOW_LINKS)
        }

    private fun verifyDirectoryUnchanged(dir: File): VerifyResult {
        // Re-compute directory fingerprint and compare
        val currentFingerprint = recordDirectoryFingerprint(dir, mode)

        if (currentFingerprint.size != fingerprint.size) {
            return VerifyResult(false, "Directory total size changed: ${fingerprint.size} → ${currentFingerprint.size}")
        }
        if (currentFingerprint.mtime != fingerprint.mtime) {
            return VerifyResult(false, "Directory max mtime changed: ${fingerprint.mtime} → ${currentFingerprint.mtime}")
        }
        if (mode == TransferMode.MOVE && fingerprint.sha256 != null && currentFingerprint.sha256 != fingerprint.sha256) {
            return VerifyResult(false, "Directory content hash changed: ${fingerprint.sha256?.take(16)}... → ${currentFingerprint.sha256?.take(16)}...")
        }

        return VerifyResult(true, "Directory unchanged")
    }

    /**
     * For SQLite MOVE: verify the database is still quiescent after transfer.
     * Checks lsof again + verifies WAL is still absent/empty + SHM unchanged.
     *
     * Must be called BEFORE deleting the source in a MOVE operation.
     */
    fun verifySqliteMoveQuiescent(): VerifyResult {
        if (!isSqlite(sourcePath)) {
            return VerifyResult(true, "Not a SQLite file")
        }

        // Re-check lsof for all three files
        val filesToCheck = sqliteTrio(sourcePath)
        try {
            checkLsof(filesToCheck, "post-transfer", requireComplete = true)
        } catch (e: SourceGuardException) {
            return VerifyResult(false, "Writer appeared during transfer: ${e.message}")
        }

        // Verify WAL is still absent or empty (header-only = 32 bytes)
        val walFile = File("$sourcePath-wal")
        if (walFile.exists() && walFile.length() > 32) {
            return VerifyResult(false, "WAL file grew during transfer (${walFile.length()} bytes) — a writer touched the DB")
        }

        // Verify SHM hasn't reappeared unexpectedly — a non-empty SHM means
        // a process has the DB open (reader or writer). For MOVE we need full
        // quiescence: no connections at all, because we're about to delete.
        val shmFile = File("$sourcePath-shm")
        if (shmFile.exists() && shmFile.length() > 0) {
            return VerifyResult(false, "SHM file exists (${shmFile.length()} bytes) — a process has the DB open")
        }

        return VerifyResult(true, "SQLite still quiescent")
    }

    /**
     * For SQLite MOVE: checkpoint WAL and verify it's empty before transfer.
     * Call this AFTER acquiring the guard but BEFORE starting rsync.
     *
     * @throws SourceGuardException if checkpoint fails or WAL is not empty after
     */
    fun checkpointAndVerifyWal() {
        if (!isSqlite(sourcePath)) return

        val walFile = File("$sourcePath-wal")
        if (!walFile.exists() || walFile.length() <= 32) {
            logger.info { "WAL already absent/empty for ${File(sourcePath).name}" }
            return
        }

        logger.info { "Checkpointing WAL for ${File(sourcePath).name} (${walFile.length()} bytes)" }

        try {
            if (moveIdentity(Path.of(sourcePath)) != fingerprint.copy(sha256 = null)) {
                throw SourceGuardException("SQLite source identity or metadata changed before WAL checkpoint")
            }
            // Use sqlite3 CLI for checkpoint — avoids linking JDBC just for this
            val process = ProcessBuilder("sqlite3", sourcePath, "PRAGMA wal_checkpoint(TRUNCATE);")
                .redirectErrorStream(true)
                .start()
            val output = process.inputStream.bufferedReader().readText().trim()
            val exitCode = process.waitFor()

            if (exitCode != 0) {
                throw SourceGuardException("WAL checkpoint failed (exit $exitCode): $output")
            }

            // Verify WAL is now empty
            if (walFile.exists() && walFile.length() > 32) {
                throw SourceGuardException("WAL still not empty after checkpoint (${walFile.length()} bytes) — another writer may be active")
            }

            checkLsof(sqliteTrio(sourcePath), "After WAL checkpoint")
            val checkpointed = captureMoveFingerprint(Path.of(sourcePath))
            if (checkpointed.fileKey != fingerprint.fileKey) {
                throw SourceGuardException("SQLite source identity changed during WAL checkpoint")
            }
            fingerprint = checkpointed
            logger.info { "WAL checkpoint complete, WAL is empty" }
        } catch (e: SourceGuardException) {
            throw e
        } catch (e: Exception) {
            throw SourceGuardException("WAL checkpoint error: ${e.message}")
        }
    }

    override fun close() {
        try {
            if (lockFile.exists()) {
                lockFile.delete()
                logger.info { "SourceGuard: released lock for ${File(sourcePath).name}" }
            }
        } catch (e: Exception) {
            logger.warn { "Failed to remove lock file ${lockFile.name}: ${e.message}" }
        }
    }
}

data class SourceFingerprint(
    val mtime: Instant,
    val size: Long,
    val sha256: String?,
    val fileKey: Any? = null,
    val changeTime: Instant? = null
) {
    override fun toString(): String {
        val hashStr = sha256?.let { ", sha256=${it.take(16)}..." } ?: ""
        return "mtime=$mtime, size=$size$hashStr"
    }
}

data class VerifyResult(
    val passed: Boolean,
    val detail: String
)

data class LsofEntry(
    val command: String,
    val pid: Long,
    val fd: String,
    val path: String
)

class SourceGuardException(message: String) : RuntimeException(message)
