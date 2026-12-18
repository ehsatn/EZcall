package app.ezcall.android

import app.ezcall.android.CallAudio.Setup.Method
import org.junit.Assert.assertEquals
import org.junit.Test

class SetupRecommendationTest {
    @Test fun xiaomiDistinguishesServiceAvailabilityFromPermission() {
        assertEquals(R.string.s_shizuku_check, shizukuSetupDetail(true, false, false))
        assertEquals(R.string.s_shizuku_allow, shizukuSetupDetail(true, true, false))
        assertEquals(R.string.s_shizuku_ready, shizukuSetupDetail(true, true, true))
        assertEquals(R.string.s_audio_shizuku_detail, shizukuSetupDetail(false, true, false))
    }

    @Test fun guideStartsAtTheFirstMissingRequirement() {
        assertEquals(MainActivity.Step.LINK, recommendedGuideStep(false, true, true, true, true))
        assertEquals(MainActivity.Step.SHARING, recommendedGuideStep(true, true, true, false, true))
        assertEquals(MainActivity.Step.SHARING, recommendedGuideStep(true, false, true, true, true))
        assertEquals(MainActivity.Step.SHARING, recommendedGuideStep(true, true, false, true, false))
        assertEquals(MainActivity.Step.AUDIO, recommendedGuideStep(true, true, true, true, false))
        assertEquals(MainActivity.Step.CALL_TEST, recommendedGuideStep(true, true, true, true, true))
    }

    @Test fun keepsAvailableChoices() {
        for (method in Method.entries) {
            assertEquals(method, recommendedSetupMethod(method, true, true, true))
        }
    }

    @Test fun neverSuggestsRootWithoutAnExistingChoice() {
        assertEquals(Method.SHIZUKU, recommendedSetupMethod(null, true, true, true))
        assertEquals(Method.WIRELESS, recommendedSetupMethod(null, true, true, false))
        assertEquals(Method.USB, recommendedSetupMethod(null, false, true, false))
    }

    @Test fun fallsBackWhenSavedMethodIsUnavailable() {
        assertEquals(Method.USB, recommendedSetupMethod(Method.WIRELESS, false, false, false))
        assertEquals(Method.WIRELESS, recommendedSetupMethod(Method.ROOT, true, false, false))
        assertEquals(Method.WIRELESS, recommendedSetupMethod(Method.SHIZUKU, true, false, false))
    }
}
