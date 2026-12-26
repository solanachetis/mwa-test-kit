package io.github.solanachetis.mwatestkit.seekerconnect

import com.solanamobile.seekerconnect.SeekerConnectConfig
import com.solanamobile.seekerconnect.SeekerConnectException
import com.solanamobile.seekerconnect.SeekerConnectException.Code
import com.solanamobile.seekerconnect.SeekerLink
import com.solanamobile.seekerconnect.SeekerWallet
import com.solanamobile.seekerconnect.WalletAvailability
import io.github.solanachetis.mwatestkit.FakeWallet
import kotlinx.coroutines.delay
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/** What happens when the app opens the wallet. */
public enum class WalletLaunch {
    CONNECTS,

    /** The user comes back to the app before the wallet has connected: the app knows at once. */
    CLOSED_BEFORE_CONNECTING,

    /** The wallet opens but never connects back: the app waits for its association timeout. */
    NEVER_CONNECTS,
}

/**
 * Connects Seeker Connect to a [FakeWallet], in place of the phone's wallet:
 *
 * `SeekerConnect(config, FakeSeekerLink<Unit>(FakeWallet()))`
 *
 * [H] is whatever your code gives as the host. It is never used, so tests can pass anything.
 */
public class FakeSeekerLink<H>(public val wallet: FakeWallet = FakeWallet()) : SeekerLink<H> {
    /** Which wallet the pretend phone has. */
    @Volatile
    public var availability: WalletAvailability = WalletAvailability.CERTIFIED

    /** Wallet addresses the phone can open, besides the one of [wallet]. */
    @Volatile
    public var otherWalletUris: Set<String> = emptySet()

    /** What the next launches of the wallet do. */
    @Volatile
    public var walletLaunch: WalletLaunch = WalletLaunch.CONNECTS

    private val launchList = CopyOnWriteArrayList<String?>()
    private val opened = AtomicInteger()
    private val open = AtomicInteger()

    /** The address used by each wallet launch, oldest first. Null when the phone chooses among its wallets. */
    public val launches: List<String?> get() = launchList.toList()

    /** Sessions that connected, closed ones included. */
    public val sessionsOpened: Int get() = opened.get()

    /** Sessions still open, or still trying to connect. Should be 0 at the end of a test. */
    public val openSessions: Int get() = open.get()

    override fun walletAvailability(config: SeekerConnectConfig): WalletAvailability = availability

    override suspend fun <T> transact(
        host: H,
        config: SeekerConnectConfig,
        walletUriBase: String?,
        block: suspend (SeekerWallet) -> T,
    ): T {
        val installed = availability
        if (installed == WalletAvailability.NONE) {
            throw SeekerConnectException(Code.NO_WALLET_FOUND, "No Mobile Wallet Adapter wallet is installed")
        }
        val target = when {
            walletUriBase != null && (walletUriBase == wallet.walletUriBase || walletUriBase in otherWalletUris) -> walletUriBase
            installed == WalletAvailability.CERTIFIED -> config.firstConnectWalletBaseUri
            else -> null
        }
        open.incrementAndGet()
        launchList += target
        var session: FakeSeekerWallet? = null
        try {
            when (walletLaunch) {
                WalletLaunch.CONNECTS -> Unit
                WalletLaunch.CLOSED_BEFORE_CONNECTING ->
                    throw SeekerConnectException(Code.ASSOCIATION_FAILED, "No wallet completed association")
                WalletLaunch.NEVER_CONNECTS -> {
                    delay(config.associationTimeoutMs)
                    throw SeekerConnectException(
                        Code.ASSOCIATION_FAILED,
                        "No wallet completed association within ${config.associationTimeoutMs} ms",
                    )
                }
            }
            session = FakeSeekerWallet(wallet.newSession(), config)
            opened.incrementAndGet()
            return block(session)
        } finally {
            session?.close()
            open.decrementAndGet()
        }
    }
}
