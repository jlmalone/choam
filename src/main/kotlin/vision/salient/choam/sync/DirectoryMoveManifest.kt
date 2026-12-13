package vision.salient.choam.sync

import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

/** Candidate source files captured together before destination verification. */
internal class DirectoryMoveManifest private constructor(
    val rootFileKey: Any,
    val files: Map<String, SourceFingerprint>,
    val excludedEntries: Int,
    val excludedPathExamples: List<String>,
) {
    companion object {
        fun capture(
            source: Path, exclusions: List<String> = emptyList(), maxEntries: Int = Int.MAX_VALUE,
            check: () -> Unit = {},
        ): DirectoryMoveManifest {
            if (isMoveCleanupStagedPath(source)) {
                throw IOException("MOVE recovery directories require explicit staged-source restoration.")
            }
            val excluded = DirectoryMoveExclusions(exclusions)
            val root = Files.readAttributes(source, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            val rootKey = root.fileKey()
            if (!root.isDirectory || rootKey == null) {
                throw IOException("MOVE source must be an identifiable directory")
            }
            val filesystem = Files.getFileStore(source)
            val captured = linkedMapOf<String, SourceFingerprint>()
            val directories = mutableMapOf<Path, BasicFileAttributes>()
            var entries = 0
            var excludedEntries = 0
            val excludedPathExamples = mutableListOf<String>()
            fun recordExclusion(path: Path) {
                excludedEntries++
                if (excludedPathExamples.size < 16) excludedPathExamples.add(source.relativize(path).toString())
            }
            fun checkEntry() {
                check()
                if (entries >= maxEntries) throw IOException("MOVE manifest entry budget exhausted")
                entries++
            }
            Files.walkFileTree(source, object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                    checkEntry()
                    if (dir != source && dir.fileName.toString().startsWith(".choam-move-")) {
                        throw IOException("Source contains an unresolved MOVE staging directory")
                    }
                    if (dir != source && (dir.fileName.toString() == ".rsync-partial" ||
                            excluded.matches(source.relativize(dir), directory = true))) {
                        recordExclusion(dir)
                        return FileVisitResult.SKIP_SUBTREE
                    }
                    if (Files.getFileStore(dir) != filesystem) {
                        throw IOException("MOVE source contains a nested filesystem")
                    }
                    if (attrs.fileKey() == null) throw IOException("MOVE source directory lacks an identity")
                    directories[dir] = attrs
                    return FileVisitResult.CONTINUE
                }

                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    checkEntry()
                    val relative = source.relativize(file)
                    if (excluded.matches(relative, directory = false)) {
                        recordExclusion(file)
                        return FileVisitResult.CONTINUE
                    }
                    val name = relative.toString()
                    if (Path.of(name) != relative) throw IOException("MOVE path cannot be represented in the manifest")
                    if (!attrs.isRegularFile || attrs.fileKey() == null || Files.getFileStore(file) != filesystem) {
                        throw IOException("MOVE source contains a non-regular or unidentified file: $relative")
                    }
                    val fingerprint = SourceGuard.captureMoveFingerprint(file, check)
                    if (attrs.fileKey() != fingerprint.fileKey || attrs.size() != fingerprint.size ||
                        attrs.lastModifiedTime().toInstant() != fingerprint.mtime
                    ) {
                        throw IOException("MOVE source changed during manifest capture: $relative")
                    }
                    captured[name] = fingerprint
                    return FileVisitResult.CONTINUE
                }
            })
            for ((dir, before) in directories) {
                check()
                val after = Files.readAttributes(dir, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
                if (!after.isDirectory || before.fileKey() != after.fileKey() ||
                    before.lastModifiedTime() != after.lastModifiedTime()
                ) {
                    throw IOException("MOVE source directory changed during manifest capture")
                }
            }
            if (captured.isEmpty()) throw IOException("MOVE source has no eligible files to verify")
            return DirectoryMoveManifest(rootKey, captured.toMap(), excludedEntries, excludedPathExamples.toList())
        }
    }
}

/** Supported rsync exclude rules, with ambiguous or unsupported syntax refused at admission. */
internal class DirectoryMoveExclusions(patterns: List<String>) {
    private data class Rule(val directoryOnly: Boolean, val basenameOnly: Boolean, val pattern: Regex)

    private val rules = patterns.map { raw ->
        val directoryOnly = raw.endsWith('/')
        val anchored = raw.startsWith('/')
        val path = raw.removePrefix("/").removeSuffix("/")
        require(raw != "!" && raw.isNotBlank() && raw.none { it in "[]\\\u0000\n\r" } &&
            "**" !in raw && !raw.startsWith("- ") && !raw.startsWith("+ ") &&
            path.split('/').all { it.isNotEmpty() && it != "." && it != ".." }
        ) { "Unsupported custom directory MOVE exclusion" }
        val basenameOnly = !anchored && '/' !in path
        val expression = buildString {
            if (!anchored && !basenameOnly) append("(?:[^/]*/)*")
            for (byte in path.toByteArray(Charsets.UTF_8)) {
                val char = (byte.toInt() and 255).toChar()
                append(when (char) {
                    '*' -> "[^/]*"
                    '?' -> "[^/]"
                    else -> Regex.escape(char.toString())
                })
            }
        }
        Rule(directoryOnly, basenameOnly, Regex(expression))
    }

    fun matches(relative: Path, directory: Boolean): Boolean {
        val basename = relative.fileName.toString()
        if (isExcludedFromTree(basename)) return true
        return rules.any { rule ->
            val subject = if (rule.basenameOnly) basename else relative.toString()
            (!rule.directoryOnly || directory) &&
                rule.pattern.matches(subject.toByteArray(Charsets.UTF_8).toString(Charsets.ISO_8859_1))
        }
    }
}
