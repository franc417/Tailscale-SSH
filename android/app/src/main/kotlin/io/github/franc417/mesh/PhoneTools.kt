package io.github.franc417.mesh

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.widget.Toast
import io.github.franc417.mesh.core.vnc.PhoneShareReply

/**
 * The things the "This phone" card offers besides opening the desktop: show it on another computer (Remote Desktop, which Windows has
 * built in), cast the screen, install programs, and what to do when programs crash. All of them go through Termux ([TermuxBridge]).
 */
class PhoneTools(private val activity: Activity) {

    private fun ready(): Boolean {
        if (!TermuxBridge.installed(activity) || !TermuxBridge.permitted(activity)) {
            // The desktop screen explains, step by step, what Termux needs.
            activity.startActivity(Intent(activity, PhoneDesktopActivity::class.java))
            return false
        }
        return true
    }

    private fun copy(label: String, text: String, done: String) {
        val clipboard = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText(label, text))
        Toast.makeText(activity, done, Toast.LENGTH_SHORT).show()
    }

    private fun refused() {
        AlertDialog.Builder(activity)
            .setTitle("Termux did not take the command")
            .setMessage("Termux only accepts commands from other apps after you allow it once. Copy the command, paste it in Termux, press Enter, then close Termux completely and open it again.")
            .setPositiveButton("Copy the command") { _, _ -> copy("Termux setup", TermuxBridge.ALLOW_COMMAND, "Copied. Paste it in Termux.") }
            .setNegativeButton("Close", null)
            .show()
    }

    // ---------------------------------------------------------------- show it on another computer

    /** Starts Remote Desktop sharing and shows how to connect from the other computer. [lan] also lets the same Wi-Fi in. */
    fun share(lan: Boolean = false, mayUpdate: Boolean = true) {
        if (!ready()) return
        val progress = AlertDialog.Builder(activity)
            .setTitle("Sharing to a laptop")
            .setMessage("Starting Remote Desktop on this phone ...")
            .setNegativeButton("Cancel") { _, _ -> TermuxBridge.forget() }
            .show()
        val args = listOf("share", "--lines") + if (lan) listOf("--lan") else emptyList()
        val sent = TermuxBridge.run(activity, TermuxBridge.MESHPHONE, args, visible = false) { result ->
            if (activity.isFinishing || !progress.isShowing) return@run
            progress.dismiss()
            onShareResult(result, lan, mayUpdate)
        }
        if (!sent) {
            progress.dismiss()
            refused()
        }
    }

    private fun onShareResult(result: TermuxBridge.Result, lan: Boolean, mayUpdate: Boolean) {
        val reply = PhoneShareReply.parse(result.stdout)
        val detail = "exit ${result.exitCode}\n${result.error}\n${result.stderr}\n${result.stdout}".trim()
        when {
            reply == null && mayUpdate -> {
                // An older meshphone without "share": bring it up to date once and ask again.
                val sent = TermuxBridge.run(activity, "${TermuxBridge.BIN}/bash", listOf("-c", TermuxBridge.UPDATE_SCRIPT), visible = false) { share(lan, mayUpdate = false) }
                if (!sent) share(lan, mayUpdate = false)
            }
            reply == null -> problem("meshphone did not answer", detail)
            reply.needsInstall -> AlertDialog.Builder(activity)
                .setTitle("Install Remote Desktop support?")
                .setMessage("The Remote Desktop server is not on this phone's Linux yet. Mesh opens Termux and installs it there; it takes a few minutes. Come back and tap Share again when it is done.")
                .setPositiveButton("Install") { _, _ ->
                    val sent = TermuxBridge.run(activity, TermuxBridge.MESHPHONE, listOf("share", "--install", "--lines"), visible = true)
                    if (!sent) refused()
                }
                .setNegativeButton("Not now", null)
                .show()
            !reply.ready -> problem(reply.error, detail)
            else -> showLogin(reply)
        }
    }

    private fun showLogin(r: PhoneShareReply) {
        val reach = if (r.via == "tailscale") {
            "Only computers signed in to your Tailscale network can reach it."
        } else {
            "Anyone on the same network who knows the password can reach it. Stop sharing when you are done."
        }
        val others = r.addresses.filter { it != r.host }
        val message = "On the other computer:\n" +
            "  Windows: press Windows+R, type mstsc, press Enter.\n" +
            "  Mac: the Windows App. Linux: Remmina.\n\n" +
            "Computer:  ${r.connectTo}\n" +
            (if (others.isNotEmpty()) "(or ${others.joinToString { "$it:${r.port}" }})\n" else "") +
            "User:  ${r.user}\nPassword:  ${r.password}\n\n" +
            "The desktop takes the size of the window you open it in. $reach"
        val builder = AlertDialog.Builder(activity)
            .setTitle("Remote Desktop is on")
            .setMessage(message)
            .setPositiveButton("Copy login") { _, _ -> copy("Remote Desktop login", "${r.connectTo}\n${r.user}\n${r.password}", "Copied") }
            .setNeutralButton("Stop sharing") { _, _ -> stopSharing() }
        if (r.via == "tailscale") builder.setNegativeButton("Allow this Wi-Fi too") { _, _ -> share(lan = true) }
        builder.show()
    }

    fun stopSharing() {
        if (!ready()) return
        TermuxBridge.run(activity, TermuxBridge.MESHPHONE, listOf("share", "stop", "--lines"), visible = false) {
            Toast.makeText(activity, "Sharing stopped", Toast.LENGTH_SHORT).show()
        }
    }

    private fun problem(what: String, detail: String) {
        val builder = AlertDialog.Builder(activity).setTitle("Sharing did not start").setMessage(what).setNegativeButton("Close", null)
        if (detail.isNotBlank()) builder.setPositiveButton("Copy details") { _, _ -> copy("Mesh phone details", detail, "Copied. Paste it into the chat.") }
        builder.show()
    }

    // ---------------------------------------------------------------- cast the screen

    /** Mirrors this phone's whole screen (what the desktop screen shows included) to a computer or TV with the system's own casting. */
    fun cast() {
        AlertDialog.Builder(activity)
            .setTitle("Cast this screen")
            .setMessage(
                "This mirrors everything on the phone's screen with Android's own casting (Miracast).\n\n" +
                    "On a Windows laptop, once: Settings > System > Projecting to this PC > add the \"Wireless Display\" optional feature, then set " +
                    "\"Available everywhere\" (or on secure networks). Then open the desktop here and tap Cast.",
            )
            .setPositiveButton("Open Cast settings") { _, _ ->
                try {
                    activity.startActivity(Intent(Settings.ACTION_CAST_SETTINGS))
                } catch (e: Exception) {
                    try {
                        activity.startActivity(Intent(Settings.ACTION_WIRELESS_SETTINGS))
                    } catch (e2: Exception) {
                        Toast.makeText(activity, "Look for Cast or Smart View in the phone's quick settings.", Toast.LENGTH_LONG).show()
                    }
                }
            }
            .setNegativeButton("Close", null)
            .show()
    }

    // ---------------------------------------------------------------- programs, and what to do when they crash

    fun installApps() {
        if (!ready()) return
        if (!TermuxBridge.run(activity, TermuxBridge.MESHPHONE, listOf("apps"), visible = true)) refused()
    }

    fun crashHelp() {
        AlertDialog.Builder(activity)
            .setTitle("A program keeps crashing?")
            .setMessage(
                "On Android 12 and later the phone ends a program's helper processes once there are about 32 of them in all, and a desktop has " +
                    "dozens. A browser tab that says \"Your tab just crashed\" is usually that. Turn it off once:\n\n" +
                    "Settings > Developer options > \"Disable child process restrictions\".\n\n" +
                    "Also set Termux's battery use to \"No restrictions\" and allow it to autostart.",
            )
            .setPositiveButton("Open Developer options") { _, _ ->
                try {
                    activity.startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS))
                } catch (e: Exception) {
                    Toast.makeText(activity, "Turn on Developer options first: tap the build number in About phone seven times.", Toast.LENGTH_LONG).show()
                }
            }
            .setNeutralButton("Run the check in Termux") { _, _ ->
                if (ready() && !TermuxBridge.run(activity, TermuxBridge.MESHPHONE, listOf("doctor"), visible = true)) refused()
            }
            .setNegativeButton("Close", null)
            .show()
    }
}
