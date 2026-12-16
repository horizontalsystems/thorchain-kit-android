package io.horizontalsystems.thorchainkit.database

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import io.horizontalsystems.thorchainkit.models.Bond

@Dao
interface BondDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun insert(bonds: List<Bond>)

    @Query("SELECT * FROM Bond ORDER BY nodeAddress")
    fun getAll(): List<Bond>

    @Query("DELETE FROM Bond WHERE nodeAddress NOT IN (:nodeAddresses)")
    fun deleteExcept(nodeAddresses: List<String>)

    @Query("DELETE FROM Bond")
    fun deleteAll()
}
