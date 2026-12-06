package com.lazyexec.droidmcp

import android.content.Context
import android.os.Build
import android.system.Os
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedInputStream
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream

/**
 * A full Alpine Linux userland inside the app, run with proot. Needs neither root nor Termux.
 *
 * The proot binaries ship in the APK as lib*.so (from Termux's proot package), because since Android 10
 * apps may only execute files from their native library directory, not from their data directory.
 * proot's loader then runs the Alpine binaries from the data directory on its behalf.
 */
/** Linux distributions DroidMCP can download and run. */
enum class Distro(
    val id: String, val label: String, val sizeHint: String, val blurb: String,
    /** One sentence for the download screen. */
    val about: String,
    /** How to install packages, e.g. `apk add <package>`. */
    val install: String,
    @androidx.annotation.DrawableRes val icon: Int,
    /** Official Docker Hub image ("repo:tag") the rootfs comes from, or null for a distro with its own download. */
    internal val image: String? = null,
) {
    ALPINE("alpine", "Alpine Linux", "3 MB", "Tiny and fast · apk",
        "A tiny, fast Linux with apk: git, python, node and thousands more packages.",
        "apk add", R.drawable.ic_session_alpine),
    UBUNTU("ubuntu", "Ubuntu 26.04", "30 MB", "Runs most prebuilt Linux software · apt",
        "Full Ubuntu with apt. Runs prebuilt Linux software that Alpine can't (official Node, Bun, Python wheels, VS Code server).",
        "apt install", R.drawable.ic_session_ubuntu),
    DEBIAN("debian", "Debian", "30 MB", "Stable and conservative · apt",
        "Debian stable with apt: the base of Ubuntu, with fewer extras and very stable packages.",
        "apt install", R.drawable.ic_session_debian, image = "library/debian:stable-slim"),
    FEDORA("fedora", "Fedora", "70 MB", "Newest packages · dnf",
        "Fedora with dnf: recent compilers, languages and libraries soon after they are released.",
        "dnf install", R.drawable.ic_session_fedora, image = "library/fedora:latest"),
    KALI("kali", "Kali Linux", "55 MB", "Security and pentest tools · apt",
        "Kali rolling with apt. Starts minimal: add tools with apt install nmap, sqlmap, or kali-linux-headless for the full set.",
        "apt install", R.drawable.ic_session_kali, image = "kalilinux/kali-rolling:latest");

    /** apt-based: needs the apt-under-proot fixes. */
    internal val apt: Boolean get() = install.startsWith("apt")

    companion object {
        fun of(id: String?): Distro? = entries.firstOrNull { it.id.equals(id?.trim(), ignoreCase = true) }
    }
}

class LinuxEnv(private val ctx: Context, val distro: Distro = Distro.ALPINE) {
    // Alpine keeps its original location so existing installs carry over.
    private val base = File(ctx.filesDir, if (distro == Distro.ALPINE) "linux" else "linux-${distro.id}")
    val rootfs = File(base, "rootfs")
    private val tmp = File(base, "tmp")
    private val ready = File(base, ".installed")
    private val nativeDir = File(ctx.applicationInfo.nativeLibraryDir)
    private val lock = locks.getValue(distro)

    // Check real directories, not symlinks like bin/sh (absolute links resolve against Android's own /bin).
    val installed: Boolean get() = ready.isFile && File(rootfs, "etc").isDirectory && File(rootfs, "usr/bin").isDirectory

    /** Version recorded at install time. */
    val version: String get() = runCatching { ready.readText().trim() }.getOrDefault("")

    /** Disk used, in bytes (walks the tree; call off the main thread). */
    fun sizeBytes(): Long = if (!base.exists()) 0 else base.walkTopDown().onEnter { !java.nio.file.Files.isSymbolicLink(it.toPath()) }
        .filter { it.isFile && !java.nio.file.Files.isSymbolicLink(it.toPath()) }.sumOf { it.length() }

    /** Removes the distro and everything installed in it. */
    fun uninstall() = synchronized(lock) {
        ready.delete()
        base.deleteRecursively()
    }

    private fun arch(): String {
        for (abi in Build.SUPPORTED_ABIS) {
            val a = when (distro) {
                Distro.ALPINE -> when (abi) { "arm64-v8a" -> "aarch64"; "x86_64" -> "x86_64"; "armeabi-v7a" -> "armv7"; else -> null }
                Distro.UBUNTU -> when (abi) { "arm64-v8a" -> "arm64"; "x86_64" -> "amd64"; "armeabi-v7a" -> "armhf"; else -> null }
                // Docker platform names; 32-bit ARM is "arm" + variant "v7".
                else -> when (abi) { "arm64-v8a" -> "arm64"; "x86_64" -> "amd64"; "armeabi-v7a" -> "arm/v7"; else -> null }
            }
            if (a != null) return a
        }
        throw ToolError("Unsupported CPU (${Build.SUPPORTED_ABIS.joinToString()}) for ${distro.label}.")
    }

    /** One file to download and unpack: a gzip'd tarball, its SHA-256 if known, and request headers. */
    private class Part(val url: String, val sha256: String?, val headers: Map<String, String> = emptyMap(), val name: String = url.substringAfterLast('/'))

    /** What to download: the parts, unpacked in order (container image layers), and the version to record. */
    private class Plan(val parts: List<Part>, val version: String)

    private fun locate(http: OkHttpClient, arch: String, progress: (String) -> Unit): Plan {
        progress("Finding the latest ${distro.label} release for $arch…")
        distro.image?.let { return dockerLocate(http, it, arch) }
        val (url, sha, version) = when (distro) {
            Distro.ALPINE -> {
                val mirror = "https://dl-cdn.alpinelinux.org/alpine/latest-stable/releases/$arch"
                val yaml = get(http, "$mirror/latest-releases.yaml").use { it.bufferedReader().readText() }
                val block = yaml.split("\n-").firstOrNull { it.contains("flavor: alpine-minirootfs") }
                    ?: throw ToolError("Couldn't find a minirootfs in Alpine's release list.")
                val file = Regex("file:\\s*(\\S+)").find(block)?.groupValues?.get(1) ?: throw ToolError("Malformed Alpine release list.")
                val sha = Regex("sha256:\\s*([0-9a-f]{64})").find(block)?.groupValues?.get(1)
                val version = Regex("version:\\s*(\\S+)").find(block)?.groupValues?.get(1) ?: "?"
                Triple("$mirror/$file", sha, version)
            }
            Distro.UBUNTU -> {
                val dir = "https://cdimage.ubuntu.com/ubuntu-base/releases/26.04/release"
                val sums = get(http, "$dir/SHA256SUMS").use { it.bufferedReader().readText() }
                // Lines look like: "<sha> *ubuntu-base-26.04.1-base-arm64.tar.gz". Pick the newest point release.
                val re = Regex("^([0-9a-f]{64}) \\*?(ubuntu-base-(26\\.04(?:\\.(\\d+))?)-base-$arch\\.tar\\.gz)$", RegexOption.MULTILINE)
                val best = re.findAll(sums).maxByOrNull { it.groupValues[4].toIntOrNull() ?: 0 }
                    ?: throw ToolError("No Ubuntu Base image for $arch in Ubuntu's release list.")
                Triple("$dir/${best.groupValues[2]}", best.groupValues[1], best.groupValues[3])
            }
            else -> throw IllegalStateException("${distro.id} has no download source")
        }
        return Plan(listOf(Part(url, sha)), version)
    }

    /**
     * An official image from Docker Hub, pulled anonymously the way `docker pull` does: a token, the multi-arch index,
     * this CPU's manifest, then its layers. Each layer is addressed by its SHA-256, which is checked after download.
     */
    private fun dockerLocate(http: OkHttpClient, image: String, arch: String): Plan {
        val repo = image.substringBefore(':')
        val tag = image.substringAfter(':', "latest")
        val (cpu, variant) = arch.split('/').let { it[0] to it.getOrNull(1) }
        val token = try {
            org.json.JSONObject(text(http, "https://auth.docker.io/token?service=registry.docker.io&scope=repository:$repo:pull"))
                .getString("token")
        } catch (e: org.json.JSONException) {
            throw ToolError("Docker Hub sent an unexpected login reply: ${e.message}")
        }
        val auth = mapOf("Authorization" to "Bearer $token")
        val reg = "https://registry-1.docker.io/v2/$repo"
        val index = org.json.JSONObject(text(http, "$reg/manifests/$tag", auth + ("Accept" to INDEX_TYPES)))
        val manifest = if (index.has("manifests")) {
            val list = index.getJSONArray("manifests")
            val pick = (0 until list.length()).map { list.getJSONObject(it) }.firstOrNull { m ->
                val p = m.optJSONObject("platform") ?: return@firstOrNull false
                p.optString("os") == "linux" && p.optString("architecture") == cpu &&
                    (variant == null || p.optString("variant") == variant)
            } ?: throw ToolError("${distro.label} has no image for this phone's CPU ($arch).")
            org.json.JSONObject(text(http, "$reg/manifests/${pick.getString("digest")}", auth + ("Accept" to MANIFEST_TYPES)))
        } else index
        val layers = manifest.getJSONArray("layers")
        val parts = (0 until layers.length()).map { i ->
            val l = layers.getJSONObject(i)
            val type = l.optString("mediaType")
            if (!type.endsWith("gzip")) throw ToolError("${distro.label}'s image uses a layer format DroidMCP can't unpack yet ($type).")
            val digest = l.getString("digest")
            if (!digest.startsWith("sha256:")) throw ToolError("Unexpected layer digest in ${distro.label}'s image: $digest")
            Part("$reg/blobs/$digest", digest.removePrefix("sha256:"), auth, "${distro.id} layer ${i + 1}/${layers.length()}")
        }
        if (parts.isEmpty()) throw ToolError("${distro.label}'s image has no layers.")
        val short = manifest.optJSONObject("config")?.optString("digest")?.removePrefix("sha256:")?.take(12).orEmpty()
        return Plan(parts, if (short.isEmpty()) tag else "$tag ($short)")
    }

    private fun text(http: OkHttpClient, url: String, headers: Map<String, String> = emptyMap()): String =
        get(http, url, headers).use { it.bufferedReader().readText() }

    /**
     * Downloads and unpacks the distro. Safe to call again; does nothing if already installed unless [force].
     * One setup per distro at a time, even across [LinuxEnv] instances (the AI and the Settings screen each make their own).
     */
    fun setup(force: Boolean = false, progress: (String) -> Unit = {}): String = synchronized(lock) { setupLocked(force, progress) }

    private fun setupLocked(force: Boolean, progress: (String) -> Unit): String {
        if (installed && !force) return "${distro.label} is already installed."
        val proot = File(nativeDir, "libproot.so")
        if (!proot.exists()) throw ToolError("proot is missing from this build (${nativeDir.path}). Reinstall the app.")

        val arch = arch()
        val http = OkHttpClient.Builder().connectTimeout(20, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).build()
        val plan = locate(http, arch, progress)
        base.mkdirs()
        val archives = ArrayList<File>()
        try {
            for ((i, part) in plan.parts.withIndex()) {
                progress("Downloading ${part.name}…")
                val archive = File(base, "rootfs-$i.tar.gz.part")
                val digest = MessageDigest.getInstance("SHA-256")
                get(http, part.url, part.headers).use { input ->
                    archive.outputStream().use { out ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            digest.update(buf, 0, n)
                            out.write(buf, 0, n)
                        }
                    }
                }
                archives += archive
                val got = digest.digest().joinToString("") { "%02x".format(it) }
                if (part.sha256 != null && got != part.sha256) {
                    throw ToolError("Download corrupted: SHA-256 mismatch for ${part.name}. Try again.")
                }
            }

            progress("Unpacking…")
            ready.delete()
            if (rootfs.exists()) rootfs.deleteRecursively()
            rootfs.mkdirs()
            try {
                for (archive in archives) {
                    archive.inputStream().use { Tar.extract(GZIPInputStream(BufferedInputStream(it)), rootfs) }
                    // Container layers mark deleted files with ".wh.<name>"; apply them before the next layer.
                    if (archives.size > 1) applyWhiteouts(rootfs)
                }
            } catch (e: Exception) {
                rootfs.deleteRecursively()
                throw ToolError("Unpacking ${distro.label} failed: ${e.message}")
            }
        } finally {
            archives.forEach { it.delete() }
        }
        val version = plan.version

        configure()

        progress("Checking that it runs…")
        val check = run(". /etc/os-release && echo \"\$PRETTY_NAME\"", 60)
        if (check.exitCode != 0) {
            throw ToolError("${distro.label} unpacked but won't run under proot (exit ${check.exitCode}): ${check.stderr.take(1500)}")
        }
        ready.writeText(version)
        val hint = when {
            distro.apt -> "`apt update && apt install -y python3 git`"
            distro == Distro.FEDORA -> "`dnf install -y python3 git`"
            else -> "`apk add python3 git`"
        }
        return "Installed ${check.out.trim()} ($arch). Install packages with $hint."
    }

    /** Fixes a fresh rootfs for life under proot on Android. */
    private fun configure() {
        // Android has no /etc/resolv.conf: give the distro its own DNS. (resolv.conf may be a dangling symlink.)
        File(rootfs, "etc/resolv.conf").let { it.delete(); it.writeText("nameserver 1.1.1.1\nnameserver 8.8.8.8\n") }
        File(rootfs, "etc/hosts").writeText("127.0.0.1 localhost\n127.0.1.1 droidmcp\n::1 localhost ip6-localhost ip6-loopback\n")
        File(rootfs, "root").mkdirs()
        File(rootfs, "tmp").mkdirs()
        tmp.mkdirs()
        // Name Android's supplementary groups (inet, net_raw, …) so tools don't warn about unknown group IDs.
        File(rootfs, "etc/group").let { g ->
            if (g.isFile && !g.readText().contains("aid_inet")) {
                g.appendText("aid_inet:x:3003:root\naid_net_raw:x:3004:root\naid_sdcard_rw:x:1015:root\naid_everybody:x:9997:root\n")
            }
        }
        File(rootfs, "etc/hostname").writeText("droidmcp\n")
        if (distro.apt) {
            // apt drops to the _apt user for downloads; that can't work under proot's fake root.
            File(rootfs, "etc/apt/apt.conf.d").mkdirs()
            File(rootfs, "etc/apt/apt.conf.d/99droidmcp").writeText(
                "APT::Sandbox::User \"root\";\nAcquire::Retries \"3\";\nDpkg::Use-Pty \"0\";\n")
        }
        if (distro == Distro.FEDORA) {
            // dnf's progress bars garble a non-tty pipe, and weak deps double the download size on a phone.
            File(rootfs, "etc/dnf").mkdirs()
            val conf = File(rootfs, "etc/dnf/dnf.conf")
            val cur = if (conf.isFile) conf.readText() else "[main]\n"
            if (!cur.contains("install_weak_deps")) conf.writeText(cur.trimEnd() + "\ninstall_weak_deps=False\n")
        }
    }

    /** Runs a shell command inside the distro. */
    fun run(command: String, timeoutSec: Long): ShellResult {
        val (argv, env) = invocation(command)
        return Shell.exec(argv, env, timeoutSec, removeEnv = listOf("LD_PRELOAD"))
    }

    /** The proot command line and environment that run [command] inside Alpine. */
    fun invocation(command: String, workdir: String = "/root"): Pair<List<String>, Map<String, String>> {
        tmp.mkdirs()
        val fixes = prepareRuntime()
        val argv = mutableListOf(
            File(nativeDir, "libproot.so").path,
            "--kill-on-exit",
            "--link2symlink",
            // System V shared memory/semaphores (PostgreSQL, some Python libs) and memfd/shm_open on Android's kernel.
            "--sysvipc",
            "--ashmem-memfd",
            "-0",
            "-r", rootfs.path,
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
            // Bash process substitution and friends expect these.
            "-b", "/proc/self/fd:/dev/fd", "-b", "/proc/self/fd/0:/dev/stdin",
            "-b", "/proc/self/fd/1:/dev/stdout", "-b", "/proc/self/fd/2:/dev/stderr",
        )
        // Share phone storage when the app can see it.
        for (p in listOf("/sdcard", "/storage")) if (File(p).exists()) argv += listOf("-b", p)
        argv += fixes
        argv += listOf(
            "-w", workdir,
            "/usr/bin/env", "-i",
            "HOME=/root", "USER=root", "LANG=C.UTF-8", "TERM=xterm-256color",
            "PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin",
            "TMPDIR=/tmp",
            "TZ=${java.util.TimeZone.getDefault().id}",
            "/bin/sh", "-lc", command,
        )
        val env = mutableMapOf(
            "PROOT_TMP_DIR" to tmp.path,
            "PROOT_LOADER" to File(nativeDir, "libproot-loader.so").path,
            "LD_LIBRARY_PATH" to nativeDir.path,
        )
        File(nativeDir, "libproot-loader32.so").takeIf { it.exists() }?.let { env["PROOT_LOADER_32"] = it.path }
        return argv to env
    }

    /**
     * Small fixes applied before every start, also to distros installed by older versions. Returns extra proot binds.
     * - DNS: the phone's current DNS servers (networks that block public DNS still work), public ones as fallback.
     * - /etc/mtab, the time zone, and a /dev/shm that programs can actually write to.
     * - /proc files Android hides from apps (stat, loadavg, uptime, version, vmstat): without them top, ps, free,
     *   uptime and many build tools fail. Each is replaced by a plausible stand-in only when the real one is unreadable.
     */
    private fun prepareRuntime(): List<String> {
        val binds = ArrayList<String>()
        runCatching {
            val dns = phoneDns().map { "nameserver $it" } + listOf("nameserver 1.1.1.1", "nameserver 8.8.8.8")
            val f = File(rootfs, "etc/resolv.conf")
            val want = dns.distinct().take(3).joinToString("\n", postfix = "\n")
            if (java.nio.file.Files.isSymbolicLink(f.toPath()) || !f.isFile || f.readText() != want) { f.delete(); f.writeText(want) }
        }
        runCatching {
            val mtab = File(rootfs, "etc/mtab")
            if (!mtab.exists() && !java.nio.file.Files.isSymbolicLink(mtab.toPath())) Os.symlink("/proc/self/mounts", mtab.path)
        }
        runCatching {
            val tz = java.util.TimeZone.getDefault().id
            val zone = File(rootfs, "usr/share/zoneinfo/$tz")
            val lt = File(rootfs, "etc/localtime")
            if (zone.isFile && (!java.nio.file.Files.isSymbolicLink(lt.toPath()) || Os.readlink(lt.path) != "/usr/share/zoneinfo/$tz")) {
                lt.delete(); Os.symlink("/usr/share/zoneinfo/$tz", lt.path)
            }
            File(rootfs, "etc/timezone").writeText("$tz\n")
        }
        val shm = File(tmp, "shm").apply { mkdirs() }
        binds += listOf("-b", "${shm.path}:/dev/shm")

        val fake = File(base, "proc").apply { mkdirs() }
        for ((name, content) in fakeProc()) {
            if (readable("/proc/$name")) continue
            val f = File(fake, name)
            runCatching { f.writeText(content) }.onSuccess { binds += listOf("-b", "${f.path}:/proc/$name") }
        }
        return binds
    }

    private fun phoneDns(): List<String> = runCatching {
        val cm = ctx.getSystemService(android.net.ConnectivityManager::class.java)
        cm.getLinkProperties(cm.activeNetwork)?.dnsServers.orEmpty()
            .mapNotNull { it.hostAddress?.substringBefore('%') }
            // Link-local IPv6 resolvers need an interface scope that resolv.conf in the guest can't express.
            .filterNot { it.startsWith("fe80") }
    }.getOrDefault(emptyList())

    /** Actually opening it: Android's SELinux denies reads that File.canRead() reports as allowed. */
    private fun readable(path: String): Boolean = runCatching { java.io.FileInputStream(path).use { it.read() }; true }.getOrDefault(false)

    private fun fakeProc(): Map<String, String> {
        val cpus = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
        val up = android.os.SystemClock.elapsedRealtime() / 1000.0
        // jiffies (USER_HZ = 100) since boot, split as mostly idle so tools show a calm machine instead of garbage.
        val j = (up * 100).toLong()
        val cpuLine = { label: String, n: Int -> "$label ${j * n / 20} 0 ${j * n / 40} ${j * n * 37 / 40} ${j * n / 200} 0 ${j * n / 400} 0 0 0" }
        val stat = buildString {
            append(cpuLine("cpu ", cpus)).append('\n')
            for (i in 0 until cpus) append(cpuLine("cpu$i", 1)).append('\n')
            append("intr 0\nctxt 0\nbtime ${System.currentTimeMillis() / 1000 - up.toLong()}\n")
            append("processes 1\nprocs_running 1\nprocs_blocked 0\nsoftirq 0 0 0 0 0 0 0 0 0 0 0\n")
        }
        return mapOf(
            "stat" to stat,
            "loadavg" to "0.40 0.30 0.20 1/200 1000\n",
            "uptime" to "%.2f %.2f\n".format(java.util.Locale.US, up, up * cpus * 0.9),
            "version" to "Linux version ${System.getProperty("os.version") ?: "5.10.0"} (droidmcp@android) #1 SMP PREEMPT\n",
            "vmstat" to "nr_free_pages 100000\nnr_inactive_anon 50000\nnr_active_anon 50000\npgpgin 0\npgpgout 0\npswpin 0\npswpout 0\n",
        )
    }

    private fun get(http: OkHttpClient, url: String, headers: Map<String, String> = emptyMap()): InputStream {
        val resp = try {
            // OkHttp drops the Authorization header when a redirect leaves the host (Docker Hub blobs go to a CDN).
            http.newCall(Request.Builder().url(url).apply { headers.forEach { (k, v) -> header(k, v) } }.build()).execute()
        } catch (e: java.net.UnknownHostException) {
            throw ToolError("No internet: can't resolve ${e.message}.")
        } catch (e: java.io.IOException) {
            throw ToolError("Download failed for $url: ${e.message}")
        }
        if (!resp.isSuccessful) {
            resp.close()
            throw ToolError("Download failed: HTTP ${resp.code} for $url")
        }
        return resp.body!!.byteStream()
    }

    /** Applies container-layer deletions: ".wh.name" removes "name"; ".wh..wh..opq" markers are just dropped. */
    private fun applyWhiteouts(dir: File) {
        val marks = dir.walkTopDown().onEnter { !java.nio.file.Files.isSymbolicLink(it.toPath()) }
            .filter { it.name.startsWith(".wh.") }.toList()
        for (m in marks) {
            if (m.name != ".wh..wh..opq") File(m.parentFile, m.name.removePrefix(".wh.")).deleteRecursively()
            m.delete()
        }
    }

    private companion object {
        /** Per distro, shared by every instance: setup and uninstall of the same distro never overlap. */
        val locks: Map<Distro, Any> = Distro.entries.associateWith { Any() }
        const val INDEX_TYPES = "application/vnd.oci.image.index.v1+json, application/vnd.docker.distribution.manifest.list.v2+json, " +
            "application/vnd.oci.image.manifest.v1+json, application/vnd.docker.distribution.manifest.v2+json"
        const val MANIFEST_TYPES = "application/vnd.oci.image.manifest.v1+json, application/vnd.docker.distribution.manifest.v2+json"
    }
}

/** Minimal tar reader: files, directories, symlinks, hardlinks, GNU long names and pax paths. */
object Tar {
    fun extract(input: InputStream, dest: File) {
        val root = dest.canonicalFile
        val header = ByteArray(512)
        var longName: String? = null
        var longLink: String? = null
        val hardlinks = mutableListOf<Pair<File, File>>()
        while (true) {
            if (!readFully(input, header)) break
            if (header.all { it.toInt() == 0 }) break
            var name = str(header, 0, 100)
            val prefix = str(header, 345, 155)
            if (prefix.isNotEmpty() && header[257].toInt() == 'u'.code) name = "$prefix/$name"
            val mode = oct(header, 100, 8).toInt()
            val size = oct(header, 124, 12)
            val type = header[156].toInt().toChar()
            var link = str(header, 157, 100)

            when (type) {
                'L' -> { longName = String(readBytes(input, size), Charsets.UTF_8).trimEnd('\u0000'); continue }
                'K' -> { longLink = String(readBytes(input, size), Charsets.UTF_8).trimEnd('\u0000'); continue }
                'x' -> {
                    val pax = parsePax(String(readBytes(input, size), Charsets.UTF_8))
                    pax["path"]?.let { longName = it }
                    pax["linkpath"]?.let { longLink = it }
                    continue
                }
                'g' -> { skip(input, size); continue }
            }
            longName?.let { name = it }; longName = null
            longLink?.let { link = it }; longLink = null

            val out = inside(root, name)
            when (type) {
                '5' -> { out.mkdirs(); chmod(out, mode) }
                '2' -> {
                    out.parentFile?.mkdirs()
                    out.delete()
                    Os.symlink(link, out.path)
                }
                '1' -> hardlinks += out to inside(root, link, resolveLast = false)
                '0', '\u0000', '7' -> {
                    out.parentFile?.mkdirs()
                    out.delete()
                    out.outputStream().use { o -> copy(input, o, size) }
                    chmod(out, mode)
                }
                else -> skip(input, size) // devices, fifos: not needed in a rootfs
            }
            // Bodies are padded to 512-byte blocks.
            if (type == '0' || type == '\u0000' || type == '7' || type !in "512") skip(input, (512 - size % 512) % 512)
        }
        // Android forbids hardlinks for apps: copy instead.
        for ((link, target) in hardlinks) {
            link.parentFile?.mkdirs()
            link.delete()
            // A hardlink to a symlink becomes the same symlink: copying would read through it, maybe outside the rootfs.
            if (java.nio.file.Files.isSymbolicLink(target.toPath())) {
                Os.symlink(Os.readlink(target.path), link.path)
            } else if (target.exists()) {
                target.copyTo(link, overwrite = true)
                chmod(link, Os.stat(target.path).st_mode and 0x1ff)
            }
        }
    }

    /**
     * [name] under [root]; refuses entries that escape it (../ tricks), for entries and hardlink targets alike.
     * With [resolveLast] false only the parent is resolved: a hardlink may name a symlink whose own target is outside
     * (it is recreated as a symlink, not read through).
     */
    private fun inside(root: File, name: String, resolveLast: Boolean = true): File {
        val plain = File(root, name.trimEnd('/'))
        val f = if (resolveLast || plain.name == "..") plain.canonicalFile else File(plain.parentFile!!.canonicalFile, plain.name)
        if (f != root && !f.path.startsWith(root.path + File.separator)) throw IllegalStateException("unsafe path in archive: $name")
        return plain
    }

    private fun chmod(f: File, mode: Int) = try { Os.chmod(f.path, mode and 0x1ff) } catch (_: Exception) {}

    private fun parsePax(s: String): Map<String, String> {
        val m = HashMap<String, String>()
        for (line in s.split('\n')) {
            val sp = line.indexOf(' ')
            val eq = line.indexOf('=')
            if (sp in 0 until eq) m[line.substring(sp + 1, eq)] = line.substring(eq + 1)
        }
        return m
    }

    private fun str(b: ByteArray, off: Int, len: Int): String {
        var end = off
        while (end < off + len && b[end].toInt() != 0) end++
        return String(b, off, end - off, Charsets.UTF_8)
    }

    private fun oct(b: ByteArray, off: Int, len: Int): Long {
        val s = str(b, off, len).trim()
        return if (s.isEmpty()) 0 else s.toLong(8)
    }

    private fun readFully(input: InputStream, buf: ByteArray): Boolean {
        var read = 0
        while (read < buf.size) {
            val n = input.read(buf, read, buf.size - read)
            if (n < 0) {
                if (read == 0) return false
                throw java.io.EOFException("truncated archive")
            }
            read += n
        }
        return true
    }

    /** Reads a body of [size] bytes plus its padding to 512. */
    private fun readBytes(input: InputStream, size: Long): ByteArray {
        val b = ByteArray(size.toInt())
        readFully(input, b)
        skip(input, (512 - size % 512) % 512)
        return b
    }

    private fun copy(input: InputStream, out: java.io.OutputStream, size: Long) {
        val buf = ByteArray(64 * 1024)
        var left = size
        while (left > 0) {
            val n = input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
            if (n < 0) throw java.io.EOFException("truncated archive")
            out.write(buf, 0, n)
            left -= n
        }
    }

    private fun skip(input: InputStream, n: Long) {
        var left = n
        val buf = ByteArray(8192)
        while (left > 0) {
            val r = input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
            if (r < 0) throw java.io.EOFException("truncated archive")
            left -= r
        }
    }
}
