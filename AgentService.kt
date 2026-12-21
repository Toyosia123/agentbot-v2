package com.agent.bot

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Path
import android.graphics.PixelFormat
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.view.Display
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * The agent: look at the screen -> ask Claude for ONE action -> do it -> repeat.
 * Same loop as the PC version, but runs fully on the phone through an Accessibility Service.
 */
class AgentService : AccessibilityService() {

    companion object {
        @Volatile var instance: AgentService? = null
        var logListener: ((String) -> Unit)? = null
        val logText = StringBuilder()

        fun log(s: String) {
            synchronized(logText) {
                logText.append(s).append('\n')
                if (logText.length > 8000) logText.delete(0, 2000)
            }
            logListener?.invoke(s)
        }

        private const val SYSTEM =
            "You operate an Android phone by looking at screenshots. Coordinates are in the screenshot's pixels " +
            "(top-left is 0,0). Take one careful action at a time and keep a short plan. Use open_app with the app's " +
            "name to launch apps. To type, first tap the text field, then use type. Write messages in the user's " +
            "voice, clearly and politely. Never enter passwords or payment details; use action 'done' and explain " +
            "if the task needs them. Use 'done' when finished or if stuck."

        private val TOOL = JSONObject(
            """{"name":"act","description":"Perform exactly ONE action on the screen, then you will see the result.",
            "input_schema":{"type":"object","properties":{
            "action":{"type":"string","enum":["tap","double_tap","type","key","scroll","open_app","wait","done"]},
            "x":{"type":"integer"},"y":{"type":"integer"},
            "text":{"type":"string","description":"text to type into the focused field"},
            "key":{"type":"string","description":"enter, back, home, recents, backspace"},
            "app":{"type":"string","description":"app name to open"},
            "dy":{"type":"integer","description":"scroll amount, negative = scroll down"},
            "seconds":{"type":"number"},
            "plan":{"type":"string","description":"your short updated plan"},
            "summary":{"type":"string","description":"when done: what you accomplished"}},
            "required":["action","plan"]}}"""
        )
    }

    private val ui = Handler(Looper.getMainLooper())
    private val exec = Executors.newSingleThreadExecutor()
    @Volatile private var stop = false
    @Volatile private var running = false
    @Volatile private var approval = false
    @Volatile private var approvalLatch: CountDownLatch? = null

    private var panel: LinearLayout? = null
    private var statusView: TextView? = null
    private var askRow: LinearLayout? = null
    private var lp: WindowManager.LayoutParams? = null
    private val baseFlags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL

    override fun onServiceConnected() {
        instance = this
        log("Agent Bot service is ON.")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() { stopTask() }
    override fun onUnbind(intent: Intent?): Boolean {
        stopTask(); instance = null
        return super.onUnbind(intent)
    }

    fun stopTask() {
        stop = true
        approvalLatch?.countDown()
    }

    fun isRunning() = running

    // ---------------------------------------------------------------- task
    fun startTask(goal: String, key: String, model: String, confirm: Boolean) {
        if (running) { log("Already running."); return }
        running = true
        stop = false
        showPanel()
        Thread {
            val msg = try {
                loop(goal, key, model, confirm)
            } catch (e: Exception) {
                "Error: ${e.message}"
            }
            running = false
            log(msg)
            removePanel()
            ui.post { Toast.makeText(this, msg.take(160), Toast.LENGTH_LONG).show() }
        }.start()
    }

    private fun loop(goal: String, key: String, model: String, confirm: Boolean): String {
        val maxSteps = 30
        val history = ArrayList<String>()
        log("GOAL: $goal")
        status("Starting in 3s... switch to the screen you want")
        sleep(3000)
        for (step in 1..maxSteps) {
            if (stop) return "Stopped by you."
            status("Step $step: looking...")
            ui.post { panel?.alpha = 0f }       // keep the panel out of the screenshot
            sleep(250)
            val bmp = shot()
            ui.post { panel?.alpha = 1f }
            if (bmp == null) return "Could not take a screenshot (secure screen?). Stopping."
            val (b64, scale) = encode(bmp)
            val recent = history.takeLast(8).joinToString("\n").ifEmpty { "(nothing yet)" }
            status("Step $step: thinking...")
            val resp = callClaude(key, model, "GOAL: $goal\n\nActions so far:\n$recent\n\nStep $step/$maxSteps.", b64)
            if (stop) return "Stopped by you."

            var a: JSONObject? = null
            val content = resp.getJSONArray("content")
            for (i in 0 until content.length()) {
                val o = content.getJSONObject(i)
                if (o.optString("type") == "tool_use") { a = o.getJSONObject("input"); break }
            }
            if (a == null) return "No action returned; stopping."
            val act = a.optString("action")
            val plan = a.optString("plan")
            log("[$step] $act | $plan")
            status("[$step] $act: $plan")
            if (act == "done") return "Finished: " + a.optString("summary")

            val x = (a.optInt("x") / scale).toInt()
            val y = (a.optInt("y") / scale).toInt()
            var note = ""
            when (act) {
                "tap" -> tap(x, y)
                "double_tap" -> { tap(x, y); sleep(120); tap(x, y) }
                "type", "key" -> {
                    val what = if (act == "type") "\"" + a.optString("text") + "\"" else "key " + a.optString("key")
                    if (confirm && !approve("Allow $act: $what ?")) {
                        history.add("$step. $act was REFUSED by the user")
                        continue
                    }
                    note = if (act == "type") typeText(a.optString("text")) else pressKey(a.optString("key"))
                }
                "scroll" -> scroll(a.optInt("dy", -300))
                "open_app" -> note = openApp(a.optString("app"))
                "wait" -> sleep((a.optDouble("seconds", 1.0) * 1000).toLong().coerceIn(0, 15000))
                else -> note = "unknown action"
            }
            val brief = JSONObject()
            for (k in listOf("x", "y", "text", "key", "app")) if (a.has(k)) brief.put(k, a.get(k))
            history.add("$step. $act $brief" + if (note.isNotEmpty()) " -> $note" else "")
            sleep(1000)
        }
        return "Reached the step limit."
    }

    // ---------------------------------------------------------------- Claude
    private fun callClaude(key: String, model: String, text: String, b64: String): JSONObject {
        val content = JSONArray()
            .put(JSONObject().put("type", "text").put("text", text))
            .put(JSONObject().put("type", "image").put("source",
                JSONObject().put("type", "base64").put("media_type", "image/jpeg").put("data", b64)))
        val body = JSONObject()
            .put("model", model)
            .put("max_tokens", 600)
            .put("system", SYSTEM)
            .put("tools", JSONArray().put(TOOL))
            .put("tool_choice", JSONObject().put("type", "tool").put("name", "act"))
            .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", content)))
        val c = URL("https://api.anthropic.com/v1/messages").openConnection() as HttpURLConnection
        c.requestMethod = "POST"
        c.connectTimeout = 20000
        c.readTimeout = 60000
        c.doOutput = true
        c.setRequestProperty("x-api-key", key)
        c.setRequestProperty("anthropic-version", "2023-06-01")
        c.setRequestProperty("content-type", "application/json")
        c.outputStream.use { it.write(body.toString().toByteArray()) }
        val code = c.responseCode
        val s = (if (code in 200..299) c.inputStream else c.errorStream).bufferedReader().use { it.readText() }
        if (code !in 200..299) throw RuntimeException("API error $code: " + s.take(300))
        return JSONObject(s)
    }

    // ---------------------------------------------------------------- screen
    private fun shot(): Bitmap? {
        var out: Bitmap? = null
        val latch = CountDownLatch(1)
        takeScreenshot(Display.DEFAULT_DISPLAY, exec, object : AccessibilityService.TakeScreenshotCallback {
            override fun onSuccess(r: AccessibilityService.ScreenshotResult) {
                try {
                    val hb = r.hardwareBuffer
                    val hw = Bitmap.wrapHardwareBuffer(hb, r.colorSpace)
                    out = hw?.copy(Bitmap.Config.ARGB_8888, false)
                    hw?.recycle()
                    hb.close()
                } catch (e: Exception) {
                    log("Screenshot error: $e")
                }
                latch.countDown()
            }

            override fun onFailure(errorCode: Int) {
                log("Screenshot failed (code $errorCode)")
                latch.countDown()
            }
        })
        latch.await(6, TimeUnit.SECONDS)
        return out
    }

    private fun encode(b: Bitmap): Pair<String, Float> {
        val scale = minOf(1f, 1000f / b.width)
        val small = Bitmap.createScaledBitmap(b, (b.width * scale).toInt(), (b.height * scale).toInt(), true)
        val bo = ByteArrayOutputStream()
        small.compress(Bitmap.CompressFormat.JPEG, 70, bo)    // small upload = low data use
        return Base64.encodeToString(bo.toByteArray(), Base64.NO_WRAP) to scale
    }

    // ---------------------------------------------------------------- actions
    private fun gesture(path: Path, dur: Long) {
        setTouchable(false)                  // let the tap pass through our own panel
        sleep(150)
        val latch = CountDownLatch(1)
        val g = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, dur)).build()
        val sent = dispatchGesture(g, object : AccessibilityService.GestureResultCallback() {
            override fun onCompleted(d: GestureDescription?) { latch.countDown() }
            override fun onCancelled(d: GestureDescription?) { latch.countDown() }
        }, null)
        if (sent) latch.await(4, TimeUnit.SECONDS) else log("Android refused the gesture")
        setTouchable(true)
    }

    private fun tap(x: Int, y: Int) {
        gesture(Path().apply { moveTo(x.toFloat(), y.toFloat()) }, 60)
    }

    private fun scroll(dy: Int) {
        val m = resources.displayMetrics
        val w = m.widthPixels / 2f
        val h = m.heightPixels.toFloat()
        val (y0, y1) = if (dy < 0) (h * 0.7f to h * 0.3f) else (h * 0.3f to h * 0.7f)
        gesture(Path().apply { moveTo(w, y0); lineTo(w, y1) }, 300)
    }

    private fun focusedField(): AccessibilityNodeInfo? =
        rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)

    private fun setFieldText(n: AccessibilityNodeInfo, t: String): Boolean {
        val args = Bundle()
        args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, t)
        return n.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    private fun currentText(n: AccessibilityNodeInfo) =
        if (n.isShowingHintText) "" else (n.text?.toString() ?: "")

    private fun typeText(t: String): String {
        val n = focusedField() ?: return "FAILED: no text field is focused. Tap a text field first."
        return if (setFieldText(n, currentText(n) + t)) "typed" else "FAILED: the field refused the text"
    }

    private fun pressKey(k: String): String {
        when (k.lowercase()) {
            "back", "esc", "escape" -> performGlobalAction(GLOBAL_ACTION_BACK)
            "home" -> performGlobalAction(GLOBAL_ACTION_HOME)
            "recents" -> performGlobalAction(GLOBAL_ACTION_RECENTS)
            "enter" -> {
                val n = focusedField() ?: return "FAILED: no focused field (tap the send/search button instead)"
                n.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
            }
            "backspace", "delete" -> {
                val n = focusedField() ?: return "FAILED: no focused field"
                setFieldText(n, currentText(n).dropLast(1))
            }
            else -> return "unsupported key"
        }
        return ""
    }

    private fun openApp(name: String): String {
        val pm = packageManager
        val list = pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
        val q = name.lowercase().trim()
        val hit = list.firstOrNull { it.loadLabel(pm).toString().lowercase() == q }
            ?: list.firstOrNull { it.loadLabel(pm).toString().lowercase().contains(q) }
            ?: return "FAILED: no app named '$name' found. Go home and tap its icon."
        val li = pm.getLaunchIntentForPackage(hit.activityInfo.packageName)
            ?: return "FAILED: cannot launch it"
        li.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        startActivity(li)
        return "opened " + hit.loadLabel(pm)
    }

    // ---------------------------------------------------------------- approvals
    private fun approve(msg: String): Boolean {
        val latch = CountDownLatch(1)
        approval = false
        approvalLatch = latch
        ui.post { statusView?.text = msg; askRow?.visibility = View.VISIBLE }
        latch.await(60, TimeUnit.SECONDS)
        ui.post { askRow?.visibility = View.GONE }
        approvalLatch = null
        return approval && !stop
    }

    // ---------------------------------------------------------------- floating panel
    private fun wm() = getSystemService(WINDOW_SERVICE) as WindowManager

    private fun status(s: String) { ui.post { statusView?.text = s } }

    private fun setTouchable(on: Boolean) {
        ui.post {
            val p = panel ?: return@post
            val l = lp ?: return@post
            l.flags = if (on) baseFlags else baseFlags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            try { wm().updateViewLayout(p, l) } catch (e: Exception) {}
        }
    }

    private fun showPanel() {
        ui.post {
            if (panel != null) return@post
            val d = resources.displayMetrics.density
            fun dp(v: Int) = (v * d).toInt()

            val t = TextView(this).apply { setTextColor(Color.WHITE); textSize = 12f; maxLines = 3; text = "Agent Bot" }
            val stopB = Button(this).apply {
                text = "Stop"; textSize = 12f
                setOnClickListener { stopTask() }
            }
            val allow = Button(this).apply {
                text = "Allow"; textSize = 12f
                setOnClickListener { approval = true; approvalLatch?.countDown() }
            }
            val deny = Button(this).apply {
                text = "Deny"; textSize = 12f
                setOnClickListener { approval = false; approvalLatch?.countDown() }
            }
            val ask = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                visibility = View.GONE
                addView(allow); addView(deny)
            }
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                addView(stopB)
            }
            val p = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(0xE6202020.toInt())
                setPadding(dp(8), dp(6), dp(8), dp(6))
                addView(t); addView(ask); addView(row)
            }
            val l = WindowManager.LayoutParams(
                (resources.displayMetrics.widthPixels * 0.92f).toInt(),
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                baseFlags,
                PixelFormat.TRANSLUCENT
            )
            l.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            l.y = dp(28)
            panel = p; statusView = t; askRow = ask; lp = l
            wm().addView(p, l)
        }
    }

    private fun removePanel() {
        ui.post {
            panel?.let { try { wm().removeView(it) } catch (e: Exception) {} }
            panel = null; statusView = null; askRow = null; lp = null
        }
    }

    private fun sleep(ms: Long) {
        try { Thread.sleep(ms) } catch (e: InterruptedException) {}
    }
}
