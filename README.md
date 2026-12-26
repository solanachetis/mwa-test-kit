# mwa-test-kit

A fake Solana wallet for tests. It speaks Mobile Wallet Adapter (MWA) 2.0 and needs no phone, emulator or Android.

**Unofficial, work in progress, not published.** Not made or endorsed by Solana Mobile.

- Real Ed25519 signatures, from test accounts that are the same on every run
- Both ways real wallets write a signed message: message + signature (the specification), or the signature alone
  (seen on a Seeker)
- The user accepts, refuses, or the wallet never replies
- Expired tokens, and a record of everything the app asked

```kotlin
val alice = FakeAccount.numbered(1)
val wallet = FakeWallet(listOf(alice))
wallet.signedMessageFormat = SignedMessageFormat.SIGNATURES_ONLY
wallet.willAnswer(Answer.APPROVE, Answer.DECLINE) // accepts the connection, refuses the signature

val session = wallet.newSession()
val reply: String? = session.handle(jsonRpcRequest) // null when the wallet stays silent

wallet.calls // what the app asked
```

`official-client-check` shows how to plug it into Solana Mobile's Android client. Reply from another thread: that client
ignores a reply that arrives before its own send has returned.

## Not covered

- Transactions, Sign in with Solana, and `clone_authorization`
- `MobileWalletAdapter` (the `clientlib-ktx` library) and Seeker Connect: no ready-made connection yet
- Finding and opening a wallet, encryption, and the network
- Wallet safety checks: who the app is, or whether a message is a disguised transaction

A fake wallet only imitates known behaviour. Test on a real phone before a release.

**Never send funds to a `FakeAccount`:** its private key is made from a number anybody can guess.

## Build

`./gradlew :mwa-test-kit-core:build :official-client-check:testDebugUnitTest` (JDK 21, Android SDK 37)
