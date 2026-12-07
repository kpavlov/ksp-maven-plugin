package me.kpavlov.ksp.maven

import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.file.shouldExist
import io.kotest.matchers.file.shouldNotExist
import io.kotest.matchers.shouldNotBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class IncrementalStateTest {
    @TempDir
    lateinit var dir: File

    private val cachesDir by lazy { File(dir, "caches") }
    private val srcDir by lazy { File(dir, "src").apply { mkdirs() } }

    private fun source(name: String) = File(srcDir, name).apply { writeText(name) }.absoluteFile

    private fun prepare(
        fingerprint: String = "fp",
        runStart: Long = System.currentTimeMillis(),
    ) = IncrementalState.prepare(
        cachesDir,
        IncrementalState.collectSources(listOf(srcDir)),
        fingerprint,
        runStart,
    )

    @Test
    fun `should track source changes and invalidate only KSP marker on fingerprint change`() {
        val unchanged = source("Unchanged.kt")
        val edited = source("Edited.java")
        val deleted = source("Deleted.kt")
        File(srcDir, "notes.txt").writeText("ignored")
        val marker =
            File(cachesDir, "caches.uptodate").apply {
                parentFile.mkdirs()
                writeText("")
            }
        val userFile = File(cachesDir, "keep.me").apply { writeText("") }

        val baseline = System.currentTimeMillis() - 60_000
        prepare(runStart = baseline).run {
            modified.shouldBeEmpty()
            removed.shouldBeEmpty()
            commit()
        }
        marker.shouldNotExist()
        userFile.shouldExist()

        listOf(unchanged, deleted).forEach { it.setLastModified(baseline - 10_000) }
        edited.setLastModified(baseline + 10_000)
        deleted.delete()
        val added = source("Added.kt").apply { setLastModified(baseline - 10_000) }

        prepare().run {
            modified shouldContainExactlyInAnyOrder listOf(edited, added)
            removed shouldContainExactly listOf(deleted)
            commit()
        }

        marker.writeText("")
        prepare(fingerprint = "classpath changed").modified.shouldBeEmpty()
        marker.shouldNotExist()
        userFile.shouldExist()
    }

    @Test
    fun `should change fingerprint when a file inside a classpath directory changes`() {
        val classesDir = File(dir, "classes").apply { mkdirs() }
        val classFile =
            File(classesDir, "com/example/A.class").apply {
                parentFile.mkdirs()
                writeText("v1")
            }
        val pom = File(dir, "pom.xml").apply { writeText("<project/>") }

        fun fingerprint(options: Map<String, String> = emptyMap()) =
            IncrementalState.fingerprint(
                pom,
                listOf(classesDir),
                emptyList(),
                options,
                listOf("2.3"),
            )

        val newest = File(classesDir, "com/example/B.class").apply { writeText("v1") }
        newest.setLastModified(System.currentTimeMillis() + 60_000)
        val before = fingerprint()
        // Replaced by an older copy: neither the newest mtime nor any directory mtime changes
        classFile.setLastModified(classFile.lastModified() - 10_000)

        fingerprint() shouldNotBe before
        fingerprint(mapOf("a" to "b, c=d")) shouldNotBe fingerprint(mapOf("a" to "b", "c" to "d"))
    }
}
