package org.hermesmobile.app

import org.hermesmobile.app.background.ApprovalAlertKey
import org.hermesmobile.app.background.ApprovalAlertOpen
import org.hermesmobile.app.data.CanonicalApprovalInbox
import org.hermesmobile.app.data.ManagementTarget
import org.hermesmobile.app.network.CanonicalRuntimeBinding
import org.hermesmobile.app.ui.ApprovalCheck
import org.hermesmobile.app.ui.Words
import org.junit.Assert.*
import org.junit.Test

class ApprovalCheckTest {
    private val owner = CanonicalRuntimeBinding(
        ManagementTarget("a".repeat(64), "https://fixture.invalid/", "default", "actor"),
        "home", "profile", "runtime", 1
    )
    private val partial = CanonicalApprovalInbox(owner, emptyList(), 1, 2, incomplete = true, hasNextBatch = true)
    private val delivery = ApprovalAlertOpen(ApprovalAlertKey("b".repeat(64), 7))

    @Test fun oldBatchExpiresAndCannotBeReusedAcrossAnotherReadDeliveryOrConnection() {
        val batch = ApprovalCheck(4, 2, 90, 100, partial, alert = delivery)
        assertTrue(batch.freshFor(4, 2, delivery, 100))
        assertTrue(batch.freshFor(4, 2, delivery, 120_100))
        assertFalse(batch.freshFor(4, 2, delivery, 120_101))
        assertFalse(batch.freshFor(4, 2, delivery, 99))
        assertFalse(batch.freshFor(4, 3, delivery, 101))
        assertFalse(batch.freshFor(5, 2, delivery, 101))
        assertFalse(batch.freshFor(4, 2, null, 101))
        assertFalse(batch.freshFor(4, 2, ApprovalAlertOpen(delivery.key), 101))
        assertFalse(batch.toString().contains(delivery.key.value))
    }

    @Test fun failedReadMayDisplayOldBatchButCannotOpenAReview() {
        val failure = ApprovalCheck(4, 3, 110, 100, partial, Words.TodayApprovalReadFailed, delivery)
        assertFalse(failure.freshFor(4, 3, delivery, 111))
        assertFalse(ApprovalCheck(4, 3, 110, 100, null).freshFor(4, 3, null, 111))
        assertTrue(ApprovalCheck(4, 3, 110, 111, partial).freshFor(4, 3, null, 111))
    }
}
