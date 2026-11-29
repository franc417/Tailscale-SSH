package io.github.franc417.mesh

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Asks Termux to run a command (Termux's RUN_COMMAND intent). Two things have to be true on the phone, and the screen that uses this
 * explains both: Mesh holds the "Run commands in Termux" permission, and Termux has `allow-external-apps=true` in
 * ~/.termux/termux.properties.
 */
object TermuxBridge {
    const val PACKAGE = "com.termux"
    const val PERMISSION = "com.termux.permission.RUN_COMMAND"
    const val BIN = "/data/data/com.termux/files/usr/bin"
    const val HOME = "/data/data/com.termux/files/home"
    const val MESHPHONE = "$BIN/meshphone"

    /** What to paste into Termux once so it accepts commands from other apps; Termux must be closed and opened again after it. */
    const val ALLOW_COMMAND = "mkdir -p ~/.termux && grep -qs '^allow-external-apps' ~/.termux/termux.properties || echo 'allow-external-apps=true' >> ~/.termux/termux.properties"

    /** Runs in a visible Termux terminal the first time: gets meshphone and runs its one-time setup, whose questions are answered there. */
    const val SETUP_SCRIPT = "pkg install -y python git || { echo 'pkg install failed'; exit 1; }\n" +
        "D=\"\$HOME/Tailscale-SSH\"\n" +
        "if [ -d \"\$D/.git\" ]; then git -C \"\$D\" pull -q; else git clone -q https://github.com/franc417/Tailscale-SSH \"\$D\" || exit 1; fi\n" +
        "python3 \"\$D/meshphone.py\" setup\n" +
        "echo; echo 'Go back to Mesh when it says it works.'; read -r _\n"

    /** Quietly brings meshphone up to date (the launcher runs the clone's own file, so pulling is the whole update). */
    const val UPDATE_SCRIPT = "git -C \"\$HOME/Tailscale-SSH\" pull -q"

    data class Result(val exitCode: Int, val stdout: String, val stderr: String, val error: String)

    private val waiting = ConcurrentHashMap<Int, (Result) -> Unit>()
    private val nextId = AtomicInteger(1)

    fun installed(context: Context): Boolean = try {
        context.packageManager.getPackageInfo(PACKAGE, 0)
        true
    } catch (e: PackageManager.NameNotFoundException) {
        false
    }

    fun permitted(context: Context): Boolean = context.checkSelfPermission(PERMISSION) == PackageManager.PERMISSION_GRANTED

    /**
     * Starts [path] with [args] in Termux. [visible] opens a terminal session you can watch and type into; otherwise it runs quietly and
     * [onResult] (on the main thread) gets what it printed. Returns false when Android or Termux refused to take the command at all.
     */
    fun run(context: Context, path: String, args: List<String>, visible: Boolean, onResult: ((Result) -> Unit)? = null): Boolean {
        val intent = Intent("com.termux.RUN_COMMAND").setClassName(PACKAGE, "com.termux.app.RunCommandService")
            .putExtra("com.termux.RUN_COMMAND_PATH", path)
            .putExtra("com.termux.RUN_COMMAND_ARGUMENTS", args.toTypedArray())
            .putExtra("com.termux.RUN_COMMAND_WORKDIR", HOME)
            .putExtra("com.termux.RUN_COMMAND_BACKGROUND", !visible)
            .putExtra("com.termux.RUN_COMMAND_SESSION_ACTION", "0")   // a new session, brought to the front
        var id = -1
        if (onResult != null) {
            id = nextId.getAndIncrement()
            waiting[id] = onResult
            val back = Intent(context, TermuxResultReceiver::class.java).putExtra(TermuxResultReceiver.EXTRA_ID, id)
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
            intent.putExtra("com.termux.RUN_COMMAND_PENDING_INTENT", PendingIntent.getBroadcast(context, id, back, flags))
        }
        return try {
            context.startService(intent) != null
        } catch (e: Exception) {      // SecurityException (no permission), IllegalStateException (background start), and whatever else a vendor adds
            if (id >= 0) waiting.remove(id)
            false
        }
    }

    /** Called by [TermuxResultReceiver]. */
    internal fun deliver(id: Int, result: Result) {
        waiting.remove(id)?.invoke(result)
    }

    /** Forgets a request nobody is waiting for any more (the screen was closed). */
    fun forget() {
        waiting.clear()
    }
}
