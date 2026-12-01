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

/** Signature and per-call UID checked capability; exposes no file, query or stored pixels. */
class RealCaptureAbInputProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        authorizeCaller()
        if (!BuildConfig.MEASUREMENT_ENABLED || method != "open" || extras?.isEmpty == false)
            throw IllegalArgumentException("INPUT_REJECTED")
        val app = runCatching { RealCaptureApp.valueOf(arg.orEmpty()) }.getOrNull()
            ?: throw IllegalArgumentException("INPUT_REJECTED")
        val client = RealCaptureAbRegistry.openInput(app)
        // Session retains this local client FD until READY2 confirms remote deserialization.
        // The PFD is never closed here before ContentProvider's Binder transport parcels the Bundle.
        return Bundle().apply { putParcelable("channel", client) }
    }

    private fun authorizeCaller() {
        val value = context ?: throw SecurityException("UNAUTHORIZED_PEER")
        value.enforceCallingPermission(PERMISSION, "UNAUTHORIZED_PEER")
        val caller = Binder.getCallingUid()
        val expected = try { value.packageManager.getApplicationInfo(DEBUG_PACKAGE, 0).uid }
        catch (_: PackageManager.NameNotFoundException) { throw SecurityException("UNAUTHORIZED_PEER") }
        if (!RealCaptureCallerPolicy.accepts(caller, expected, Process.myUid(),
                value.packageManager.checkSignatures(caller, Process.myUid()) == PackageManager.SIGNATURE_MATCH))
            throw SecurityException("UNAUTHORIZED_PEER")
    }

    private fun unsupported(): Nothing {
        authorizeCaller()
        throw UnsupportedOperationException("UNSUPPORTED_METHOD")
    }
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = unsupported()
    override fun getType(uri: Uri): String? = unsupported()
    override fun insert(uri: Uri, values: ContentValues?): Uri? = unsupported()
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = unsupported()
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = unsupported()
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor = unsupported()

    companion object {
        const val PERMISSION = "org.mobileharness.app.measurement.permission.REAL_CAPTURE_INPUT"
        private const val DEBUG_PACKAGE = "org.mobileharness.app"
    }
}

/** Actual Binder identity is required; local/self calls and same-cert unrelated packages fail closed. */
internal object RealCaptureCallerPolicy {
    fun accepts(callingUid: Int, expectedDebugUid: Int, measurementUid: Int, signatureMatched: Boolean): Boolean =
        callingUid >= 0 && expectedDebugUid >= 0 && callingUid != measurementUid &&
            callingUid == expectedDebugUid && signatureMatched
}
