package org.hermesmobile.app.background

import kotlinx.coroutines.withTimeoutOrNull
import org.hermesmobile.app.HermesApplication
import org.hermesmobile.app.data.StoredManagementLogin
import org.hermesmobile.app.network.GatewayUnavailable
import org.hermesmobile.app.network.HermesHttpException
import org.hermesmobile.app.network.ManagementClient

/** Probe the existing HTTPS listener before reserving a one-use refresh token. */
internal suspend fun renewMonitorSignIn(
    app: HermesApplication, api: ManagementClient, login: StoredManagementLogin,
    allowed: suspend () -> Boolean
) {
    check(api.base.isHttps)
    withTimeoutOrNull(15_000) {
        try {
            api.identity(login.tokens)
        } catch (error: HermesHttpException) {
            // An expired access token can still prove that the private listener is reachable.
            if (error.code != 401) throw error
        }
        true
    } ?: throw GatewayUnavailable()
    app.managementRenewal.renew(login, permit = allowed, refresh = api::refresh)
}
