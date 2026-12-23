package sk.tvhclient.shared.api

import sk.tvhclient.shared.model.ServerInfo

sealed class ConnectionResult {
    /** [httpsRedirect] M904 (issue #71): saved as http, but the server sent the request on to https. */
    data class Success(val info: ServerInfo, val httpsRedirect: Boolean = false) : ConnectionResult()
    data class AuthFailed(val httpCode: Int) : ConnectionResult()
    data class HttpError(val httpCode: Int) : ConnectionResult()
    data class NetworkError(val message: String) : ConnectionResult()
}
