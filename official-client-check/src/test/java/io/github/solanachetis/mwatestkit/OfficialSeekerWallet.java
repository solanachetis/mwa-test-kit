package io.github.solanachetis.mwatestkit;

import com.solana.mobilewalletadapter.clientlib.protocol.MobileWalletAdapterClient;
import com.solana.mobilewalletadapter.common.protocol.SessionProperties.ProtocolVersion;
import com.solanamobile.seekerconnect.SeekerConnectConfig;
import com.solanamobile.seekerconnect.SeekerWallet;
import com.solanamobile.seekerconnect.android.MwaSeekerWallet;

/** Reaches the official class, which Kotlin hides from other modules. */
final class OfficialSeekerWallet {
    static SeekerWallet over(MobileWalletAdapterClient client, SeekerConnectConfig config) {
        return new MwaSeekerWallet(client, ProtocolVersion.V1, config);
    }

    private OfficialSeekerWallet() {}
}
