# ThorchainKit Android

Native THORChain SDK for Android — RUNE and THORChain-native assets (TCY, RUJI, Secured Assets).

- HD key derivation `m/44'/931'/0'/0/0`, bech32 `thor1...` addresses
- Cosmos-style protobuf transaction signing (`SIGN_MODE_DIRECT`) with THORChain's native `MsgSend` / `MsgDeposit`
- THORNode REST for balances, account state, fees, and broadcast
- Midgard for transaction history and bonded RUNE
- Node bonding: `BOND` / `UNBOND` for bond providers, node lookup
- Networks: `Mainnet` (prefix `thor`) and `Stagenet` (prefix `sthor`)

## Denoms

The kit is denom-agnostic: balances and sends work with plain bank denom strings.
All THORChain native assets are bank denoms with **8 decimals**:

| Denom | Asset | Kind |
|---|---|---|
| `rune` | `THOR.RUNE` | native |
| `tcy` | `THOR.TCY` | native token |
| `x/ruji` | `THOR.RUJI` | native token |
| `btc-btc` | `BTC-BTC` | secured asset |
| `btc/btc` | `BTC/BTC` | synth (deprecated) |

`Denom.assetFor(denom)` / `Denom.denomFor(asset)` convert between the two notations.
Naming and metadata for these tokens live on the wallet side; the kit does not carry a token list.

## Bonding

RUNE bonded to a node leaves the bank balance and sits in the bond module, so it is
reported separately from `balances`:

```kotlin
kit.bonds          // List<Bond>: nodeAddress, amount, status — one per node
kit.bondsFlow
kit.totalBonded
```

Only a node's operator and the bond providers it whitelisted can bond to it, and a bond
can be returned only while the node is neither `Active` nor `Ready`. Both rules are
enforced on-chain, so check them before sending:

```kotlin
val node = kit.fetchNode(nodeAddress)            // null when the address is not a node
    ?: error("not a node")

if (node.isBondProvider(kit.receiveAddress) && node.status.canBond) {
    kit.bond(nodeAddress, amount, signer)
}

if (node.status.canUnbond) {
    kit.unbond(nodeAddress, amount, signer)      // amount 0 returns the whole bond
}
```

Bond and unbond show up in the transaction history with `type` `"bond"` / `"unbond"`;
`BondMemo.parse(transaction.memo)` gives the node address. An unbond carries no coins
from the wallet: the returned amount is in the action's `outgoing` side.

Midgard only tells the kit which nodes list the address as a bond provider; the amount
and the node's status are read from the node itself, so they follow the chain within
seconds even when the indexer runs behind.

Not available on Maya (`Network.supportsBonding`).

## Sent transactions

A native-asset send, a bond and an unbond are recorded as pending the moment they are
broadcast and emitted on `transactionsFlow`, so they show in the history at once. Midgard's
record replaces the pending one (same hash) when the indexer reaches it. A transaction
that was included but failed to execute is never reported by Midgard; the kit asks the
node for its outcome and marks it failed.

A broadcast whose answer was lost throws `SendError.PossiblyAccepted`. The transaction is
recorded as pending in that case too, since it may be on its way, and settles the same way.
Treat the error as "unknown", not as a failure: do not build a new transaction for the same
payment until the record has settled.

## Modules

- `thorchainkit` — the library
- `app` — sample app

## Installation

Add [JitPack](https://jitpack.io) to repositories and the dependency:

```groovy
repositories {
    maven { url 'https://jitpack.io' }
}

dependencies {
    implementation 'com.github.horizontalsystems:thorchain-kit-android:<commit-hash>'
}
```

## License

MIT
