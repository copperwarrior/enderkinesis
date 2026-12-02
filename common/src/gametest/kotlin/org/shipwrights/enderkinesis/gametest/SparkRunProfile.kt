@file:JvmName("SparkRunProfile")

package org.shipwrights.enderkinesis.gametest

import com.mojang.logging.LogUtils
import dev.architectury.platform.Platform
import net.minecraft.Util
import net.minecraft.server.MinecraftServer
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.listDirectoryEntries

private val SPARK_LOG = LogUtils.getLogger()
private const val SAVE_WAIT_MILLIS = 120_000L
private const val SETTLE_MILLIS = 500L
private const val POLL_MILLIS = 100L

// Spark is on the GameTest run classpath unless -PekGametestSpark=false; without it the root command is absent.
private fun MinecraftServer.hasSpark(): Boolean = commands.dispatcher.root.getChild("spark") != null

private fun MinecraftServer.spark(args: String) {
    commands.performPrefixedCommand(createCommandSourceStack(), "spark $args")
}

private fun sparkProfiles(): Set<Path> {
    val dir = Platform.getConfigFolder().resolve("spark")
    return if (Files.isDirectory(dir)) dir.listDirectoryEntries("profile-*.sparkprofile").toSet() else emptySet()
}

fun MinecraftServer.startSparkProfile() {
    if (hasSpark()) spark("profiler start --thread *")
}

/**
 * Spark writes the file on its own worker after the command returns, so wait until a new file stops growing. On the
 * server thread the wait must run queued tasks: spark reads world statistics there (5 s timeout when it cannot).
 */
fun MinecraftServer.stopSparkProfile(onServerThread: Boolean) {
    if (!hasSpark()) return
    val save = ProfileSave(sparkProfiles())
    spark("profiler stop --save-to-file")
    if (onServerThread) managedBlock { save.finished() } else while (!save.finished()) Thread.sleep(POLL_MILLIS)
    val path = save.path
    if (save.settled && path != null) {
        SPARK_LOG.info("[EkGameTest] spark profile saved: {}", path.toAbsolutePath())
    } else {
        SPARK_LOG.warn("[EkGameTest] spark profile not saved within {} ms (file {})", SAVE_WAIT_MILLIS, path)
    }
}

private class ProfileSave(private val before: Set<Path>) {
    private val deadline = Util.getMillis() + SAVE_WAIT_MILLIS
    private var nextPoll = 0L
    private var lastSize = -1L
    private var sameSince = 0L
    var path: Path? = null
        private set
    var settled = false
        private set

    // managedBlock calls this for every task it runs, so the file checks are throttled.
    fun finished(): Boolean {
        val now = Util.getMillis()
        if (settled || now >= deadline) return true
        if (now < nextPoll) return false
        nextPoll = now + POLL_MILLIS
        val file = path ?: (sparkProfiles() - before).firstOrNull() ?: return false
        path = file
        val size = try {
            Files.size(file)
        } catch (_: IOException) {
            return false
        }
        if (size != lastSize) {
            lastSize = size
            sameSince = now
        }
        settled = size > 0 && now - sameSince >= SETTLE_MILLIS
        return settled
    }
}
