package com.remotephone

import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.pm.PackageInfoCompat
import java.security.KeyStoreException
import java.security.cert.CertificateExpiredException
import java.security.cert.CertificateNotYetValidException
import java.security.cert.X509Certificate
import java.text.DateFormat
import java.util.Date
import javax.security.auth.x500.X500Principal

/** One row of item_computer: icon by client kind, highlighted when [live], and a red text action. */
fun computerRow(
    ctx: Context, parent: ViewGroup, clientName: String, live: Boolean,
    detail: String, action: String, onAction: () -> Unit
): View = LayoutInflater.from(ctx).inflate(R.layout.item_computer, parent, false).apply {
    findViewById<ImageView>(R.id.icon).apply {
        setImageResource(if (MirrorWebSocketServer.isBrowser(clientName)) R.drawable.ic_globe else R.drawable.ic_monitor)
        backgroundTintList = ctx.getColorStateList(if (live) R.color.accent_soft else R.color.inset_bg)
        imageTintList = ctx.getColorStateList(if (live) R.color.accent_text else R.color.text_secondary)
    }
    findViewById<TextView>(R.id.name).text = MirrorWebSocketServer.displayName(clientName)
    findViewById<TextView>(R.id.detail).text = detail
    findViewById<TextView>(R.id.action).apply {
        text = action
        contentDescription = "$action ${MirrorWebSocketServer.displayName(clientName)}"
        setOnClickListener { onAction() }
    }
}

private fun commonName(principal: X500Principal) =
    Regex("CN=([^,]+)").find(principal.name)?.groupValues?.get(1) ?: principal.name

/** The addresses the certificate is valid for: the one typed in a browser has to be among them. */
private fun servedNames(cert: X509Certificate): List<String> =
    // Reading the names throws on a malformed extension, and Settings must still open to offer Remove.
    // Kind 2 is a host name and 7 an IP address; a browser compares no other kind
    runCatching { cert.subjectAlternativeNames?.filter { it[0] == 2 || it[0] == 7 }?.map { it[1].toString() } }
        .getOrNull().orEmpty()

class SettingsActivity : ComponentActivity() {

    private val pickCertificate = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) askPassword(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)

        bind(R.id.askToggle, Prefs.ASK, Prefs.ask(this))
        bind(R.id.rememberToggle, Prefs.REMEMBER, Prefs.remember(this))
        bind(R.id.multipleToggle, Prefs.MULTIPLE, Prefs.multiple(this))

        findViewById<View>(R.id.backButton).setOnClickListener { finish() }
        findViewById<View>(R.id.forgetButton).setOnClickListener {
            Prefs.forgetRemembered(this)
            showRemembered()
        }
        showCertificate()

        val info = packageManager.getPackageInfo(packageName, 0)
        findViewById<TextView>(R.id.versionText).text = "${info.versionName} (${PackageInfoCompat.getLongVersionCode(info)})"
        findViewById<View>(R.id.sourceRow).setOnClickListener {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/dpk404/remote-phone")))
            } catch (_: ActivityNotFoundException) {}
        }
    }

    override fun onResume() {
        super.onResume()
        showRemembered()  // an Allow may have happened while this screen was in the background
    }

    private fun bind(id: Int, key: String, value: Boolean) {
        findViewById<Switch>(id).apply {
            isChecked = value
            setOnCheckedChangeListener { _, checked -> Prefs.set(this@SettingsActivity, key, checked) }
        }
    }

    private fun showCertificate() {
        val cert = Tls.customCertificate(this)
        val names = cert?.let(::servedNames).orEmpty()
        val expired = cert != null && cert.notAfter.before(Date())
        val refused = expired || (cert != null && names.isEmpty())
        val date = cert?.let { DateFormat.getDateInstance(DateFormat.MEDIUM).format(it.notAfter) }
        findViewById<TextView>(R.id.certName).text = when {
            cert == null -> "Built-in certificate"
            names.isEmpty() -> commonName(cert.subjectX500Principal)
            names.size == 1 -> names[0]
            else -> "${names[0]} +${names.size - 1} more"
        }
        findViewById<TextView>(R.id.certDetail).apply {
            text = when {
                cert == null -> "Browsers ask you to accept it once."
                expired -> "Expired on $date. Browsers will refuse it."
                names.isEmpty() -> "It names no address. Browsers will refuse it."
                else -> "Issued by ${commonName(cert.issuerX500Principal)} \u00B7 expires $date"
            }
            setTextColor(getColor(if (refused) R.color.red_text else R.color.text_muted))
        }
        findViewById<Button>(R.id.certButton).apply {
            text = if (cert == null) "Import" else "Remove"
            setTextColor(getColor(if (cert == null) R.color.accent_text else R.color.red_text))
            setOnClickListener {
                // Files apps report a .p12 as either type
                if (cert == null) try {
                    pickCertificate.launch(arrayOf("application/x-pkcs12", "application/octet-stream"))
                } catch (_: ActivityNotFoundException) {}
                else AlertDialog.Builder(this@SettingsActivity)
                    .setTitle("Remove certificate?")
                    .setMessage("The phone goes back to its built-in certificate the next time mirroring starts.")
                    .setPositiveButton("Remove") { _, _ ->
                        Tls.removeCustom(this@SettingsActivity)
                        showCertificate()
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
        }
    }

    private fun askPassword(file: Uri) {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            hint = "Password"
        }
        val side = (20 * resources.displayMetrics.density).toInt()
        val dialog = AlertDialog.Builder(this)
            .setTitle("Import certificate")
            .setMessage("Enter the password of the file.")
            .setPositiveButton("Import", null)
            .setNegativeButton("Cancel", null)
            .create()
        dialog.setView(input, side, side / 2, side, 0)
        dialog.show()
        // Set after show(), where a click does not close the dialog, so a wrong password can be retyped
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            try {
                // shortcut: read on the main thread, fine for a few kB of local storage; use a thread if cloud files freeze it
                contentResolver.openInputStream(file)!!.use { Tls.import(this, it, input.text.toString().toCharArray()) }
                dialog.dismiss()
                showCertificate()
            } catch (e: Exception) {
                Log.w("SettingsActivity", "Certificate import failed", e)
                dialog.setMessage(when {
                    e is CertificateExpiredException || e is CertificateNotYetValidException ->
                        "This certificate is expired or not valid yet."
                    e is KeyStoreException -> "This file has no certificate with a private key."
                    // The platform names a wrong password only in the text. Anything else is a file it cannot
                    // read, and how it says so differs between Android versions
                    "wrong password" in e.toString() -> "Wrong password."
                    else -> "This phone cannot read the file. Export it again with the older settings shown in the README."
                })
            }
        }
    }

    private fun showRemembered() {
        val live = ScreenCaptureService.watchers().orEmpty().map { it.id }
        val remembered = Prefs.remembered(this).entries.sortedBy { MirrorWebSocketServer.displayName(it.value.name).lowercase() }
        val list = findViewById<LinearLayout>(R.id.rememberedList)
        list.removeAllViews()
        for ((id, computer) in remembered) {
            val kind = if (MirrorWebSocketServer.isBrowser(computer.name)) "Browser" else "Desktop app"
            list.addView(computerRow(
                this, list, computer.name, id in live,
                if (id in live) "$kind \u00B7 connected now" else kind, "Forget"
            ) {
                Prefs.forgetRemembered(this, id)
                showRemembered()
            })
        }
        list.visibility = if (remembered.isEmpty()) View.GONE else View.VISIBLE
        findViewById<TextView>(R.id.rememberedCount).text = "${remembered.size}"
        findViewById<TextView>(R.id.rememberedFooter).text =
            if (remembered.isEmpty()) "No remembered computers yet."
            else "A forgotten computer is asked for again the next time it connects."
        findViewById<View>(R.id.forgetButton).visibility = if (remembered.isEmpty()) View.GONE else View.VISIBLE
    }
}
