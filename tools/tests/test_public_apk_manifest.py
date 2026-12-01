from pathlib import Path
import sys
import unittest

sys.path.insert(0,str(Path(__file__).resolve().parents[1]))
import prepare_public_release as tool


class PublicApkManifestTests(unittest.TestCase):
    def xml(self,edition='release',debug='false',panel_exported='false'):
        panel=f'<activity android:name="org.mobileharness.app.measurement.DeploymentMeasurementActivity" android:exported="{panel_exported}" />' if edition=='deployment' else ''
        return f'''<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="{tool.IDENTITIES[edition]}" android:versionName="0.11.0-beta.1" android:versionCode="23">
        <uses-sdk android:minSdkVersion="30"/><application android:debuggable="{debug}" android:allowBackup="false" android:usesCleartextTraffic="false">
        <activity android:name="org.mobileharness.app.MainActivity"/>
        <service android:name="{tool.baseline.SERVICE_CLASS}" android:permission="android.permission.BIND_ACCESSIBILITY_SERVICE"/>
        <receiver android:name="{tool.baseline.CONTROL_CLASS}" android:exported="false"/>{panel}</application></manifest>'''

    def test_both_public_identities_validate(self):
        for edition in tool.IDENTITIES:self.assertEqual(tool.IDENTITIES[edition],tool.inspect_manifest(self.xml(edition),edition)['application_id'])

    def test_local_research_identity_is_rejected(self):
        text=self.xml('deployment').replace(tool.IDENTITIES['deployment'],'org.mobileharness.app.deployment')
        with self.assertRaisesRegex(tool.baseline.VerificationError,'PUBLIC_PACKAGE_MISMATCH'):tool.inspect_manifest(text,'deployment')

    def test_debuggable_or_exported_measurement_is_rejected(self):
        for text in (self.xml('deployment',debug='true'),self.xml('deployment',panel_exported='true')):
            with self.assertRaises(tool.baseline.VerificationError):tool.inspect_manifest(text,'deployment')

    def test_service_addresses_are_detected_without_printing_them(self):
        address=('https://'+'token-plan.'+'invalid.example/v1').encode()
        self.assertIsNotNone(tool.MODEL_ADDRESS.search(address))
        self.assertIsNone(tool.MODEL_ADDRESS.search(b'https://example.invalid/v1'))
