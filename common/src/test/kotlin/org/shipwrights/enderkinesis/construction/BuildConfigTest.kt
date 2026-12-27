package org.shipwrights.enderkinesis.construction

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import java.io.StringReader
import java.nio.file.Files
import java.util.Properties

private fun fileValues(text: String): Map<String, String> =
    Properties().also { it.load(StringReader(text)) }.entries.associate { (k, v) -> k.toString() to v.toString() }

class BuildConfigTest : FunSpec({
    test("the written file reads back to the same config with no problems") {
        val config = BuildConfig(PlanLimits(maxFileMegabytes = 20, uploadPacketBytes = 1024), BuildTuning(picksPerTick = 3))
        val parsed = parseBuildConfig(fileValues(config.toFileText()))
        parsed.problems.shouldBeEmpty()
        parsed.config shouldBe config
    }

    test("the loader writes the defaults when the file is missing and keeps a user's value") {
        val dir = Files.createTempDirectory("build-config-test")
        try {
            val file = dir.resolve(ServerBuildConfig.FILE_NAME)
            ServerBuildConfig.load(file) shouldBe BuildConfig.DEFAULT
            Files.isRegularFile(file) shouldBe true
            Files.writeString(file, Files.readString(file).replace("plans.maxFileMegabytes=500", "plans.maxFileMegabytes=3"))
            ServerBuildConfig.load(file).plans.maxFileMegabytes shouldBe 3
        } finally {
            dir.toFile().deleteRecursively()
        }
    }
})
