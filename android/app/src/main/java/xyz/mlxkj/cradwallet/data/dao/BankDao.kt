package xyz.mlxkj.cradwallet.data.dao

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow
import xyz.mlxkj.cradwallet.data.entity.Bank

@Dao
interface BankDao {

    @Query("SELECT * FROM banks ORDER BY code ASC")
    fun getAllBanks(): Flow<List<Bank>>

    @Query("SELECT * FROM banks WHERE code = :code")
    suspend fun getBankByCodeOnce(code: String): Bank?

    @Query("SELECT * FROM banks")
    suspend fun getAllOnce(): List<Bank>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(bank: Bank)

    @Delete
    suspend fun delete(bank: Bank)
}
