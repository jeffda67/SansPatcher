package com.sans.patchloader

import android.app.Activity
import android.content.ContentValues
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.provider.Settings
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.io.File
import java.io.FileOutputStream

/**
 * Sans Patcher — one screen, no libraries.
 *
 * Pick any APK + any .so, PATCH, and get an installable APK back that
 * loads the .so at launch (the LibLoader method: a <clinit> hook on
 * UnityPlayerActivity calling System.loadLibrary). No root, no Termux,
 * no Frida. The patched APK keeps the original package name and
 * versionCode, and is re-signed with the app's own self-signed key —
 * the game never validates the signing cert and entitlement is by app
 * ID, so it authenticates and plays multiplayer exactly like the
 * original (see ANTI_CHEAT_HUNT.md).
 *
 * v1 scope: Unity games only (UnityPlayerActivity must be present).
 * Non-Unity APKs are refused with a plain message, not a crash.
 */
class MainActivity : Activity() {

    private lateinit var apkLabel: TextView
    private lateinit var soLabel: TextView
    private lateinit var libNameEdit: EditText
    private lateinit var patchButton: Button
    private lateinit var installButton: Button
    private lateinit var logView: TextView
    private lateinit var scrollView: ScrollView

    private var apkUri: Uri? = null
    private var soUri: Uri? = null
    private var apkName: String = "game.apk"
    private var outputUri: Uri? = null

    companion object {
        private const val REQ_PICK_APK = 1001
        private const val REQ_PICK_SO = 1002
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()
    }

    // ---------- UI ----------

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun buildUi() {
        val pad = dp(16)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }

        root.addView(TextView(this).apply {
            text = "Sans Patcher"
            textSize = 26f
            setPadding(0, 0, 0, dp(4))
        })
        root.addView(TextView(this).apply {
            text = "Patch any Unity APK to load any .so — no root needed."
            setPadding(0, 0, 0, dp(12))
        })

        val pickApkButton = Button(this).apply {
            text = "Pick APK"
            setOnClickListener { pickFile(REQ_PICK_APK) }
        }
        root.addView(pickApkButton)

        apkLabel = TextView(this).apply {
            text = "No APK picked"
            setPadding(0, 0, 0, dp(8))
        }
        root.addView(apkLabel)

        val pickSoButton = Button(this).apply {
            text = "Pick .so"
            setOnClickListener { pickFile(REQ_PICK_SO) }
        }
        root.addView(pickSoButton)

        soLabel = TextView(this).apply {
            text = "No .so picked"
            setPadding(0, 0, 0, dp(8))
        }
        root.addView(soLabel)

        root.addView(TextView(this).apply { text = "Library name (auto-filled from the .so)" })
        libNameEdit = EditText(this).apply { setSingleLine(true) }
        root.addView(libNameEdit, ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        patchButton = Button(this).apply {
            text = "PATCH"
            textSize = 22f
            gravity = Gravity.CENTER
            setOnClickListener { onPatch() }
        }
        val patchParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        patchParams.topMargin = dp(12)
        patchParams.bottomMargin = dp(12)
        root.addView(patchButton, patchParams)

        installButton = Button(this).apply {
            text = "Install patched APK"
            textSize = 18f
            gravity = Gravity.CENTER
            isEnabled = false
            setOnClickListener { onInstall() }
        }
        root.addView(installButton, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        root.addView(TextView(this).apply { text = "Log" })
        logView = TextView(this).apply {
            textSize = 13f
            setTextIsSelectable(true)
        }
        root.addView(logView)

        scrollView = ScrollView(this).apply { addView(root) }
        setContentView(scrollView)
    }

    // ---------- Log ----------

    private fun log(msg: String) {
        runOnUiThread {
            logView.append(msg + "\n")
            scrollView.post { scrollView.fullScroll(ScrollView.FOCUS_DOWN) }
        }
    }

    // ---------- File pickers ----------

    private fun pickFile(requestCode: Int) {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        @Suppress("DEPRECATION")
        startActivityForResult(intent, requestCode)
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        val name = queryName(uri)
        when (requestCode) {
            REQ_PICK_APK -> {
                apkUri = uri
                apkName = name
                apkLabel.text = "APK: $name"
            }
            REQ_PICK_SO -> {
                soUri = uri
                soLabel.text = ".so: $name"
                libNameEdit.setText(PatchEngine.libNameFromFileNameOrNull(name) ?: "")
            }
        }
        try {
            contentResolver.takePersistableUriPermission(
                uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (e: Exception) {
            // Not fatal — the Uri is still readable for this session.
        }
    }

    private fun queryName(uri: Uri): String {
        try {
            contentResolver.query(uri, null, null, null, null)?.use { c ->
                val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (c.moveToFirst() && idx >= 0) {
                    return c.getString(idx) ?: uri.lastPathSegment ?: "unknown"
                }
            }
        } catch (e: Exception) {
        }
        return uri.lastPathSegment ?: "unknown"
    }

    // ---------- Patch ----------

    private fun onPatch() {
        val apk = apkUri
        val so = soUri
        if (apk == null) {
            log("Pick an APK first")
            return
        }
        if (so == null) {
            log("Pick a .so first")
            return
        }
        val libName = libNameEdit.text.toString().trim()
        if (libName.isEmpty()) {
            log("Library name is empty — pick the .so again")
            return
        }
        patchButton.isEnabled = false
        installButton.isEnabled = false
        Thread {
            try {
                doPatch(apk, so, libName)
            } finally {
                runOnUiThread { patchButton.isEnabled = true }
            }
        }.start()
    }

    private fun doPatch(apkUri: Uri, soUri: Uri, libName: String) {
        log("== Sans Patcher ==")
        try {
            // 1. Copy the picked files into app-private working storage.
            val workDir = File(cacheDir, "patch").apply { mkdirs() }
            val inApk = File(workDir, "input.apk")
            val inSo = File(workDir, libNameToFileName(libName))
            contentResolver.openInputStream(apkUri)?.use { input ->
                FileOutputStream(inApk).use { output -> input.copyTo(output) }
            } ?: run { log("Could not read the APK"); return }
            contentResolver.openInputStream(soUri)?.use { input ->
                FileOutputStream(inSo).use { output -> input.copyTo(output) }
            } ?: run { log("Could not read the .so"); return }
            log("APK: ${inApk.length()} bytes, .so: ${inSo.length()} bytes")

            // 2. Patch + sign with the app's own key.
            val signingKey = KeystoreHelper.getOrCreate()
            val outApk = File(workDir, "patched.apk")
            log("Patching (this takes a while on big APKs)...")
            val result = PatchEngine.patch(
                inApk, inSo, outApk, workDir,
                signingKey.privateKey, signingKey.certs,
                PatchEngine.DEFAULT_MIN_SDK
            )
            log("Patched ${result.patchedDexName}, lib \"$libName\"")
            log("Output: ${result.outputSize} bytes, md5 ${result.outputMd5}")

            // 3. Write the output APK to Downloads (MediaStore, no permission needed).
            val outName = apkName.removeSuffix(".apk") + "_patched.apk"
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, outName)
                put(MediaStore.Downloads.MIME_TYPE, "application/vnd.android.package-archive")
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            }
            val uri = contentResolver.insert(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI, values
            ) ?: run { log("Could not create the output file in Downloads"); return }
            contentResolver.openOutputStream(uri)?.use { output ->
                outApk.inputStream().use { input -> input.copyTo(output) }
            } ?: run { log("Could not write the output APK"); return }
            outputUri = uri
            log("Saved to Downloads/$outName")
            log("Uninstall the original game first (different signature), then install this one.")
            runOnUiThread { installButton.isEnabled = true }
        } catch (e: PatchEngine.PatchException) {
            log("Patch failed: ${e.message}")
        } catch (e: Throwable) {
            // Throwable, not just Exception: v1.0 died here on an
            // OutOfMemoryError (an Error, not an Exception), which escaped
            // the catch and crashed the whole app with no message. Now any
            // failure lands in the log instead of killing the app.
            log("Patch failed: $e")
        }
    }

    private fun libNameToFileName(libName: String): String {
        // The engine derives the lib name from the filename, so keep the
        // file named lib<name>.so.
        return "lib$libName.so"
    }

    // ---------- Install ----------

    private fun onInstall() {
        val uri = outputUri ?: run {
            log("Nothing to install yet — patch first")
            return
        }
        if (!packageManager.canRequestPackageInstalls()) {
            log("Allow this app to install unknown apps, then tap Install again.")
            startActivity(
                Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:$packageName")
                )
            )
            return
        }
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        startActivity(intent)
    }
}
