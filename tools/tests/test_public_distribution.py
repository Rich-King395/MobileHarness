"""Offline contracts for the public channels and their local-data boundary."""
from pathlib import Path
import re
import unittest

ROOT = Path(__file__).resolve().parents[2]


class PublicDistributionTests(unittest.TestCase):
    def test_public_measurement_does_not_replace_local_research_install(self):
        gradle = (ROOT / 'android-app/app/build.gradle.kts').read_text('utf-8')
        self.assertIn('applicationIdSuffix = ".deployment.public"', gradle)
        self.assertIn('"assembleDeploymentPublic"', gradle)
        self.assertIn('signingConfigs.getByName("localRelease") else null', gradle)
        self.assertIn('manifest.srcFile("src/deployment/AndroidManifest.xml")', gradle)
        self.assertIn('kotlin.directories += "src/deployment/java"', gradle)

    def test_all_published_channels_are_excluded_from_gui_targets(self):
        text = (ROOT / 'android-app/app/src/main/java/org/mobileharness/app/platform/AppChannels.kt').read_text('utf-8')
        self.assertIn('org.mobileharness.app.deployment.public', text)
        self.assertRegex(text, r'setOf\([^\n]*PUBLIC_DEPLOYMENT_PACKAGE')

    def test_new_profiles_have_no_real_service_address(self):
        text = (ROOT / 'android-app/app/src/main/java/org/mobileharness/app/core/Contracts.kt').read_text('utf-8')
        self.assertIn('val baseUrl: String = ""', text)
        for path in (ROOT/'prompts').glob('v*/request-profiles.json'):
            self.assertNotRegex(path.read_text('utf-8'), r'https://(?!example\.invalid)[^"\s]+')

    def test_guides_do_not_link_to_private_experiment_results(self):
        for filename in ('README.md', 'README.en.md', 'docs/MEASUREMENT_GUIDE.md', 'docs/MEASUREMENT_GUIDE.en.md'):
            text = (ROOT/filename).read_text('utf-8')
            for forbidden in ('local-data/', 'docs/acceptance/results/', 'docs/performance/records/', 'recovery-four-phones'):
                self.assertNotIn(forbidden, text)


if __name__ == '__main__':
    unittest.main()
