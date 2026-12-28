# mwa-test-kit

[![CI](https://github.com/solanachetis/mwa-test-kit/actions/workflows/ci.yml/badge.svg)](https://github.com/solanachetis/mwa-test-kit/actions/workflows/ci.yml)
[![License: Apache-2.0](https://img.shields.io/badge/License-Apache--2.0-blue.svg)](LICENSE)

A fake Solana wallet for tests. It speaks Mobile Wallet Adapter (MWA) 2.0, plugs into Seeker Connect, and needs no
phone, emulator or Android.

**Unofficial.** A community library, not made or endorsed by Solana Mobile. First version: names may still change.

- Real Ed25519 signatures of messages, transactions and sign-ins, from test accounts that are the same on every run
- Both ways real wallets write a signed message: message + signature (the specification), or the signature alone
  (seen on a Seeker)
- The user accepts, refuses or closes the wallet, or the wallet never replies
- Transactions signed but not sent, in full or in part
- No wallet installed, expired or renewed tokens, and a record of everything the app asked
- **Nothing ever reaches a network:** sending a transaction is only pretended

## Install

In `settings.gradle.kts`, add JitPack to the repositories:

```kotlin
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
        maven("https://jitpack.io")
    }
}
```

In your module's `build.gradle.kts`:

```kotlin
dependencies {
    // With Seeker Connect. For another MWA client, take mwa-test-kit-core instead.
    testImplementation("com.github.solanachetis.mwa-test-kit:mwa-test-kit-seeker-connect:0.1.0")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.11.0")
    testImplementation(kotlin("test-junit")) // in a module without Android: kotlin("test")
}
```

Use it with `testImplementation` only: it must never be part of the app you ship. It needs Java 17 and Kotlin 2.2, or
later.

## With Seeker Connect

Your app's real `SeekerConnect` class, with `FakeSeekerLink` in place of the phone's wallet:

```kotlin
@Test
fun `the user refuses to sign`() = runTest {
    val alice = FakeAccount.numbered(1)
    val wallet = FakeWallet(listOf(alice))
    val seeker = SeekerConnect(config, FakeSeekerLink<Unit>(wallet))

    seeker.connect(Unit)
    wallet.willAnswer(Answer.Decline)
    val error = assertFailsWith<SeekerConnectException> {
        seeker.signMessages(Unit, listOf(alice.address), listOf("Hello".encodeToByteArray()))
    }
    assertEquals(SeekerConnectException.Code.REQUEST_DECLINED, error.code)
}
```

As on a phone, a badly written request (an icon that is not a relative address, `devnet` instead of `solana:devnet`, an
empty message) throws a plain `IllegalArgumentException`, and a second request while the first one waits throws an
`UnsupportedOperationException`. Neither is a `SeekerConnectException`.

The wallet refuses bytes that are not a transaction. `sampleTransaction(alice)` makes one that is well formed, unsigned,
and useless on any network:

```kotlin
val signed = seeker.signTransactions(Unit, listOf(sampleTransaction(alice)))
```

Waiting times follow the test clock of `runTest`: a 90-second timeout takes no real time.

## Like a Seeker

`FakeWallet()` follows the MWA specification. The wallet of a Seeker does not always: `FakeWallet.likeSeeker()` acts as
Seed Vault Wallet 1.24.0 did in December 2026.

- **A refusal ends the session** (seen for connecting and signing messages). Your app gets `SESSION_CLOSED`, not
  `AUTHORIZATION_DECLINED` or `REQUEST_DECLINED`.
- A signed message comes back as the signature alone.
- `getCapabilities()` announces at most 20 messages and 20 transactions, and neither sending transactions nor Sign in
  with Solana. Signing in works even so. The kit refuses more than 20; we did not try on a Seeker.

**A Seeker changes your transaction before signing it:** it adds or replaces the instructions that set the compute limit
and the priority fee. This kit signs your bytes unchanged. Always use the transaction you get back, never your own copy.

Three requests get another answer on a Seeker. The kit refuses them all, because an app should not send them:

| Your app sends | Seeker | This kit |
|---|---|---|
| A chain that does not exist | Connects | `WALLET_ERROR` (-7) |
| An address that is not the wallet's, to sign a message | Signs with its own account | `WALLET_ERROR` (-32602) |
| An `auth_token` that is not base64 | No reply: `SESSION_CLOSED` after 90 seconds | `AUTHORIZATION_DECLINED` |

So always check that a signature comes from the address you asked for.

Two more limits: the kit announces transactions of version 1, as a Seeker does, but refuses them. And it still accepts
`signAndSendTransactions`, which a Seeker does not announce; we did not try it there. A later version of the kit may
follow a newer wallet.

## With another MWA client

`FakeWallet.newSession().handle(request)` takes a JSON-RPC request and returns the reply, or null when the wallet stays
silent. `official-client-check` shows how to plug it into Solana Mobile's `MobileWalletAdapterClient`. Reply from another
thread: that client ignores a reply that arrives before its own send has returned.

## How it is checked

- The tests Solana Mobile publishes for every implementation of `SeekerLink`: 25 of 28. The other 3 ask the wallet to sign
  four meaningless bytes as a transaction, which this wallet refuses. Our own tests cover the same behavior with real
  transactions.
- The part of Seeker Connect that writes requests and reads replies, and our stand-in for it, get the same calls, good
  and bad, and must give the same results and the same exceptions.
- All of this with Seeker Connect 0.2.0 and 0.3.0. The kit asks for 0.2.0 or later: your tests keep your app's version.
- Solana Mobile's Android client 2.2.1, unchanged, talks to the wallet.
- The wallet of a real Seeker (Seed Vault Wallet 1.24.0) got the same requests, for connecting,
  messages and sign-in. Transactions were not compared.
- Signatures are verified with the JDK, and transactions are built with Solana Mobile's `web3-solana`.

## Not covered

- `clone_authorization`, and a ready-made connection for `MobileWalletAdapter` (the `clientlib-ktx` library)
- Opening a wallet app, encryption, and the network
- Wallets that only speak MWA 1
- The `cause` of a `SeekerConnectException`, which is always null here, and the exact text of its message
- Wallet safety checks: transaction simulation, who the app is, or whether a message is a disguised transaction

A fake wallet only imitates known behavior. Test on a real phone before a release.

**Never send funds to a `FakeAccount`:** its private key is made from a number anybody can guess.

## Build

`./gradlew :mwa-test-kit-core:build :mwa-test-kit-seeker-connect:build :official-client-check:testDebugUnitTest`
(JDK 21, Android SDK 37). Add `-PseekerConnect=0.2.0` or `0.3.0` to choose the version of Seeker
Connect the tests use.

---

## SolanaChetis Seeker Toolkit

Part of a modular set of open-source tools for building and testing Solana Seeker apps:

- [`mwa-test-kit`](https://github.com/solanachetis/mwa-test-kit) — Fake MWA 2.0 / Seeker Connect wallet for JVM & Android tests
- [`solana-explain`](https://github.com/solanachetis/solana-explain) — Plain-language Solana transaction explainer (EN/FR + Compose sheet)
- [`sgt-kotlin`](https://github.com/solanachetis/sgt-kotlin) — Seeker Genesis Token (SGT) & Sign-In With Solana (SIWS) verification
- [`jupiter-kotlin`](https://github.com/solanachetis/jupiter-kotlin) — Typed Kotlin client for Jupiter APIs with MWA signing bridge
- [`skr-kotlin`](https://github.com/solanachetis/skr-kotlin) — Read-only `.skr` Seeker domain resolver
- [`codama-kotlin`](https://github.com/solanachetis/codama-kotlin) & [`codama-kotlin-gradle-plugin`](https://github.com/solanachetis/codama-kotlin-gradle-plugin) — Codama-to-Kotlin client generator
- [`seeker-preflight`](https://github.com/solanachetis/seeker-preflight) — Pre-submission CLI & GitHub Action for the Solana dApp Store
