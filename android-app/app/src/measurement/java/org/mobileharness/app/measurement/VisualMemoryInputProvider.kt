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

/** The existing signature capability grants this fixed diagnostic ingress, never file access. */
class VisualMemoryInputProvider : ContentProvider() {
    override fun onCreate() = true
    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        authorize()
        if (!BuildConfig.MEASUREMENT_ENABLED || method != "open" || extras?.isEmpty == false) throw IllegalArgumentException("INPUT_REJECTED")
        val pieces = arg.orEmpty().split(':')
        if (pieces.size != 2) throw IllegalArgumentException("INPUT_REJECTED")
        val app = runCatching { VisualMemoryApp.valueOf(pieces[0]) }.getOrNull() ?: throw IllegalArgumentException("INPUT_REJECTED")
        val role = runCatching { VisualMemoryRole.valueOf(pieces[1]) }.getOrNull() ?: throw IllegalArgumentException("INPUT_REJECTED")
        val fd = VisualMemoryRegistry.openInput(app, role)
        return Bundle().apply { putParcelable("channel", fd) }
    }
    private fun authorize() {
        val value = context ?: throw SecurityException("UNAUTHORIZED_PEER")
        value.enforceCallingPermission(RealCaptureAbInputProvider.PERMISSION, "UNAUTHORIZED_PEER")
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
}
