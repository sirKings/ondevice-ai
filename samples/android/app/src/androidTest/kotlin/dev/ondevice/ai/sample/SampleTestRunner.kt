package dev.ondevice.ai.sample

import android.os.Bundle
import androidx.test.runner.AndroidJUnitRunner

/** Acceptance tests must never open or modify the user-facing example's app data. */
class SampleTestRunner : AndroidJUnitRunner() {
    override fun onCreate(arguments: Bundle?) {
        requireIsolatedTarget()
        super.onCreate(arguments)
    }

    override fun onStart() {
        requireIsolatedTarget()
        super.onStart()
    }

    private fun requireIsolatedTarget() {
        check(targetContext.packageName == "dev.ondevice.ai.sample.testhost") {
            "Sample instrumentation requires the isolated automation flavor."
        }
    }
}
