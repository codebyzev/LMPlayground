package com.druk.lmplayground.tools

import android.accessibilityservice.AccessibilityService
import com.druk.llamacpp.tools.Tool
import org.json.JSONObject

/**
 * "AI UI access": exposes [AgentAccessibilityService] to the model as one tool
 * with an `action` argument. Every action that changes the screen waits for it
 * to settle and returns the new screen, so the model always sees the result of
 * what it just did without spending an extra round on read_screen.
 */
class UiAccessTool : Tool {

    override val name = NAME

    override val description =
        "You are running ON the user's phone and this tool gives you real control of it: you CAN see and operate " +
            "any app, setting or screen. Never tell the user you can't access or control the phone; call this tool instead. " +
            "See and operate the phone's screen like the user: read what's on screen, tap, type, scroll, swipe, " +
            "press back/home, and open apps. Start with read_screen (or open_app). The screen is returned as a list of " +
            "elements like '[12] Button \"Send\" [tap] @540,1820'; refer to them by number with 'element'. " +
            "After every action you get the updated screen. Work step by step: one action, check the result, then the next. " +
            "Use return_to_chat when the task is done so the user sees your answer. " +
            "Never enter passwords, payment details or one-time codes, and ask the user before sending messages, " +
            "buying anything, or deleting things."

    override val parametersSchema = """
        {"type":"object","properties":{
          "action":{"type":"string","enum":["read_screen","tap","long_press","type","scroll","swipe","back","home","recents","notifications","quick_settings","open_app","list_apps","wait","return_to_chat"]},
          "element":{"type":"integer","description":"Element number from the last screen read (tap, long_press, type, scroll)."},
          "x":{"type":"integer","description":"Screen x coordinate (tap/long_press without element; swipe start)."},
          "y":{"type":"integer","description":"Screen y coordinate (tap/long_press without element; swipe start)."},
          "x2":{"type":"integer","description":"Swipe end x."},
          "y2":{"type":"integer","description":"Swipe end y."},
          "text":{"type":"string","description":"Text to type (type)."},
          "append":{"type":"boolean","description":"Add to the field's existing text instead of replacing it (type)."},
          "submit":{"type":"boolean","description":"Press Enter/Search/Send on the keyboard after typing (type)."},
          "direction":{"type":"string","enum":["up","down","left","right"],"description":"'down' reveals content further down (scroll)."},
          "app":{"type":"string","description":"App name or package name (open_app)."},
          "seconds":{"type":"number","description":"How long to wait, 0.5-10 (wait)."}
        },"required":["action"]}
    """.trimIndent()

    override fun execute(arguments: String): String {
        val service = AgentAccessibilityService.instance
            ?: return error(
                "UI access is off. Tell the user to open Settings → Tools in LM Playground, tap 'AI UI access', " +
                    "and switch on 'LM Playground AI UI access' in Android's Accessibility settings."
            )
        return try {
            val args = JSONObject(arguments)
            val element = if (args.has("element") && !args.isNull("element")) args.optInt("element") else null
            val result: String = when (val action = args.optString("action")) {
                "read_screen" -> return screen(service, null)
                "list_apps" -> return JSONObject().put(
                    "apps",
                    service.launcherApps().joinToString("\n") { "${it.first} (${it.second})" }
                ).toString()
                "tap", "long_press" -> {
                    val long = action == "long_press"
                    when {
                        element != null -> service.tapElement(element, long)
                        args.has("x") && args.has("y") ->
                            if (service.gestureTap(args.getInt("x").toFloat(), args.getInt("y").toFloat(), long)) "ok"
                            else "Tap failed."
                        else -> return error("$action needs 'element' or 'x' and 'y'")
                    }
                }
                "type" -> {
                    if (!args.has("text")) return error("type needs 'text'")
                    service.typeText(element, args.getString("text"), args.optBoolean("append"), args.optBoolean("submit"))
                }
                "scroll" -> service.scroll(element, args.optString("direction", "down"))
                "swipe" -> {
                    if (!(args.has("x") && args.has("y") && args.has("x2") && args.has("y2"))) {
                        return error("swipe needs x, y, x2 and y2")
                    }
                    if (service.gestureSwipe(
                            args.getInt("x").toFloat(), args.getInt("y").toFloat(),
                            args.getInt("x2").toFloat(), args.getInt("y2").toFloat()
                        )
                    ) "ok" else "Swipe failed."
                }
                "back" -> globalResult(service, AccessibilityService.GLOBAL_ACTION_BACK)
                "home" -> globalResult(service, AccessibilityService.GLOBAL_ACTION_HOME)
                "recents" -> globalResult(service, AccessibilityService.GLOBAL_ACTION_RECENTS)
                "notifications" -> globalResult(service, AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS)
                "quick_settings" -> globalResult(service, AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS)
                "open_app" -> {
                    val app = args.optString("app")
                    if (app.isBlank()) return error("open_app needs 'app'")
                    service.openApp(app).also { Thread.sleep(OPEN_APP_SETTLE_MS) }
                }
                "wait" -> {
                    val ms = (args.optDouble("seconds", 1.0).coerceIn(0.5, 10.0) * 1000).toLong()
                    Thread.sleep(ms)
                    "ok"
                }
                "return_to_chat" -> return JSONObject().put("result", service.openChat()).toString()
                else -> return error("Unknown action '$action'")
            }
            screen(service, result)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            error("Interrupted")
        } catch (e: Exception) {
            error(e.message ?: e.javaClass.simpleName)
        }
    }

    private fun globalResult(service: AgentAccessibilityService, action: Int): String =
        if (service.global(action)) "ok" else "Action failed."

    private fun screen(service: AgentAccessibilityService, result: String?): String {
        if (result != null) Thread.sleep(SETTLE_MS)
        return JSONObject()
            .apply { if (result != null) put("result", result) }
            .put("screen", service.describeScreen())
            .toString()
    }

    private fun error(message: String) = JSONObject().put("error", message).toString()

    companion object {
        const val NAME = "ui_access"
        private const val SETTLE_MS = 900L
        private const val OPEN_APP_SETTLE_MS = 1_200L
    }
}
