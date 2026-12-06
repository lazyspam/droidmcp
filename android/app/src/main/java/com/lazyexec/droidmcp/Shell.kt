package com.lazyexec.droidmcp

import android.os.SystemClock
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.TimeUnit

data class ShellResult(
    val exitCode: Int,
    val stdout: ByteArray,
    val stderr: String,
    val timedOut: Boolean,
    val truncated: Boolean,
) {
    val out: String get() = String(stdout, Charsets.UTF_8)
}

/** Thrown when root is missing or the root manager refused this app. */
class RootUnavailable(msg: String) : Exception(msg)

/** Runs shell commands, as root via `su` by default. The script goes in on stdin, so it needs no extra quoting. */
object Shell {
    private const val MAX_OUTPUT = 32 * 1024 * 1024

    /**
     * Whether `su --mount-master` works (Magisk, KernelSU, APatch). It gives root the phone-wide view of the
     * filesystem; plain `su` inherits our app's view, where Android 11+ hides other apps' data.
     */
    @Volatile var mountMaster: Boolean? = null
        private set

    /** The su command to use. */
    fun suArgv(): List<String> = if (mountMaster == false) listOf("su") else listOf("su", "--mount-master")

    /**
     * Last known root state: null = not checked yet. Only [hasRoot] can set it to true, and only after `su` actually
     * ran `id -u` and printed 0. Any sign that root is gone (no `su`, denied) sets it to false right away.
     */
    @Volatile var rootState: Boolean? = null
        private set(v) {
            val was = field
            field = v
            if (v != was) Log.i(TAG, "root state: $was -> $v")
            if (v == true && was != true) onRootGranted?.invoke()
        }

    /** When [rootState] was last confirmed (elapsedRealtime), so a stale answer gets checked again. */
    @Volatile private var checkedAt = 0L
    /** The last check got no answer in time (root manager still starting at boot, or a prompt left open). */
    @Volatile private var lastCheckTimedOut = false
    private val checkLock = Any()
    private const val TAG = "DroidMCP"

    /** How long a root answer is trusted before [isRooted] checks again. */
    const val ROOT_TTL_MS = 60_000L

    /** Called (on the shell's thread) each time root becomes available. */
    @Volatile var onRootGranted: (() -> Unit)? = null

    /**
     * Runs a program directly (no su), feeding [stdin] if given. Used for proot and other bundled binaries.
     * Killing the process on timeout is the caller's job via flags like proot's --kill-on-exit.
     */
    fun exec(argv: List<String>, env: Map<String, String> = emptyMap(), timeoutSec: Long = 30, stdin: String? = null,
             removeEnv: List<String> = emptyList()): ShellResult {
        val pb = ProcessBuilder(argv)
        pb.environment().apply { removeEnv.forEach { remove(it) }; putAll(env) }
        val proc = pb.start()
        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val tOut = pump(proc.inputStream, out)
        val tErr = pump(proc.errorStream, err)
        try {
            proc.outputStream.use { if (stdin != null) it.write(stdin.toByteArray()) }
        } catch (_: IOException) {
        }
        val finished = proc.waitFor(timeoutSec, TimeUnit.SECONDS)
        if (!finished) proc.destroyForcibly()
        tOut.join(2000); tErr.join(2000)
        return ShellResult(
            exitCode = if (finished) proc.exitValue() else -1,
            stdout = out.toByteArray(),
            stderr = err.toString(Charsets.UTF_8.name()),
            timedOut = !finished,
            truncated = out.size() >= MAX_OUTPUT,
        )
    }

    fun run(script: String, root: Boolean = true, timeoutSec: Long = 30): ShellResult {
        val r = runOnce(script, root, timeoutSec)
        if (root && mountMaster == null) {
            // First root call tells us whether the flag is understood.
            val unsupported = r.exitCode != 0 && r.out.isEmpty() &&
                Regex("(?i)(unrecognized|invalid|unknown|illegal) option|usage:").containsMatchIn(r.stderr)
            mountMaster = !unsupported
            if (unsupported) return runOnce(script, root, timeoutSec)
        }
        return r
    }

    private fun runOnce(script: String, root: Boolean, timeoutSec: Long): ShellResult {
        val proc = try {
            ProcessBuilder(if (root) suArgv() else listOf("sh")).start()
        } catch (e: IOException) {
            if (root) {
                markNoRoot()
                throw RootUnavailable("Root is not available: `su` was not found. Install Magisk/KernelSU/APatch, or call shell with root=false.")
            }
            throw e
        }
        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val tOut = pump(proc.inputStream, out)
        val tErr = pump(proc.errorStream, err)
        try {
            // Kill the whole command tree on timeout: `timeout` is in toybox on Android 7+.
            // Without it, destroying `su` can leave the command running as root.
            val wrapped = "if command -v timeout >/dev/null 2>&1; then exec timeout -s KILL $timeoutSec sh -c ${q(script)}; " +
                "else $script\nfi"
            proc.outputStream.use { it.write((wrapped + "\n").toByteArray()) }
        } catch (_: IOException) {
            // su exited before reading stdin (usually: access denied). Exit code and stderr below say why.
        }
        val finished = proc.waitFor(timeoutSec + 5, TimeUnit.SECONDS)
        if (!finished) proc.destroyForcibly()
        tOut.join(2000); tErr.join(2000)
        val code = if (finished) proc.exitValue() else -1
        val stderr = err.toString(Charsets.UTF_8.name())
        if (root && looksDenied(code, stderr, out.size())) {
            markNoRoot()
            throw RootUnavailable("Root access was denied. Open your root manager (Magisk/KernelSU/APatch) and grant superuser to DroidMCP.")
        }
        // Deliberately no `rootState = true` here: a leftover or stub `su` can exit with any code without giving
        // root, which made the app report root after it was removed. Only hasRoot() decides that root works.
        return ShellResult(
            exitCode = code,
            stdout = out.toByteArray(),
            stderr = stderr,
            // 124/137 = killed by `timeout`
            timedOut = !finished || code == 124 || code == 137,
            truncated = out.size() >= MAX_OUTPUT,
        )
    }

    /**
     * Checks root for real right now: `su` must run `id -u` and print 0. Updates [rootState].
     * Concurrent callers share one check instead of each spawning `su`.
     */
    fun hasRoot(): Boolean {
        val startedAt = SystemClock.elapsedRealtime()
        synchronized(checkLock) {
            // Another thread finished a check while we waited for the lock: use its answer.
            if (checkedAt >= startedAt) return rootState == true
            var timedOut = false
            val ok = try {
                val r = run("id -u", root = true, timeoutSec = 20)
                timedOut = r.timedOut
                r.exitCode == 0 && r.out.trim().lines().lastOrNull()?.trim() == "0"
            } catch (_: Exception) {
                false
            }
            lastCheckTimedOut = timedOut
            checkedAt = SystemClock.elapsedRealtime()
            rootState = ok
            return ok
        }
    }

    /**
     * Root, from the cached answer when it is younger than [maxAgeMs], otherwise checked again. Use this instead of
     * `rootState ?: hasRoot()`, which trusted the first answer for the whole life of the process.
     */
    fun isRooted(maxAgeMs: Long = ROOT_TTL_MS): Boolean {
        val s = rootState
        val ttl = if (lastCheckTimedOut) minOf(maxAgeMs, 10_000L) else maxAgeMs
        if (s != null && SystemClock.elapsedRealtime() - checkedAt < ttl) return s
        return hasRoot()
    }

    private fun markNoRoot() {
        lastCheckTimedOut = false
        checkedAt = SystemClock.elapsedRealtime()
        rootState = false
        // `--mount-master` support is re-detected if root comes back (possibly a different root manager).
        mountMaster = null
    }

    /** Single-quote a string for sh. */
    fun q(s: String): String = "'" + s.replace("'", "'\\''") + "'"

    private fun looksDenied(code: Int, stderr: String, outSize: Int): Boolean {
        if (code == 0 || outSize > 0) return false
        val s = stderr.lowercase()
        return s.contains("permission denied") && (s.contains("su:") || s.trim() == "permission denied") ||
            s.contains("not allowed to su") || s.contains("access denied")
    }

    private fun pump(input: InputStream, sink: ByteArrayOutputStream) = Thread {
        val buf = ByteArray(64 * 1024)
        try {
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                if (sink.size() < MAX_OUTPUT) sink.write(buf, 0, minOf(n, MAX_OUTPUT - sink.size()))
            }
        } catch (_: Exception) {
        }
    }.apply { isDaemon = true; start() }
}
