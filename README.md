# mwa-test-kit

A fake Solana wallet for tests. It speaks Mobile Wallet Adapter (MWA) 2.0, plugs into Seeker Connect, and needs no
phone, emulator or Android.

**Unofficial, work in progress, not published.** Not made or endorsed by Solana Mobile.

- Real Ed25519 signatures of messages, transactions and sign-ins, from test accounts that are the same on every run
- Both ways real wallets write a signed message: message + signature (the specification), or the signature alone
  (seen on a Seeker)
- The user accepts, refuses, or the wallet never replies
- No wallet installed, expired tokens, and a record of everything the app asked
- **Nothing ever reaches a network:** sending a transaction is only pretended

## With Seeker Connect

Your app's real `SeekerConnect` class, with `FakeSeekerLink` in place of the phone's wallet:

```kotlin
@Test
fun `the user refuses to sign`() = runTest {
    val alice = FakeAccount.numbered(1)
    val wallet = FakeWallet(listOf(alice))
    val seeker = SeekerConnect(config, FakeSeekerLink<Unit>(wallet))

    seeker.connect(Unit)
    wallet.willAnswer(Answer.DECLINE)
    // Throws SeekerConnectException with the code REQUEST_DECLINED
    seeker.signMessages(Unit, listOf(alice.address), listOf("Hello".encodeToByteArray()))
}
```

Waiting times follow the test clock of `runTest`: a 90-second timeout takes no real time.

## With another MWA client

`FakeWallet.newSession().handle(request)` takes a JSON-RPC request and returns the reply, or null when the wallet stays
silent. `official-client-check` shows how to plug it into Solana Mobile's `MobileWalletAdapterClient`. Reply from another
thread: that client ignores a reply that arrives before its own send has returned.

## How it is checked

- The tests Solana Mobile publishes for every implementation of `SeekerLink`: 25 of 28. The other 3 ask the wallet to sign
  four meaningless bytes as a transaction, which this wallet refuses. Our own tests cover the same behavior with real
  transactions.
- Solana Mobile's Android client 2.2.1, unchanged, talks to the wallet.
- Signatures are verified with the JDK, and transactions are built with Solana Mobile's `web3-solana`.

## Not covered

- `clone_authorization`, and a ready-made connection for `MobileWalletAdapter` (the `clientlib-ktx` library)
- Opening a wallet app, encryption, and the network
- Wallet safety checks: transaction simulation, who the app is, or whether a message is a disguised transaction

A fake wallet only imitates known behavior. Test on a real phone before a release.

**Never send funds to a `FakeAccount`:** its private key is made from a number anybody can guess.

## Build

`./gradlew :mwa-test-kit-core:build :mwa-test-kit-seeker-connect:build :official-client-check:testDebugUnitTest`
(JDK 21, Android SDK 37)
