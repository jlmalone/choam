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
    val files: Map<String, SourceFingerprint>
) {
    companion object {
        fun capture(source: Path): DirectoryMoveManifest {
            val root = Files.readAttributes(source, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            val rootKey = root.fileKey()
            if (!root.isDirectory || rootKey == null) {
                throw IOException("MOVE source must be an identifiable directory")
            }
            val filesystem = Files.getFileStore(source)
            val captured = linkedMapOf<String, SourceFingerprint>()
            val directories = mutableMapOf<Path, BasicFileAttributes>()
            Files.walkFileTree(source, object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                    if (dir != source && isExcludedFromTree(dir.fileName.toString())) {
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
                    if (isExcludedFromTree(file.fileName.toString())) return FileVisitResult.CONTINUE
                    val relative = source.relativize(file)
                    val name = relative.toString()
                    if (Path.of(name) != relative) throw IOException("MOVE path cannot be represented in the manifest")
                    val identity = attrs.fileKey()
                    if (!attrs.isRegularFile || identity == null || Files.getFileStore(file) != filesystem) {
                        throw IOException("MOVE source contains a non-regular or unidentified file")
                    }
                    val digest = PostTransferVerifier.computeSha256(file.toFile())
                    val after = Files.readAttributes(file, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
                    if (!after.isRegularFile || identity != after.fileKey() || attrs.size() != after.size() ||
                        attrs.lastModifiedTime() != after.lastModifiedTime()
                    ) {
                        throw IOException("MOVE source changed during manifest capture")
                    }
                    captured[name] = SourceFingerprint(
                        attrs.lastModifiedTime().toInstant(), attrs.size(), digest, identity
                    )
                    return FileVisitResult.CONTINUE
                }
            })
            for ((dir, before) in directories) {
                val after = Files.readAttributes(dir, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
                if (!after.isDirectory || before.fileKey() != after.fileKey() ||
                    before.lastModifiedTime() != after.lastModifiedTime()
                ) {
                    throw IOException("MOVE source directory changed during manifest capture")
                }
            }
            if (captured.isEmpty()) throw IOException("MOVE source has no eligible files to verify")
            return DirectoryMoveManifest(rootKey, captured.toMap())
        }
    }
}
