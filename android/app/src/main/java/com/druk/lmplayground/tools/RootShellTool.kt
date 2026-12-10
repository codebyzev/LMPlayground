package com.druk.lmplayground.tools

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.druk.llamacpp.tools.Tool
import com.druk.lmplayground.R
import org.json.JSONObject
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger

/**
 * "AI root shell": lets the loaded model run shell commands as root (via the
 * `su` binary from Magisk / KernelSU) and read their output, like a developer
 * at an `adb shell` prompt.
 *
 * Coding-friendly behaviour:
 *  - Multi-line scripts, pipes, heredocs and `&&` chains all work: the
 *    command is saved as a script and run by a root `sh`, so it needs no
 *    extra quoting.
 *  - The working directory carries over between calls (`cd` sticks), and
 *    the result always reports the current directory and exit code.
 *  - stdout and stderr are merged in order; long output keeps its head and
 *    tail so errors at the end aren't lost.
 *  - Per-call timeout (default 60 s, up to 10 min) and Stop kill the process.
 *
 * Safety: with "Ask before each root command" on (the default), every command
 * is shown in a notification with Run / Block buttons, and nothing runs until
 * the user taps Run. Approval works from any app, since the model may be in
 * the middle of operating another app when it asks.
 */
class RootShellTool(private val context: Context) : Tool {

    override val name = NAME

    override val description =
        "Run shell commands as ROOT on this Android phone (like 'adb shell' with su) and get the output. " +
            "You really have this access; never say you can't run commands, call this tool. " +
            "Multi-line scripts, pipes, &&, heredocs and loops work. The working directory persists between calls. " +
            "Useful commands: ls, cat, find, grep, sed, cp, mv, mkdir, chmod; pm list packages / pm install / pm uninstall; " +
            "am start -n pkg/activity; settings get|put system|secure|global KEY; cmd; dumpsys; getprop/setprop; " +
            "input tap X Y / input text 'hi' / input keyevent KEYCODE_HOME; screencap -p /sdcard/s.png; logcat -d -t 100; " +
            "svc wifi|data enable|disable; ps -A; kill. To write a program, create the file with a heredoc " +
            "(cat > /data/local/tmp/x.sh <<'EOF' ... EOF) then run it. Check the exit code and output after each step. " +
            "Avoid commands that wipe data, format partitions, or modify /system, boot or recovery unless the user explicitly asked."

    override val parametersSchema = """
        {"type":"object","properties":{
          "command":{"type":"string","description":"Shell command or multi-line script to run as root."},
          "timeout_seconds":{"type":"integer","description":"Kill the command after this many seconds (default 60, max 600)."},
          "cwd":{"type":"string","description":"Directory to run in. Defaults to the directory left by the previous command (initially /sdcard)."}
        },"required":["command"]}
    """.trimIndent()

    @Volatile private var cwd: String = "/sdcard"
    @Volatile private var running: Process? = null
    @Volatile private var pendingApproval: CompletableFuture<Boolean>? = null

    override fun execute(arguments: String): String {
        val args = try { JSONObject(arguments) } catch (e: Exception) {
            return error("Arguments must be JSON: ${e.message}")
        }
        val command = args.optString("command").trimEnd()
        if (command.isBlank()) return error("'command' is empty")
        val timeout = args.optInt("timeout_seconds", DEFAULT_TIMEOUT_S).coerceIn(1, MAX_TIMEOUT_S)
        val dir = args.optString("cwd").ifBlank { cwd }

        if (requiresApproval(context)) {
            when (val decision = askUser(command, dir)) {
                Approval.APPROVED -> Unit
                Approval.DENIED -> return error("The user blocked this command. Ask them what they want instead, or try a different approach.")
                Approval.TIMED_OUT -> return error("The user didn't approve this command within ${APPROVAL_TIMEOUT_S}s, so it was not run.")
                Approval.NO_NOTIFICATIONS -> return error(
                    "Can't ask the user for approval because notifications are off for LM Playground. " +
                        "Tell the user to allow notifications, or to turn off 'Ask before each root command' in Settings → Tools."
                )
            }
        }
        return run(command, dir, timeout)
    }

    override fun cancelInFlight() {
        pendingApproval?.complete(false)
        running?.destroyForcibly()
    }

    // --- running ------------------------------------------------------------

    private fun run(command: String, dir: String, timeoutS: Int): String {
        // The script goes into a file that root's sh runs with stdin closed,
        // so commands that read stdin can't swallow the rest of the script,
        // and quoting inside the command needs no escaping at all.
        val script = File(context.cacheDir, "root_shell_cmd.sh")
        try {
            script.writeText(
                "cd ${shellQuote(dir)} 2>/dev/null || cd /\n" +
                    command + "\n" +
                    "__lmp_rc=\$?\n" +
                    "echo; echo \"$MARKER\$__lmp_rc $MARKER\$(pwd)\"\n"
            )
        } catch (e: Exception) {
            return error("Couldn't prepare the command: ${e.message}")
        }
        val process = try {
            ProcessBuilder("su", "-c", "sh ${shellQuote(script.absolutePath)} </dev/null")
                .redirectErrorStream(true)
                .start()
        } catch (e: Exception) {
            return error(
                "Root is not available (${e.message}). The phone needs Magisk/KernelSU, and LM Playground must be " +
                    "granted superuser access in the Magisk app."
            )
        }
        try { process.outputStream.close() } catch (_: Exception) {}
        running = process
        val started = System.currentTimeMillis()
        val output = StringBuilder()
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().use { r ->
                    val buf = CharArray(4096)
                    while (true) {
                        val n = r.read(buf)
                        if (n < 0) break
                        synchronized(output) {
                            if (output.length < CAPTURE_LIMIT) output.appendRange(buf, 0, n)
                        }
                    }
                }
            } catch (_: Exception) {
            }
        }.apply { isDaemon = true; start() }

        val finished = process.waitFor(timeoutS.toLong(), TimeUnit.SECONDS)
        if (!finished) process.destroyForcibly()
        reader.join(2_000)
        running = null
        val elapsed = (System.currentTimeMillis() - started) / 1000.0

        var text = synchronized(output) { output.toString() }
        var exitCode: Int? = null
        val markerLine = text.lines().lastOrNull { it.startsWith(MARKER) }
        if (markerLine != null) {
            val parts = markerLine.split(" ", limit = 2)
            exitCode = parts.getOrNull(0)?.removePrefix(MARKER)?.toIntOrNull()
            parts.getOrNull(1)?.removePrefix(MARKER)?.takeIf { it.isNotBlank() }?.let { cwd = it }
            text = text.substring(0, text.lastIndexOf(markerLine)).trimEnd()
        } else if (finished) {
            exitCode = process.exitValue()
        }

        val result = JSONObject()
            .put("exit_code", exitCode ?: JSONObject.NULL)
            .put("cwd", cwd)
            .put("seconds", String.format(java.util.Locale.US, "%.1f", elapsed))
            .put("output", clip(text))
        if (!finished) result.put("error", "Timed out after ${timeoutS}s and was killed. Use a larger timeout_seconds or run it in the background with '&'.")
        if (exitCode == 1 && text.contains("Permission denied") && markerLine == null) {
            result.put("hint", "su may have been denied. Grant LM Playground superuser access in the Magisk app.")
        }
        return result.toString()
    }

    private fun clip(s: String): String {
        if (s.length <= OUTPUT_LIMIT) return s
        val head = s.take(OUTPUT_LIMIT * 2 / 5)
        val tail = s.takeLast(OUTPUT_LIMIT * 3 / 5)
        return "$head\n…[${s.length - head.length - tail.length} characters cut; redirect to a file and grep it for details]…\n$tail"
    }

    // --- approval -------------------------------------------------------------

    private enum class Approval { APPROVED, DENIED, TIMED_OUT, NO_NOTIFICATIONS }

    private fun askUser(command: String, dir: String): Approval {
        val nm = NotificationManagerCompat.from(context)
        val canPost = nm.areNotificationsEnabled() &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        if (!canPost) return Approval.NO_NOTIFICATIONS
        ensureChannel(context)

        val id = NEXT_ID.incrementAndGet()
        val future = CompletableFuture<Boolean>()
        PENDING[id] = future
        pendingApproval = future

        fun action(approve: Boolean): PendingIntent = PendingIntent.getBroadcast(
            context, id * 2 + if (approve) 1 else 0,
            Intent(context, RootApprovalReceiver::class.java)
                .putExtra(EXTRA_ID, id)
                .putExtra(EXTRA_APPROVE, approve),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        val shown = if (command.length > 3_000) command.take(3_000) + "\n…" else command
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(context.getString(R.string.root_approval_title))
            .setContentText(command.lineSequence().first().take(120))
            .setStyle(NotificationCompat.BigTextStyle().bigText("# in $dir\n$shown"))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setOngoing(true)
            .setAutoCancel(false)
            .addAction(0, context.getString(R.string.root_approval_run), action(true))
            .addAction(0, context.getString(R.string.root_approval_block), action(false))
            .build()
        try {
            nm.notify(NOTIFICATION_TAG, id, notification)
        } catch (_: SecurityException) {
            PENDING.remove(id)
            return Approval.NO_NOTIFICATIONS
        }

        return try {
            if (future.get(APPROVAL_TIMEOUT_S, TimeUnit.SECONDS)) Approval.APPROVED else Approval.DENIED
        } catch (_: TimeoutException) {
            Approval.TIMED_OUT
        } catch (_: Exception) {
            Approval.DENIED
        } finally {
            PENDING.remove(id)
            pendingApproval = null
            nm.cancel(NOTIFICATION_TAG, id)
        }
    }

    private fun error(message: String) = JSONObject().put("error", message).toString()

    companion object {
        const val NAME = "root_shell"
        private const val MARKER = "__LMP_DONE__"
        private const val DEFAULT_TIMEOUT_S = 60
        private const val MAX_TIMEOUT_S = 600
        private const val APPROVAL_TIMEOUT_S = 180L
        private const val OUTPUT_LIMIT = 8_000
        private const val CAPTURE_LIMIT = 2_000_000
        private const val CHANNEL_ID = "root_shell_approval"
        private const val NOTIFICATION_TAG = "root_shell"
        private const val PREFS = "agent_tools"
        private const val KEY_CONFIRM = "root_shell_confirm"
        internal const val EXTRA_ID = "id"
        internal const val EXTRA_APPROVE = "approve"

        private val NEXT_ID = AtomicInteger(1000)
        internal val PENDING = ConcurrentHashMap<Int, CompletableFuture<Boolean>>()

        /** "Ask before each root command" setting; on unless the user turns it off. */
        fun requiresApproval(context: Context): Boolean =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_CONFIRM, true)

        fun setRequiresApproval(context: Context, value: Boolean) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_CONFIRM, value).apply()
        }

        /** True when an `su` binary is on the usual paths (doesn't prompt Magisk). */
        fun suPresent(): Boolean = listOf(
            "/system/bin/su", "/system/xbin/su", "/sbin/su", "/debug_ramdisk/su", "/data/adb/ksu/bin/su",
        ).any { File(it).exists() } ||
            (System.getenv("PATH") ?: "").split(':').any { File(it, "su").exists() }

        private fun ensureChannel(context: Context) {
            val nm = context.getSystemService(NotificationManager::class.java)
            if (nm.getNotificationChannel(CHANNEL_ID) != null) return
            nm.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    context.getString(R.string.root_approval_channel),
                    NotificationManager.IMPORTANCE_HIGH,
                ).apply { description = context.getString(R.string.root_approval_channel_desc) }
            )
        }

        private fun shellQuote(s: String) = "'" + s.replace("'", "'\\''") + "'"
    }
}

/** Receives the Run / Block taps from the approval notification. */
class RootApprovalReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.getIntExtra(RootShellTool.EXTRA_ID, -1)
        val approve = intent.getBooleanExtra(RootShellTool.EXTRA_APPROVE, false)
        RootShellTool.PENDING[id]?.complete(approve)
        NotificationManagerCompat.from(context).cancel("root_shell", id)
    }
}
