package fr.luteal.core.network.sync

import fr.luteal.core.data.repository.UserRepository
import fr.luteal.core.model.SyncMode
import fr.luteal.core.network.auth.AuthVersion
import fr.luteal.core.network.auth.SyncCredentialStore
import fr.luteal.core.network.auth.SyncCredentials
import fr.luteal.core.network.crypto.AccountCodeV2
import fr.luteal.core.network.crypto.RecordCrypto
import fr.luteal.core.network.crypto.RecordSealer
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Thrown when registering or restoring an account would mix a different
 * account into a local Room dataset already bound to another account.
 */
class ForeignAccountBoundException : IllegalStateException(
    "This device already holds records bound to another sync account"
)

/**
 * Registers an operator-blind v2 account on the configured folicular server,
 * stores the resulting credentials in Keystore-backed storage, binds the local
 * dataset to the new account, and turns on [SyncMode.ONLINE_CLOUD].
 *
 * Shared by Settings (tracker sync setup) and Duo (in-place tracker setup and
 * automatic partner provisioning) so every registration path upholds the same
 * cryptographic and dataset-binding invariants.
 */
@Singleton
class SyncAccountRegistrar @Inject constructor(
    private val credentialStore: SyncCredentialStore,
    private val apiClientFactory: FolicularApiClientFactory,
    private val cursorStore: SyncCursorStore,
    private val recordSealer: RecordSealer,
    private val userRepository: UserRepository
) {
    /**
     * Registers a v2 account using the caller-generated [recoveryCode].
     * The recovery code never leaves the device; only the HKDF-derived
     * authentication key (`auth_key`) is sent to the server.
     */
    suspend fun registerV2(recoveryCode: String): SyncCredentials {
        val boundAccount = cursorStore.getDatasetAccountId()
        if (boundAccount != null) {
            throw ForeignAccountBoundException()
        }
        val normalized = AccountCodeV2.normalizeDisplay(recoveryCode)
        val authKeyHex = RecordCrypto.deriveV2AuthKeyHex(normalized)
        val baseUrl = cursorStore.getBaseUrl()
        val client = apiClientFactory.create(baseUrl)
        val result = client.registerV2(
            authKeyHex = authKeyHex,
            deviceName = cursorStore.getDeviceLabel()
        )
        val credentials = SyncCredentials(
            accountId = result.accountId,
            accountCode = normalized,
            deviceToken = result.deviceToken,
            authVersion = AuthVersion.V2
        )
        credentialStore.save(credentials)
        recordSealer.invalidate()
        cursorStore.setDatasetAccountId(result.accountId)
        cursorStore.setBoundBaseUrl(baseUrl)
        userRepository.updateSyncMode(SyncMode.ONLINE_CLOUD)
        return credentials
    }
}
