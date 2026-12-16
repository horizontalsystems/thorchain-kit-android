package io.horizontalsystems.thorchainkit.database

import io.horizontalsystems.thorchainkit.models.Bond

// the slice of Storage that BondManager depends on — an interface so the
// sync logic is unit-testable without a Room database
interface BondStorage {

    fun getBonds(): List<Bond>

    fun saveBonds(bonds: List<Bond>)
}
