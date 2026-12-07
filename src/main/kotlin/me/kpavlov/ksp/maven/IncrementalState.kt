package me.kpavlov.ksp.maven

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.HexFormat

/**
 * Tracks source changes between Maven builds for KSP incremental processing.
 *
 * KSP only knows what changed if the build tool tells it
 * (`modifiedSources`/`removedSources`); it then works out which other files are dirty.
 * This class works out those two lists from a small state file in `cachesDir`, which holds
 * the fingerprint and the list of sources from the last successful run. The state file's
 * mtime marks when that run started.
 *
 * If the fingerprint changes (pom, classpath, processors, options, compiler settings), or there's no state yet,
 * KSP's `caches.uptodate` marker is deleted, and KSP does a full rebuild and resets its own caches.
 *
 * Create with [prepare]; call [commit] only after KSP succeeds.
 */
internal class IncrementalState private constructor(
    private val pendingFile: File,
    private val stateFile: File,
    val modified: List<File>,
    val removed: List<File>,
) {
    /** Makes this run the baseline for the next one. Call only after KSP succeeds. */
    fun commit() {
        Files.move(pendingFile.toPath(), stateFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
    }

    companion object {
        private val SOURCE_EXTENSIONS = setOf("kt", "java")

        /**
         * Compares [sources] with the last successful run and saves this run's state as pending.
         * Invalidates KSP's caches if [fingerprint] differs.
         *
         * @param runStart time captured before [sources] were collected; it becomes the next run's baseline,
         *   so edits made while this run scans or processes are picked up next time.
         */
        fun prepare(
            cachesDir: File,
            sources: List<File>,
            fingerprint: String,
            runStart: Long,
        ): IncrementalState {
            val stateFile = File(cachesDir, "maven-state.txt")
            val pendingFile = File(cachesDir, "maven-state.pending")
            val previous = stateFile.takeIf { it.isFile }?.readLines()

            val modified: List<File>
            val removed: List<File>
            if (previous == null || previous.firstOrNull() != fingerprint) {
                // Only the marker: KSP then rebuilds and clears its own caches; never wipe a user-configured dir
                File(cachesDir, "caches.uptodate").delete()
                modified = emptyList()
                removed = emptyList()
            } else {
                val baseline = stateFile.lastModified()
                val known = previous.drop(1).toSet()
                // `>=`: on coarse-mtime filesystems, reprocessing a file again beats missing an edit
                modified = sources.filter { it.path !in known || it.lastModified() >= baseline }
                removed = (known - sources.mapTo(HashSet()) { it.path }).map(::File)
            }

            Files.createDirectories(cachesDir.toPath())
            pendingFile.writeText(
                (listOf(fingerprint) + sources.map { it.path }).joinToString("\n"),
            )
            pendingFile.setLastModified(runStart)
            return IncrementalState(pendingFile, stateFile, modified, removed)
        }

        /** Kotlin and Java files under [roots], as absolute paths. */
        fun collectSources(roots: List<File>): List<File> =
            roots
                .filter { it.isDirectory }
                .flatMap { root ->
                    root.walkTopDown().filter {
                        it.isFile &&
                            it.extension in SOURCE_EXTENSIONS
                    }
                }.map { it.absoluteFile }
                .distinct()

        // shortcut: a classpath change forces a full rebuild instead of passing `changedClasses`;
        // upgrade to class-level ABI diffs if large multi-module builds need it

        /**
         * Hashes the inputs that KSP can't track one file at a time. Any change to them means a full rebuild.
         * Classpath directories contribute every file inside them.
         */
        fun fingerprint(
            pom: File,
            classpath: List<File>,
            processorJars: List<File>,
            processorOptions: Map<String, String>,
            settings: List<Any?>,
        ): String {
            val input =
                buildString {
                    // Every file inside classpath directories, sorted: catches replaced files with older mtimes too
                    (listOf(pom) + classpath + processorJars)
                        .flatMap { entry -> entry.walkTopDown().filter(File::isFile).sortedBy(File::getPath) }
                        .forEach {
                            append(it.absolutePath)
                                .append('|')
                                .append(it.lastModified())
                                .append('|')
                                .append(it.length())
                                .append('\n')
                        }
                    // Length-prefixed so different maps can't serialize to the same string
                    processorOptions.toSortedMap().forEach { (key, value) ->
                        append(key.length).append(':').append(key)
                        append(value.length).append(':').append(value).append('\n')
                    }
                    append(settings)
                }
            return HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(input.toByteArray()),
            )
        }
    }
}
