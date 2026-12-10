# LM Playground: AI file access + AI UI access

This is a modified version of LM Playground 1.10.3 (MIT license, by Andriy Druk).
It adds two new switches under **Settings → Tools**:

- **AI file access**: the loaded model can list, read, write, append, make folders, move or rename, copy, delete, and search files in your phone's storage.
- **AI UI access**: the model can read what's on your screen and tap, long-press, type, scroll, swipe, press Back/Home/Recents, open notifications or quick settings, launch apps, and switch back to the chat when it's done.

- **AI root shell** (rooted phones only, Magisk or KernelSU): the model can run shell commands and multi-line scripts as root and read their output. The working folder carries over between commands, and each result reports the exit code. There's an **Ask before each root command** switch, on by default. While it's on, every command shows up as a notification with **Run** and **Block** buttons, and nothing runs until you tap Run.

All three switches are off by default. You can also turn them on or off for a single model from that model's settings sheet, the same way as the existing tools.

## Build the APK with GitHub (no PC setup needed)

1. Sign in at github.com and open https://github.com/andriydruk/LMPlayground. Click **Fork**, then **Create fork**.
2. In your fork, click **Add file → Upload files**. Unzip `lm-playground-ai-access-changes.zip` and drag the **`android`** and **`.github`** folders, plus this README, into the page. GitHub keeps the folder paths and replaces the matching files. Click **Commit changes**.
   - On a phone browser, folder drag-and-drop may not work. In that case, use a computer or a tablet browser for this step.
3. Open the **Actions** tab. GitHub turns Actions off for new forks, so click **"I understand my workflows, go ahead and enable them"**.
4. On the left, click **Build APK (AI file + UI access)**, then **Run workflow**. The build takes roughly 20 to 40 minutes because the AI engine is compiled from source.
   - A run named **"Deploy to Google Play Internal"** will fail. That's the original developer's Play Store upload, and it needs his private keys. Ignore it, or disable it from its own page in the Actions tab.
5. When the build is green, open the run and download **lm-playground-agent-apk** under *Artifacts*. It's a zip file with the APK inside.

## Install and turn it on (Android 13)

1. Install the APK. It installs as a separate app (`com.druk.lmplayground.debug`), so any Play Store copy stays where it is. Download a model in the new app.
2. **Settings → Tools → AI file access**: turn it on. Android opens *All files access*. Allow it.
3. **Settings → Tools → AI UI access**: turn it on. Android opens *Accessibility* settings. Find **LM Playground AI UI access** and turn it on.
   - **If that switch is greyed out** ("Restricted setting"): Android 13 blocks accessibility for apps that weren't installed from an app store. Tap **Open App info** in the tool's row, open the **⋮** menu in the top-right corner, choose **Allow restricted settings**, then go back and turn the service on.
4. Use a model that supports tool calling. The model list shows a tools badge on those. Recent Qwen models are a good starting point. Larger models are far more reliable at multi-step phone control than tiny ones.

## Root shell setup

1. **Settings → Tools → AI root shell**: turn it on. If the row says no root was found, Magisk isn't active.
2. Allow notifications for LM Playground, so the Run/Block approvals can appear.
3. The first time the model runs a command, Magisk asks whether to grant LM Playground superuser access. Tap **Grant**. If you denied it by mistake, change it in Magisk under **Superuser**.
4. Only turn off **Ask before each root command** if you trust the model to run anything on its own.

## What to expect

- During a phone task, the app shows each step in the chat as a tool call: the action it took, plus the screen it saw afterwards.
- One reply can use up to 40 tool steps when UI access is on, and 15 when only file access is on. The original limit is 5.
- Every screen read adds text to the conversation. Long tasks can fill a small context window, so raise the context size in the model's settings if replies cut off.
- The model's instructions tell it never to type passwords, payment details or one-time codes. They also tell it to check with you before sending messages, buying things or deleting things. You can change this in `UiAccessTool.kt`.
- To stop a task, return to LM Playground and press Stop.

## Files changed

New:
- `android/app/src/main/java/com/druk/lmplayground/tools/FileAccessTool.kt`
- `android/app/src/main/java/com/druk/lmplayground/tools/UiAccessTool.kt`
- `android/app/src/main/java/com/druk/lmplayground/tools/AgentAccessibilityService.kt`
- `android/app/src/main/java/com/druk/lmplayground/tools/AgentPermissions.kt`
- `android/app/src/main/java/com/druk/lmplayground/tools/RootShellTool.kt`
- `android/app/src/main/res/xml/agent_accessibility_service.xml`
- `android/app/src/main/res/values/strings_agent.xml`
- `.github/workflows/build-agent-apk.yml`

Modified:
- `AndroidManifest.xml`: adds the all-files permission, the launcher-app query, and the accessibility service
- `tools/DefaultToolRegistry.kt`: registers the two new tools
- `settings/ToolsScreen.kt`: adds the titles and icons, the permission prompt, and the "restricted settings" help
- `conversation/GenerationCoordinator.kt`: raises the tool-step limit when these tools are on
