package com.druk.lmplayground.tools

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.provider.Settings

/**
 * The Android-level permissions behind the "AI file access" and "AI UI access"
 * tools. Switching a tool on in Settings → Tools only offers it to the model;
 * Android still has to grant the matching special access, which only the user
 * can do from a system screen.
 */
object AgentPermissions {

    /** null when [toolName] needs no special permission. */
    fun isGranted(context: Context, toolName: String): Boolean? = when (toolName) {
        FileAccessTool.NAME -> Environment.isExternalStorageManager()
        UiAccessTool.NAME -> AgentAccessibilityService.isEnabled(context)
        RootShellTool.NAME -> RootShellTool.suPresent()
        else -> null
    }

    /** Opens the system screen where the user grants the permission for [toolName]. */
    fun openSettings(context: Context, toolName: String) {
        val intents = when (toolName) {
            FileAccessTool.NAME -> listOf(
                Intent(
                    Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                    Uri.parse("package:${context.packageName}")
                ),
                Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION),
            )
            UiAccessTool.NAME -> listOf(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            // Root is granted inside Magisk (or KernelSU) on the first `su`
            // call; the best we can do is open the root manager.
            RootShellTool.NAME -> listOfNotNull(
                context.packageManager.getLaunchIntentForPackage("com.topjohnwu.magisk"),
                context.packageManager.getLaunchIntentForPackage("me.weishu.kernelsu"),
            )
            else -> return
        }
        for (intent in intents) {
            try {
                context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                return
            } catch (_: ActivityNotFoundException) {
            }
        }
    }

    /**
     * Sideloaded apps on Android 13+ can't enable an accessibility service
     * until "Allow restricted settings" is turned on in the app's info page.
     */
    fun openAppInfo(context: Context) {
        val intent = Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.parse("package:${context.packageName}")
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try { context.startActivity(intent) } catch (_: ActivityNotFoundException) {}
    }
}
