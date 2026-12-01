package org.mobileharness.app.platform

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ActionPackagePolicyTest {
    private val home = "registered.home"
    private val apps = setOf("authorized.app")

    @Test fun registeredHomeAllowsNavigationWithoutBeingAnAuthorizedApp() {
        for (action in listOf("tap", "swipe")) {
            assertTrue(ActionPackagePolicy.allowsHomeAction(action))
            assertTrue(ActionPackagePolicy.allowsInput(home, action, apps, apps, home))
        }
        for (action in listOf("launch_app", "press_key", "wait", "finish")) {
            assertTrue(ActionPackagePolicy.allowsHomeAction(action))
        }
    }

    @Test fun homeDoesNotGainTextOrLongPressAccessEvenIfAlsoListedAsAnApp() {
        for (action in listOf("input_text", "long_press", "unknown")) {
            assertFalse(ActionPackagePolicy.allowsHomeAction(action))
            assertFalse(ActionPackagePolicy.allowsInput(home, action, apps + home, apps + home, home))
        }
    }

    @Test fun otherLaunchersAndUnapprovedDestinationsRemainBlocked() {
        for (pkg in listOf(null, "other.launcher", "unapproved.app")) {
            for (action in listOf("tap", "swipe", "long_press", "input_text")) {
                assertFalse(ActionPackagePolicy.allowsInput(pkg, action, apps, apps, home))
            }
        }
        assertFalse(ActionPackagePolicy.allowsInput(home, "swipe", apps, apps, null))
    }

    @Test fun appInputStillRequiresBothCallerAndSessionAuthorization() {
        for (action in listOf("tap", "swipe", "long_press", "input_text")) {
            assertTrue(ActionPackagePolicy.allowsInput("authorized.app", action, apps, apps, home))
            assertFalse(ActionPackagePolicy.allowsInput("authorized.app", action, emptySet(), apps, home))
            assertFalse(ActionPackagePolicy.allowsInput("authorized.app", action, apps, emptySet(), home))
        }
    }
}
