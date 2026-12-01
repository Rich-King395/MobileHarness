package org.mobileharness.app.measurement

import android.content.ContentProvider
import android.content.ContentValues
import android.content.pm.PackageManager
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.Process
import org.mobileharness.app.BuildConfig

/** One authenticated RAM channel; no files, stored screenshots, queries or arbitrary callers. */
class VisualCodecAbInputProvider : ContentProvider() {
    override fun onCreate(): Boolean = true
    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        authorize()
        if (!BuildConfig.MEASUREMENT_ENABLED || method != "open" || extras?.isEmpty == false)
            throw IllegalArgumentException("INPUT_REJECTED")
        val group = VisualCodecGroup.entries.firstOrNull { it.name == arg } ?: throw IllegalArgumentException("INPUT_REJECTED")
        return Bundle().apply { putParcelable("channel", VisualCodecAbRegistry.openInput(group)) }
    }
    private fun authorize() {
        val value = context ?: throw SecurityException("UNAUTHORIZED_PEER")
        value.enforceCallingPermission(PERMISSION, "UNAUTHORIZED_PEER")
        val caller = Binder.getCallingUid()
        val expected = try { value.packageManager.getApplicationInfo("org.mobileharness.app", 0).uid }
            catch (_: PackageManager.NameNotFoundException) { throw SecurityException("UNAUTHORIZED_PEER") }
        if (!RealCaptureCallerPolicy.accepts(caller, expected, Process.myUid(),
                value.packageManager.checkSignatures(caller, Process.myUid()) == PackageManager.SIGNATURE_MATCH))
            throw SecurityException("UNAUTHORIZED_PEER")
    }
    private fun unsupported(): Nothing { authorize(); throw UnsupportedOperationException("UNSUPPORTED_METHOD") }
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = unsupported()
    override fun getType(uri: Uri): String? = unsupported()
    override fun insert(uri: Uri, values: ContentValues?): Uri? = unsupported()
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = unsupported()
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = unsupported()
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor = unsupported()
    companion object { const val PERMISSION = "org.mobileharness.app.measurement.permission.REAL_CAPTURE_INPUT" }
}
