package io.github.franc417.mesh

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import io.github.franc417.mesh.core.InputBridge
import io.github.franc417.mesh.core.vnc.PhoneDesktopReply
import io.github.franc417.mesh.core.vnc.PhoneDesktopSize
import io.github.franc417.mesh.core.vnc.RfbClient
import io.github.franc417.mesh.core.vnc.RfbListener
import io.github.franc417.mesh.core.vnc.VncInputSink
import io.github.franc417.mesh.input.FloatingKeyboardSizing
import io.github.franc417.mesh.input.KeyboardView
import io.github.franc417.mesh.input.PointerMode
import io.github.franc417.mesh.input.TrackpadView
import io.github.franc417.mesh.input.VideoArea
import io.github.franc417.mesh.stream.ViewFit
import io.github.franc417.mesh.stream.ViewMode
import io.github.franc417.mesh.stream.ViewTransform

/**
 * The Linux desktop that runs on this phone (inside Termux, see meshphone.py), shown full screen and landscape with the same trackpad,
 * keyboard, zoom and pan as a computer's desktop. Mesh asks Termux to start the desktop ("meshphone connect"), then talks VNC to it over
 * 127.0.0.1. The sound is not Mesh's business: it comes out of the phone by itself.
 *
 * NOT verified on a real phone yet: compiled in CI only.
 */
class PhoneDesktopActivity : Activity() {

    private lateinit var stage: FrameLayout
    private lateinit var vncView: VncView
    private lateinit var trackpad: TrackpadView
    private lateinit var keyboard: KeyboardView
    private lateinit var keyboardBox: LinearLayout
    private lateinit var keyFrame: FrameLayout
    private lateinit var sizeButton: TextView
    private lateinit var layoutChip: TextView
    private var keyboardEnlarged = false
    private var enlargedBeforeEditing = false

    private lateinit var messagePanel: LinearLayout
    private lateinit var messageTitle: TextView
    private lateinit var messageBody: TextView
    private lateinit var primaryButton: TextView
    private lateinit var secondaryButton: TextView
    private lateinit var copyDetailsButton: TextView
    private var errorDetail = ""

    private lateinit var statusChip: TextView
    private lateinit var pointerChip: TextView
    private lateinit var selectChip: TextView
    private lateinit var panChip: TextView
    private lateinit var viewChip: TextView
    private lateinit var qualityChip: TextView
    private lateinit var controlBar: View
    private lateinit var chevron: ChevronView
    private var controlsExpanded = true

    private var pointerMode = PointerMode.TRACKPAD
    private var viewMode = ViewMode.FIT
    private val viewTransform = ViewTransform()
    private val viewPrefs by lazy { getSharedPreferences("mesh_phone_view", Context.MODE_PRIVATE) }
    private val handler = Handler(Looper.getMainLooper())

    private var client: RfbClient? = null
    private var sink: VncInputSink? = null
    private var bridge: InputBridge? = null
    private var guiName = ""
    private var quality = Quality.BALANCED
    private var compression = true
    private var lastUpdates = 0L
    private var lastBytes = 0L
    private var resizeAsked = false
    private var generation = 0          // bumped whenever the screen (re)starts, so answers meant for an older run are ignored
    private var awaitingTermux = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // Draw under the camera cut-out too: without this Android leaves a black strip beside it, and the desktop never fills the screen.
        if (Build.VERSION.SDK_INT >= 28) {
            val attrs = window.attributes
            attrs.layoutInDisplayCutoutMode = if (Build.VERSION.SDK_INT >= 30) {
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            } else {
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
            window.attributes = attrs
        }
        loadViewPrefs()
        setContentView(build())
        applyPointerMode(pointerMode)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                or View.SYSTEM_UI_FLAG_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION)
        }
    }

    // ---------------------------------------------------------------- screen

    private fun build(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
        }
        stage = FrameLayout(this)
        vncView = VncView(this)
        vncView.cursorSource = { client?.cursor }
        vncView.pointerSource = { sink?.position() ?: (0 to 0) }
        stage.addView(vncView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER))

        // The trackpad needs to know where the picture is to turn a touch into a spot on the desktop.
        vncView.addOnLayoutChangeListener { _, l, t, r, b, _, _, _, _ ->
            trackpad.videoArea = VideoArea(l.toFloat(), t.toFloat(), (r - l).toFloat(), (b - t).toFloat())
        }
        trackpad = TrackpadView(this).apply {
            overlay = true
            absoluteEnabled = true      // VNC places the pointer by position, so Touch and Auto work
            onEvent = {
                bridge?.handle(it)
                vncView.invalidate()      // the pointer is drawn by Mesh: move it now, do not wait for the desktop to answer
            }
            viewGestures = object : TrackpadView.ViewGestures {
                override fun onPinch(factor: Float, focusX: Float, focusY: Float) = zoomView(factor, focusX, focusY)
                override fun onPan(dx: Float, dy: Float) = panView(dx, dy)
            }
        }
        stage.addView(trackpad, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        stage.addView(buildMessagePanel(), FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        stage.addView(buildTopPanel(), FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP))
        stage.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            fitSurface()
            layoutKeyboard()
        }
        // The keyboard floats over the picture (it never shrinks the desktop), so it is added to the stage itself.
        stage.addView(buildKeyboardBox(), FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL))
        root.addView(stage, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        return root
    }

    private fun chip(label: String, onClick: () -> Unit) = TextView(this).apply {
        text = label
        textSize = 12f
        setTextColor(Ui.TEXT)
        gravity = Gravity.CENTER
        background = Ui.box(this@PhoneDesktopActivity, fill = Color.argb(150, 11, 11, 12), radiusDp = 10)
        val h = Ui.dp(this@PhoneDesktopActivity, 12)
        val v = Ui.dp(this@PhoneDesktopActivity, 6)
        setPadding(h, v, h, v)
        setOnClickListener { onClick() }
    }

    private fun buildTopBar(): View {
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            val p = Ui.dp(this@PhoneDesktopActivity, 8)
            setPadding(p, p, p, p)
        }
        val gap = { View(this).apply { layoutParams = LinearLayout.LayoutParams(Ui.dp(this@PhoneDesktopActivity, 6), 1) } }
        bar.addView(chip("\u2715  Close") { finish() })
        bar.addView(gap())
        bar.addView(chip("Stop desktop") { stopDesktop() })
        bar.addView(gap())
        statusChip = chip("") {}.apply {
            visibility = View.INVISIBLE // invisible, not gone: it holds the space that keeps the other chips on the right
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        bar.addView(statusChip, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        bar.addView(gap())
        pointerChip = chip("Pointer") { showPointerPicker() }
        bar.addView(pointerChip)
        bar.addView(gap())
        selectChip = chip("Select") { toggleSelect() }
        bar.addView(selectChip)
        bar.addView(gap())
        panChip = chip("Pan") { togglePan() }
        bar.addView(panChip)
        bar.addView(gap())
        viewChip = chip("View: " + viewLabel(viewMode)) { showViewPicker() }
        bar.addView(viewChip)
        bar.addView(gap())
        qualityChip = chip("Quality: " + quality.label) { showQualityPicker() }
        bar.addView(qualityChip)
        bar.addView(gap())
        bar.addView(chip("Keyboard") { setKeyboardVisible(keyboardBox.visibility != View.VISIBLE) })
        return bar
    }

    /** The controls sit in a bar that can be pulled up out of the way by the small arrow tab under it. */
    private fun buildTopPanel(): View {
        val panel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        controlBar = buildTopBar()
        panel.addView(controlBar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        chevron = ChevronView(this)
        val tab = FrameLayout(this).apply {
            background = Ui.box(this@PhoneDesktopActivity, fill = Color.argb(150, 11, 11, 12), radiusDp = 12)
            isClickable = true
            setOnClickListener { setControlsExpanded(!controlsExpanded) }
        }
        tab.addView(chevron, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        panel.addView(tab, LinearLayout.LayoutParams(Ui.dp(this, 64), Ui.dp(this, 30)).apply { gravity = Gravity.CENTER_HORIZONTAL })
        setControlsExpanded(true)
        return panel
    }

    private fun setControlsExpanded(expanded: Boolean) {
        controlsExpanded = expanded
        controlBar.visibility = if (expanded) View.VISIBLE else View.GONE
        chevron.pointingUp = expanded
    }

    // ---------------------------------------------------------------- keyboard (the same floating box as the computer's desktop)

    private fun buildKeyboardBox(): View {
        keyboard = KeyboardView(this).apply { onEvent = { bridge?.handle(it) } }
        KeyboardPrefs.attach(this, keyboard)
        keyFrame = FrameLayout(this)
        keyFrame.addView(keyboard, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        val pad = Ui.dp(this, 6)
        val handle = Ui.text(this, "Drag to move", 12f, Ui.MUTED).apply { setPadding(pad, pad, pad, pad) }
        var downX = 0f
        var downY = 0f
        var startTx = 0f
        var startTy = 0f
        handle.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX
                    downY = e.rawY
                    startTx = keyboardBox.translationX
                    startTy = keyboardBox.translationY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    keyboardBox.translationX = FloatingKeyboardSizing.clampOffset(startTx + (e.rawX - downX), keyboardBox.left, keyboardBox.width, stage.width)
                    keyboardBox.translationY = FloatingKeyboardSizing.clampOffset(startTy + (e.rawY - downY), keyboardBox.top, keyboardBox.height, stage.height)
                    true
                }
                else -> true
            }
        }
        sizeButton = chip("Bigger") { toggleKeyboardSize() }
        layoutChip = chip("Layout") { keyboard.setEditMode(!keyboard.editMode) }
        keyboard.onEditModeChanged = { editing -> onKeyboardEditChanged(editing) }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(handle, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        header.addView(layoutChip)
        header.addView(View(this), LinearLayout.LayoutParams(Ui.dp(this, 6), 1))
        header.addView(sizeButton)
        header.addView(View(this), LinearLayout.LayoutParams(Ui.dp(this, 6), 1))
        header.addView(chip("Hide") { setKeyboardVisible(false) })

        keyboardBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = Ui.box(this@PhoneDesktopActivity, fill = Color.argb(238, 17, 17, 19), radiusDp = 14)
            setPadding(pad, pad, pad, pad)
            isClickable = true // swallows touches in the gaps so they never reach the trackpad underneath
            visibility = View.GONE
        }
        keyboardBox.addView(header)
        keyboardBox.addView(keyFrame, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        return keyboardBox
    }

    private fun setKeyboardVisible(visible: Boolean) {
        if (!visible && keyboard.editMode) keyboard.setEditMode(false)
        keyboardBox.visibility = if (visible) View.VISIBLE else View.GONE
        if (visible) layoutKeyboard()
    }

    private fun onKeyboardEditChanged(editing: Boolean) {
        layoutChip.text = if (editing) "Done" else "Layout"
        if (editing) {
            enlargedBeforeEditing = keyboardEnlarged
            keyboardEnlarged = true
        } else {
            keyboardEnlarged = enlargedBeforeEditing
        }
        sizeButton.text = if (keyboardEnlarged) "Smaller" else "Bigger"
        keyboard.post { layoutKeyboard() }
    }

    private fun toggleKeyboardSize() {
        keyboardEnlarged = !keyboardEnlarged
        sizeButton.text = if (keyboardEnlarged) "Smaller" else "Bigger"
        layoutKeyboard()
    }

    private fun layoutKeyboard() {
        if (!::keyboardBox.isInitialized) return
        val sw = stage.width
        val sh = stage.height
        if (sw == 0 || sh == 0) return
        val naturalW = sw
        keyboard.measure(
            View.MeasureSpec.makeMeasureSpec(naturalW, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
        )
        val naturalH = keyboard.measuredHeight
        if (naturalH <= 0) return
        val scale = FloatingKeyboardSizing.scale(sw, sh, naturalW, naturalH, keyboardEnlarged)
        val klp = keyboard.layoutParams
        if (klp.width != naturalW || klp.height != naturalH) {
            keyboard.layoutParams = FrameLayout.LayoutParams(naturalW, naturalH)
        }
        keyboard.pivotX = 0f
        keyboard.pivotY = 0f
        keyboard.scaleX = scale
        keyboard.scaleY = scale
        val fw = (naturalW * scale).toInt()
        val fh = (naturalH * scale).toInt()
        val flp = keyFrame.layoutParams
        if (flp.width != fw || flp.height != fh) {
            keyFrame.layoutParams = LinearLayout.LayoutParams(fw, fh)
        }
        keyboardBox.post {
            keyboardBox.translationX = FloatingKeyboardSizing.clampOffset(keyboardBox.translationX, keyboardBox.left, keyboardBox.width, stage.width)
            keyboardBox.translationY = FloatingKeyboardSizing.clampOffset(keyboardBox.translationY, keyboardBox.top, keyboardBox.height, stage.height)
        }
    }

    // ---------------------------------------------------------------- messages

    private fun buildMessagePanel(): View {
        messagePanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = Ui.box(this@PhoneDesktopActivity, fill = Color.argb(225, 20, 20, 22))
            val p = Ui.dp(this@PhoneDesktopActivity, 20)
            setPadding(p, p, p, p)
        }
        messageTitle = Ui.text(this, "", 17f, Ui.TEXT, bold = true).apply { gravity = Gravity.CENTER }
        messageBody = Ui.text(this, "", 14f, Ui.MUTED).apply {
            gravity = Gravity.CENTER
            maxWidth = Ui.dp(this@PhoneDesktopActivity, 460)
        }
        primaryButton = Ui.button(this, "") {}
        secondaryButton = Ui.button(this, "") {}
        copyDetailsButton = Ui.button(this, "Copy details") {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("Mesh phone desktop details", errorDetail))
            Toast.makeText(this, "Copied. Paste it into the chat.", Toast.LENGTH_SHORT).show()
        }
        messagePanel.addView(messageTitle)
        messagePanel.addView(Ui.gap(this, 8))
        messagePanel.addView(messageBody)
        messagePanel.addView(Ui.gap(this, 12))
        messagePanel.addView(primaryButton)
        messagePanel.addView(Ui.gap(this, 8))
        messagePanel.addView(secondaryButton)
        messagePanel.addView(Ui.gap(this, 8))
        messagePanel.addView(copyDetailsButton)
        messagePanel.visibility = View.GONE
        return messagePanel
    }

    private class Action(val label: String, val run: () -> Unit)

    private fun showMessage(title: String, body: String, primary: Action? = null, secondary: Action? = null, detail: String = "") {
        errorDetail = detail
        copyDetailsButton.visibility = if (detail.isEmpty()) View.GONE else View.VISIBLE
        messageTitle.text = title
        messageBody.text = body
        messageBody.visibility = if (body.isEmpty()) View.GONE else View.VISIBLE
        bind(primaryButton, primary)
        bind(secondaryButton, secondary)
        messagePanel.visibility = View.VISIBLE
        setControlsExpanded(true)
    }

    private fun bind(button: TextView, action: Action?) {
        if (action == null) {
            button.visibility = View.GONE
            return
        }
        button.visibility = View.VISIBLE
        button.text = action.label
        button.setOnClickListener { action.run() }
    }

    private fun hideMessage() {
        messagePanel.visibility = View.GONE
    }

    // ---------------------------------------------------------------- picture placement: fit, zoom, pan

    private fun aspect(): Float {
        val c = client
        return if (c != null && c.width > 0 && c.height > 0) c.width.toFloat() / c.height else 16f / 9f
    }

    private fun fitSurface() {
        val w = stage.width
        val h = stage.height
        if (w == 0 || h == 0) return
        val base = ViewFit.size(viewMode, w, h, aspect())
        val r = viewTransform.rect(w, h, base.width, base.height)
        val width = Math.round(r.width)
        val height = Math.round(r.height)
        val left = Math.round(r.left)
        val top = Math.round(r.top)
        val lp = vncView.layoutParams as FrameLayout.LayoutParams
        if (lp.width != width || lp.height != height || lp.leftMargin != left || lp.topMargin != top) {
            lp.width = width
            lp.height = height
            lp.gravity = Gravity.TOP or Gravity.START
            lp.leftMargin = left
            lp.topMargin = top
            vncView.layoutParams = lp
        }
    }

    private fun baseSize(): ViewFit.Size = ViewFit.size(viewMode, stage.width, stage.height, aspect())

    private fun zoomView(factor: Float, focusX: Float, focusY: Float) {
        val base = baseSize()
        viewTransform.zoomBy(factor, focusX, focusY, stage.width, stage.height, base.width, base.height)
        fitSurface()
    }

    private fun panView(dx: Float, dy: Float) {
        val base = baseSize()
        viewTransform.panBy(dx, dy, stage.width, stage.height, base.width, base.height)
        fitSurface()
    }

    private fun togglePan() {
        val on = !trackpad.panMode
        trackpad.panMode = on
        panChip.text = if (on) "Pan: on" else "Pan"
        panChip.background = Ui.box(this, fill = if (on) Color.argb(240, 74, 74, 80) else Color.argb(150, 11, 11, 12), radiusDp = 10)
    }

    private fun realScreenSize(): Pair<Int, Int> =
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            windowManager.maximumWindowMetrics.bounds.let { it.width() to it.height() }
        } else {
            resources.displayMetrics.let { it.widthPixels to it.heightPixels }
        }

    /** How many desktop pixels one pixel of finger movement moves the pointer: the finger and the pointer keep the same pace whatever the zoom. */
    private fun pointerSpeed(): Float {
        val c = client ?: return 1f
        val shown = vncView.width
        return if (shown > 0 && c.width > 0) c.width.toFloat() / shown * POINTER_GAIN else 1f
    }

    // ---------------------------------------------------------------- lifecycle

    override fun onStart() {
        super.onStart()
        begin()
    }

    override fun onStop() {
        generation++
        awaitingTermux = false
        handler.removeCallbacksAndMessages(null)      // also ends the once-a-second statistics
        TermuxBridge.forget()
        disconnect()
        super.onStop()
    }

    private fun disconnect() {
        sink?.releaseAll()
        client?.close()
        client = null
        sink = null
        bridge = null
        vncView.attach(null)
    }

    // ---------------------------------------------------------------- getting to the desktop

    /** Termux installed? Allowed to run commands there? Then ask it to start the desktop and say how to reach it. */
    private fun begin() {
        generation++
        disconnect()
        resizeAsked = false
        statusChip.visibility = View.INVISIBLE
        if (!TermuxBridge.installed(this)) {
            showMessage(
                "Termux is needed",
                "The Linux desktop on this phone runs inside Termux. Install Termux from F-Droid or from its GitHub page (the Play Store version is out of date), then come back.",
                Action("Get Termux") { openLink("https://f-droid.org/packages/com.termux/") },
                Action("Try again") { begin() },
            )
            return
        }
        if (!TermuxBridge.permitted(this)) {
            showMessage(
                "Let Mesh run commands in Termux",
                "Mesh starts the desktop by asking Termux to run a command. Android asks you once.",
                Action("Allow") { requestPermissions(arrayOf(TermuxBridge.PERMISSION), REQUEST_RUN_COMMAND) },
            )
            return
        }
        connect(generation, mayUpdate = true)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQUEST_RUN_COMMAND) return
        if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            begin()
        } else {
            showMessage(
                "Mesh is not allowed to run commands in Termux",
                "Turn on \"Run commands in Termux environment\" in Mesh's permissions, then come back.",
                Action("Open Mesh's settings") {
                    startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
                },
                Action("Try again") { begin() },
            )
        }
    }

    private fun connect(gen: Int, mayUpdate: Boolean) {
        showMessage("Starting the desktop", "This can take up to a minute the first time after the phone restarted.")
        awaitingTermux = true
        val accepted = TermuxBridge.run(this, TermuxBridge.MESHPHONE, listOf("connect", "--wait", "60"), visible = false) { result ->
            if (gen == generation) onConnectResult(result, gen, mayUpdate)
        }
        if (!accepted) {
            awaitingTermux = false
            showAllowExternalApps()
            return
        }
        handler.postDelayed({
            if (gen == generation && awaitingTermux) {
                awaitingTermux = false
                showAllowExternalApps(timedOut = true)
            }
        }, TERMUX_TIMEOUT_MS)
    }

    private fun onConnectResult(result: TermuxBridge.Result, gen: Int, mayUpdate: Boolean) {
        awaitingTermux = false
        val reply = PhoneDesktopReply.parse(result.stdout)
        val detail = "exit ${result.exitCode}\n${result.error}\n${result.stderr}\n${result.stdout}".trim()
        when {
            // Not an answer from meshphone connect: an older meshphone without it, or no meshphone at all. Update it once and ask again.
            reply == null && mayUpdate -> {
                showMessage("Updating the phone desktop", "Getting the newest meshphone in Termux ...")
                val sent = TermuxBridge.run(this, "${TermuxBridge.BIN}/bash", listOf("-c", TermuxBridge.UPDATE_SCRIPT), visible = false) {
                    if (gen == generation) connect(gen, mayUpdate = false)
                }
                if (!sent) connect(gen, mayUpdate = false)
            }
            reply == null -> showNotSetUp("meshphone did not answer", detail)
            !reply.ready && reply.needsSetup -> showNotSetUp(reply.error, detail)
            !reply.ready -> showMessage("The desktop did not start", reply.error, Action("Try again") { begin() }, detail = detail)
            else -> openDesktop(reply)
        }
    }

    private fun showNotSetUp(why: String, detail: String) {
        showMessage(
            "The Linux desktop is not set up yet",
            "Mesh opens Termux and runs the one-time setup there: you pick the Linux and the desktop in Termux's own questions. " +
                "The first time it takes a while. When it says it works, come back to Mesh.\n\n$why",
            Action("Set up the desktop") { runSetup() },
            Action("Try again") { begin() },
            detail,
        )
    }

    private fun runSetup() {
        val sent = TermuxBridge.run(this, "${TermuxBridge.BIN}/bash", listOf("-c", TermuxBridge.SETUP_SCRIPT), visible = true)
        if (!sent) showAllowExternalApps()
    }

    private fun showAllowExternalApps(timedOut: Boolean = false) {
        showMessage(
            if (timedOut) "Termux did not answer" else "Termux did not take the command",
            "Termux only accepts commands from other apps after you allow it once. Copy the command below, paste it in Termux and press Enter, " +
                "then close Termux completely and open it again.",
            Action("Copy the command") {
                val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("Termux setup", TermuxBridge.ALLOW_COMMAND))
                Toast.makeText(this, "Copied. Paste it in Termux.", Toast.LENGTH_LONG).show()
            },
            Action("Open Termux") { packageManager.getLaunchIntentForPackage(TermuxBridge.PACKAGE)?.let { startActivity(it) } },
            TermuxBridge.ALLOW_COMMAND,
        )
    }

    private fun openLink(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (e: Exception) {
            Toast.makeText(this, url, Toast.LENGTH_LONG).show()
        }
    }

    // ---------------------------------------------------------------- the VNC connection

    private fun openDesktop(reply: PhoneDesktopReply) {
        guiName = reply.gui
        val gen = generation
        var self: RfbClient? = null
        val listener = object : RfbListener {
            private fun current() = gen == generation && self != null && self === client

            override fun onConnected(width: Int, height: Int, name: String) {
                handler.post {
                    if (!current()) return@post
                    hideMessage()
                    setControlsExpanded(false)      // the bar covers the desktop's own menu bar: out of the way until the arrow is tapped
                    statusChip.text = listOfNotNull(guiName.ifEmpty { null }, "${width}x$height").joinToString(" \u00B7 ")
                    statusChip.visibility = View.VISIBLE
                    fitSurface()
                }
            }

            override fun onFrame() {
                vncView.pictureChanged()
                val c = self ?: return
                if (!resizeAsked && c.canResize) handler.post { if (current()) makePhoneShaped(c) }
            }

            override fun onCursor() {
                vncView.pictureChanged()
            }

            override fun onResized(width: Int, height: Int) {
                handler.post {
                    if (!current()) return@post
                    statusChip.text = listOfNotNull(guiName.ifEmpty { null }, "${width}x$height").joinToString(" \u00B7 ")
                    fitSurface()
                }
            }

            override fun onClosed(reason: RfbClient.Closed, detail: String) {
                handler.post {
                    if (gen != generation || self !== client) return@post
                    when (reason) {
                        RfbClient.Closed.BY_US -> {}
                        RfbClient.Closed.AUTH_FAILED -> showMessage(
                            "The desktop did not accept the password",
                            "It was probably changed. Try again: Mesh asks Termux for the current one.",
                            Action("Try again") { begin() },
                            detail = detail,
                        )
                        else -> showMessage(
                            "The desktop connection ended",
                            detail.ifEmpty { "The desktop stopped answering." },
                            Action("Reconnect") { begin() },
                            Action("Close") { finish() },
                            detail,
                        )
                    }
                }
            }
        }
        val c = RfbClient(reply.host, reply.port, reply.secret, listener, useCompression = compression)
        self = c
        client = c
        lastUpdates = 0
        lastBytes = 0
        handler.postDelayed(statsTick, STATS_MS)
        val s = VncInputSink(c) { pointerSpeed() }
        sink = s
        bridge = InputBridge(s)
        vncView.attach(c.frameBuffer)
        c.start()
    }

    /** Asks for a desktop with the phone screen's own shape, so it fills the screen with no bars. Once per connection. */
    private fun makePhoneShaped(c: RfbClient) {
        if (resizeAsked) return
        resizeAsked = true
        applyQuality(c)
    }

    private fun applyQuality(c: RfbClient) {
        val (sw, sh) = realScreenSize()
        val longSide = quality.longSide ?: minOf(maxOf(sw, sh), Quality.NATIVE_CAP)
        val want = PhoneDesktopSize.forScreen(sw, sh, longSide) ?: return
        if (want.first != c.width || want.second != c.height) c.requestResize(want.first, want.second)
    }

    /** Once a second: how many picture updates and bytes came, and how long drawing takes, so a slow desktop can be told from a slow phone. */
    private val statsTick = object : Runnable {
        override fun run() {
            val c = client ?: return
            val updates = c.updatesReceived
            val bytes = c.bytesReceived
            val fps = ((updates - lastUpdates) * 1000L / STATS_MS).toInt()
            val kb = ((bytes - lastBytes) * 1000L / STATS_MS / 1024).toInt()
            lastUpdates = updates
            lastBytes = bytes
            if (statusChip.visibility == View.VISIBLE) {
                statusChip.text = listOfNotNull(
                    guiName.ifEmpty { null }, "${c.width}x${c.height}", "$fps/s", "$kb KB/s", "draw ${"%.1f".format(vncView.lastDrawMs)} ms",
                ).joinToString(" \u00B7 ")
            }
            handler.postDelayed(this, STATS_MS)
        }
    }

    private fun stopDesktop() {
        Toast.makeText(this, "Stopping the desktop", Toast.LENGTH_SHORT).show()
        TermuxBridge.run(this, TermuxBridge.MESHPHONE, listOf("stop"), visible = false)
        finish()
    }

    // ---------------------------------------------------------------- pointer, select and view

    private fun loadViewPrefs() {
        pointerMode = runCatching { PointerMode.valueOf(viewPrefs.getString("pointer", null) ?: "") }.getOrDefault(PointerMode.TRACKPAD)
        viewMode = ViewMode.parse(viewPrefs.getString("view", null))
        quality = Quality.parse(viewPrefs.getString("quality", null))
        compression = viewPrefs.getBoolean("compression", true)
    }

    private fun pointerLabel(mode: PointerMode) = when (mode) {
        PointerMode.TRACKPAD -> "Trackpad"
        PointerMode.TOUCH -> "Touch"
        PointerMode.AUTO -> "Auto"
    }

    private fun viewLabel(mode: ViewMode) = when (mode) {
        ViewMode.FIT -> "Fit"
        ViewMode.FILL -> "Fill"
        ViewMode.ZOOM -> "Zoom"
    }

    private fun applyPointerMode(mode: PointerMode) {
        pointerMode = mode
        trackpad.pointerPolicy.mode = mode
        pointerChip.text = "Pointer: " + pointerLabel(mode)
        viewPrefs.edit().putString("pointer", mode.name).apply()
    }

    private fun showPointerPicker() {
        val modes = PointerMode.values()
        val names = arrayOf(
            "Trackpad: slide to move the pointer, tap to click where it is",
            "Touch: tap where you want to click, drag to drag from there",
            "Auto: tap jumps there when you have not just slid the pointer, hold then drag to select",
        )
        AlertDialog.Builder(this)
            .setTitle("Pointer")
            .setSingleChoiceItems(names, modes.indexOf(pointerMode)) { dialog, which ->
                dialog.dismiss()
                applyPointerMode(modes[which])
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showQualityPicker() {
        val all = Quality.values()
        val names = all.map { it.description }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Quality")
            .setSingleChoiceItems(names, all.indexOf(quality)) { dialog, which ->
                dialog.dismiss()
                quality = all[which]
                viewPrefs.edit().putString("quality", quality.name).apply()
                qualityChip.text = "Quality: " + quality.label
                client?.let { applyQuality(it) }
            }
            .setNeutralButton(if (compression) "Compression: on (turn off)" else "Compression: off (turn on)") { _, _ ->
                compression = !compression
                viewPrefs.edit().putBoolean("compression", compression).apply()
                client?.setCompression(compression)
                Toast.makeText(this, if (compression) "Compression on" else "Compression off", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun toggleSelect() {
        trackpad.selectMode = !trackpad.selectMode
        val on = trackpad.selectMode
        selectChip.text = if (on) "Select: on" else "Select"
        selectChip.background = Ui.box(this, fill = if (on) Color.argb(240, 74, 74, 80) else Color.argb(150, 11, 11, 12), radiusDp = 10)
    }

    private fun showViewPicker() {
        val modes = ViewMode.values()
        val names = arrayOf(
            "Fit: the whole picture without distortion, black bars where the shapes differ",
            "Fill: the whole picture over the whole screen, nothing cropped (stretched a little)",
            "Zoom: cover the screen without stretching, cropping the edges",
        )
        AlertDialog.Builder(this)
            .setTitle("View")
            .setSingleChoiceItems(names, modes.indexOf(viewMode)) { dialog, which ->
                dialog.dismiss()
                viewMode = modes[which]
                viewTransform.reset()
                viewChip.text = "View: " + viewLabel(viewMode)
                viewPrefs.edit().putString("view", viewMode.name).apply()
                fitSurface()
            }
            .setNeutralButton("Reset zoom") { _, _ ->
                viewTransform.reset()
                fitSurface()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    companion object {
        private const val REQUEST_RUN_COMMAND = 41
        private const val TERMUX_TIMEOUT_MS = 90_000L
        private const val POINTER_GAIN = 1.3f
        private const val STATS_MS = 1000L
    }

    /** How big the desktop is made: smaller is faster, bigger is sharper (the text is drawn at the screen's own pixels). */
    private enum class Quality(val label: String, val longSide: Int?, val description: String) {
        FAST("Fast", 1280, "Fast: 1280 pixels wide. Smoothest, softer text"),
        BALANCED("Balanced", 1600, "Balanced: 1600 pixels wide"),
        SHARP("Sharp", 2000, "Sharp: 2000 pixels wide"),
        NATIVE("Native", null, "Native: every pixel of this screen. Sharpest, needs the most from the phone");

        companion object {
            const val NATIVE_CAP = 2560
            fun parse(name: String?): Quality = values().firstOrNull { it.name == name } ?: BALANCED
        }
    }
}
