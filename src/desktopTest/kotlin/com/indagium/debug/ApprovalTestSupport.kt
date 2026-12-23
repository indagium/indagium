package com.indagium.debug

import com.indagium.awaitUntil
import com.indagium.ui.AppState
import com.indagium.ui.ExternalDeviceAiApproval
import kotlinx.coroutines.runBlocking

/** Waits for the app to ask the user about an external client's request and returns that request. */
internal fun AppState.awaitExternalApproval(): ExternalDeviceAiApproval = runBlocking {
    awaitUntil("an approval request") { externalDeviceAiApprovals.isNotEmpty() }
    externalDeviceAiApprovals.first()
}
